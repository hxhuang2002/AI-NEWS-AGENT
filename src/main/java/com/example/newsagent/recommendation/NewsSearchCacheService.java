package com.example.newsagent.recommendation;

import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.client.NewsProvider;
import com.example.newsagent.client.NewsUnavailableException;
import com.example.newsagent.client.ResilientNewsProviderClient;
import com.example.newsagent.service.ArticleCacheFallbackService;
import com.example.newsagent.service.NewsCandidatePreparationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

@Service
public class NewsSearchCacheService {
    private static final Logger log = LoggerFactory.getLogger(NewsSearchCacheService.class);
    private static final int CACHE_SOFT_LIMIT = 256;
    private static final int CACHE_HARD_LIMIT = 512;
    private final ResilientNewsProviderClient newsProvider;
    private final NewsCandidatePreparationService preparationService;
    private final AppProperties.Recall properties;
    private final AppProperties.NewsResilience resilienceProperties;
    private final ArticleCacheFallbackService databaseFallback;
    private final ConcurrentHashMap<SearchKey, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ArticleCacheMutationCoordinator mutationCoordinator;
    private final Executor preparationExecutor;
    private final ApplicationEventPublisher eventPublisher;
    private final ConcurrentHashMap<SearchKey, Boolean> enrichmentInFlight = new ConcurrentHashMap<>();

    @Autowired
    public NewsSearchCacheService(ResilientNewsProviderClient newsProvider,
                                  NewsCandidatePreparationService preparationService,
                                  AppProperties appProperties,
                                  ArticleCacheMutationCoordinator mutationCoordinator,
                                  @Qualifier("newsPreparationExecutor") Executor preparationExecutor,
                                  ApplicationEventPublisher eventPublisher,
                                  ArticleCacheFallbackService databaseFallback) {
        this.newsProvider = newsProvider;
        this.preparationService = preparationService;
        this.properties = appProperties.getRecommendation().getRecall();
        this.resilienceProperties = appProperties.getNewsResilience();
        this.mutationCoordinator = mutationCoordinator;
        this.preparationExecutor = preparationExecutor;
        this.eventPublisher = eventPublisher;
        this.databaseFallback = databaseFallback;
    }

    /** 保留单元测试和非Spring调用方式。 */
    public NewsSearchCacheService(NewsProvider newsProvider,
                                  NewsCandidatePreparationService preparationService,
                                  AppProperties appProperties,
                                  ArticleCacheMutationCoordinator mutationCoordinator,
                                  Executor preparationExecutor) {
        this(newsProvider, preparationService, appProperties, mutationCoordinator,
                preparationExecutor, ignored -> { });
    }

    public NewsSearchCacheService(NewsProvider newsProvider,
                                  NewsCandidatePreparationService preparationService,
                                  AppProperties appProperties,
                                  ArticleCacheMutationCoordinator mutationCoordinator,
                                  Executor preparationExecutor,
                                  ApplicationEventPublisher eventPublisher) {
        this(new ResilientNewsProviderClient(newsProvider, appProperties, millis -> { }),
                preparationService, appProperties, mutationCoordinator, preparationExecutor,
                eventPublisher, null);
    }

    public List<NewsItemDto> search(String query, int limit) {
        return search(query, limit, 1, false);
    }

    public List<NewsItemDto> search(String query, int limit, int page, boolean randomize) {
        SearchKey key = new SearchKey(normalize(query), Math.max(1, limit), Math.max(1, page), randomize);
        Instant now = Instant.now();
        CacheEntry cached = cache.get(key);
        if (!randomize && cached != null && Duration.between(cached.createdAt(), now).toSeconds()
                < Math.max(1, properties.getNewsSearchTtlSeconds())) return cached.items();
        List<NewsItemDto> fetched;
        try {
            fetched = List.copyOf(newsProvider.search(query, key.limit(), key.page(), key.randomize()));
        } catch (RuntimeException providerFailure) {
            List<NewsItemDto> fallback = fallback(key, cached, now, providerFailure);
            if (!fallback.isEmpty()) return fallback;
            if (resilienceProperties.isEnabled()) throw new NewsUnavailableException(providerFailure);
            throw providerFailure;
        }
        return mutationCoordinator.execute(() -> {
            CacheEntry refreshed = cache.get(key);
            if (!randomize && refreshed != null && Duration.between(refreshed.createdAt(), Instant.now()).toSeconds()
                    < Math.max(1, properties.getNewsSearchTtlSeconds())) return refreshed.items();
            List<NewsItemDto> loaded = List.copyOf(preparationService.prepareFast(fetched));
            Instant loadedAt = Instant.now();
            cache.put(key, new CacheEntry(loaded, loadedAt));
            evict(loadedAt);
            scheduleTagEnrichment(key, fetched, loaded);
            return loaded;
        });
    }

    private List<NewsItemDto> fallback(SearchKey key, CacheEntry direct, Instant now,
                                       RuntimeException providerFailure) {
        if (!resilienceProperties.isEnabled()) return List.of();
        CacheEntry stale = direct;
        if (stale == null && key.randomize()) {
            stale = cache.get(new SearchKey(key.query(), key.limit(), key.page(), false));
        }
        long maxStaleSeconds = Math.max(1, resilienceProperties.getStaleMaxAgeSeconds());
        if (resilienceProperties.isStaleCacheEnabled() && stale != null && !stale.items().isEmpty()) {
            long ageSeconds = Math.max(0, Duration.between(stale.createdAt(), now).toSeconds());
            if (ageSeconds <= maxStaleSeconds) {
                log.warn("NEWS_SEARCH_FALLBACK mode=STALE_CACHE query={} page={} ageSeconds={} reason={}",
                        key.query(), key.page(), ageSeconds, safeMessage(providerFailure));
                return stale.items();
            }
        }
        List<NewsItemDto> databaseItems = List.of();
        try {
            if (databaseFallback != null) databaseItems = databaseFallback.search(key.query(), key.limit());
        } catch (RuntimeException databaseFailure) {
            log.error("NEWS_SEARCH_FALLBACK mode=ARTICLE_CACHE_FAILED query={} page={} reason={}",
                    key.query(), key.page(), safeMessage(databaseFailure));
        }
        if (!databaseItems.isEmpty()) {
            List<NewsItemDto> safe = List.copyOf(databaseItems);
            cache.put(key, new CacheEntry(safe, now));
            log.warn("NEWS_SEARCH_FALLBACK mode=ARTICLE_CACHE query={} page={} count={} reason={}",
                    key.query(), key.page(), safe.size(), safeMessage(providerFailure));
            return safe;
        }
        log.error("NEWS_SEARCH_FALLBACK mode=UNAVAILABLE query={} page={} reason={}",
                key.query(), key.page(), safeMessage(providerFailure));
        return List.of();
    }

    private void evict(Instant now) {
        if (cache.size() <= CACHE_SOFT_LIMIT) return;
        long retentionSeconds = resilienceProperties.isEnabled() && resilienceProperties.isStaleCacheEnabled()
                ? Math.max(properties.getNewsSearchTtlSeconds(), resilienceProperties.getStaleMaxAgeSeconds())
                : properties.getNewsSearchTtlSeconds();
        cache.entrySet().removeIf(entry -> Duration.between(entry.getValue().createdAt(), now).toSeconds()
                >= Math.max(1, retentionSeconds));
        int overflow = cache.size() - CACHE_HARD_LIMIT;
        if (overflow > 0) {
            cache.entrySet().stream().sorted((left, right) -> left.getValue().createdAt()
                            .compareTo(right.getValue().createdAt()))
                    .limit(overflow).map(java.util.Map.Entry::getKey).toList().forEach(cache::remove);
        }
    }

    private void scheduleTagEnrichment(SearchKey key, List<NewsItemDto> fetched,
                                       List<NewsItemDto> fastPrepared) {
        boolean hasMissingTag = fastPrepared.stream().anyMatch(item -> item != null
                && (item.semanticTag() == null || item.semanticTag().isBlank()));
        if (!hasMissingTag || enrichmentInFlight.putIfAbsent(key, Boolean.TRUE) != null) return;
        try {
            preparationExecutor.execute(() -> {
                long started = System.nanoTime();
                try {
                    List<NewsItemDto> enriched = List.copyOf(preparationService.prepare(fetched));
                    cache.put(key, new CacheEntry(enriched, Instant.now()));
                    eventPublisher.publishEvent(new NewsTagsEnrichedEvent(
                            key.query(), key.page(), enriched.size()));
                    log.info("NEWS_TAG_ENRICHMENT query={} page={} count={} latencyMs={} status=SUCCESS",
                            key.query(), key.page(), enriched.size(), elapsedMillis(started));
                } catch (RuntimeException failure) {
                    log.warn("NEWS_TAG_ENRICHMENT query={} page={} latencyMs={} status=FALLBACK reason={}",
                            key.query(), key.page(), elapsedMillis(started), safeMessage(failure));
                } finally {
                    enrichmentInFlight.remove(key);
                }
            });
        } catch (RuntimeException rejected) {
            enrichmentInFlight.remove(key);
            log.debug("NEWS_TAG_ENRICHMENT query={} page={} status=SKIPPED reason={}",
                    key.query(), key.page(), safeMessage(rejected));
        }
    }

    public void clear() { cache.clear(); enrichmentInFlight.clear(); }
    private long elapsedMillis(long started) {
        return Math.max(0, (System.nanoTime() - started) / 1_000_000);
    }
    private String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }
    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
    private record SearchKey(String query, int limit, int page, boolean randomize) { }
    private record CacheEntry(List<NewsItemDto> items, Instant createdAt) { }
}
