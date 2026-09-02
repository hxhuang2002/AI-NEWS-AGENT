package com.example.newsagent.recommendation;

import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.service.NewsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 按“分类 + 刷新批次”维护短 TTL 新闻池，池缓存与用户个性化排序相互独立。 */
@Service
public class CurrentNewsPoolService {
    private static final int PROVIDER_MAX_PAGE_SIZE = 20;
    private static final Logger log = LoggerFactory.getLogger(CurrentNewsPoolService.class);

    private final NewsSearchCacheService searchService;
    private final AppProperties.Recall properties;
    private final AppProperties.NewsResilience resilienceProperties;
    private final ConcurrentHashMap<PoolKey, PoolSnapshot> snapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<PoolKey, Object> locks = new ConcurrentHashMap<>();

    public CurrentNewsPoolService(NewsSearchCacheService searchService, AppProperties appProperties) {
        this.searchService = searchService;
        this.properties = appProperties.getRecommendation().getRecall();
        this.resilienceProperties = appProperties.getNewsResilience();
    }

    public List<NewsItemDto> currentPool() {
        return currentPool("全部", 1, false);
    }

    public List<NewsItemDto> currentPool(String category) {
        return currentPool(category, 1, false);
    }

    public List<NewsItemDto> currentPool(String category, int batch, boolean refresh) {
        return currentPoolResult(category, batch, refresh).items();
    }

    public PoolLoadResult currentPoolResult(String category, int batch, boolean refresh) {
        String selected = NewsService.normalizeCategory(category);
        int selectedBatch = NewsService.normalizeBatch(batch);
        PoolKey key = new PoolKey(selected, selectedBatch);
        PoolSnapshot current = snapshots.get(key);
        if (!refresh && !expired(current)) {
            log.info("CURRENT_NEWS_POOL category={} batch={} cacheHit=true poolSize={} providerLatencyMs=0",
                    selected, selectedBatch, current.items().size());
            return new PoolLoadResult(current.items(), true, 0);
        }
        Object lock = locks.computeIfAbsent(key, ignored -> new Object());
        try {
            synchronized (lock) {
                current = snapshots.get(key);
                if (!refresh && !expired(current)) {
                    log.info("CURRENT_NEWS_POOL category={} batch={} cacheHit=true poolSize={} providerLatencyMs=0",
                            selected, selectedBatch, current.items().size());
                    return new PoolLoadResult(current.items(), true, 0);
                }
                long started = System.nanoTime();
                List<NewsItemDto> items;
                try {
                    items = List.copyOf(load(selected, selectedBatch, refresh));
                } catch (RuntimeException failure) {
                    long providerLatencyMs = elapsedMillis(started);
                    if (usableStale(current)) {
                        long ageSeconds = Math.max(0,
                                Duration.between(current.createdAt(), Instant.now()).toSeconds());
                        log.warn("CURRENT_NEWS_POOL category={} batch={} fallback=STALE_POOL poolSize={} "
                                        + "ageSeconds={} providerLatencyMs={} providerErrorClass={} providerError={}",
                                selected, selectedBatch, current.items().size(), ageSeconds, providerLatencyMs,
                                failure.getClass().getSimpleName(), safeMessage(failure));
                        return new PoolLoadResult(current.items(), true, providerLatencyMs);
                    }
                    log.error("CURRENT_NEWS_POOL category={} batch={} cacheHit=false poolSize=0 "
                                    + "providerLatencyMs={} providerErrorClass={} providerError={}",
                            selected, selectedBatch, providerLatencyMs, failure.getClass().getSimpleName(),
                            safeMessage(failure), failure);
                    throw failure;
                }
                long providerLatencyMs = elapsedMillis(started);
                PoolSnapshot snapshot = new PoolSnapshot(items, Instant.now());
                snapshots.put(key, snapshot);
                evictExpired();
                log.info("CURRENT_NEWS_POOL category={} batch={} cacheHit=false poolSize={} providerLatencyMs={}",
                        selected, selectedBatch, snapshot.items().size(), providerLatencyMs);
                return new PoolLoadResult(snapshot.items(), false, providerLatencyMs);
            }
        } finally {
            locks.remove(key, lock);
        }
    }

    private List<NewsItemDto> load(String selected, int batch, boolean refresh) {
        int target = Math.max(1, properties.getCurrentPoolSize());
        Map<String, NewsItemDto> unique = new LinkedHashMap<>();
        int pagesPerBatch = Math.max(1, (int) Math.ceil(target / (double) PROVIDER_MAX_PAGE_SIZE));
        int firstPage = (batch - 1) * pagesPerBatch + 1;
        appendCategoryPages(unique, selected, target, firstPage, pagesPerBatch, refresh);
        if ("全部".equals(selected) && unique.size() < target) {
            int perCategory = Math.max(3, (int) Math.ceil((target - unique.size()) / 5.0));
            for (String category : NewsService.CATEGORIES) {
                if ("全部".equals(category)) continue;
                append(unique, searchService.search(category, Math.min(PROVIDER_MAX_PAGE_SIZE, perCategory),
                        firstPage, refresh), selected);
                if (unique.size() >= target) break;
            }
        }
        return unique.values().stream().limit(target).toList();
    }

    private void appendCategoryPages(Map<String, NewsItemDto> unique, String category, int target,
                                     int firstPage, int pages, boolean refresh) {
        for (int offset = 0; offset < pages && unique.size() < target; offset++) {
            int remaining = target - unique.size();
            int limit = Math.min(PROVIDER_MAX_PAGE_SIZE, remaining);
            append(unique, searchService.search(category, limit, firstPage + offset, refresh), category);
        }
    }

    private void append(Map<String, NewsItemDto> unique, List<NewsItemDto> items, String selectedCategory) {
        for (NewsItemDto item : items == null ? List.<NewsItemDto>of() : items) {
            if (item == null || !matches(selectedCategory, item.broadCategory())) continue;
            String key = CandidateMerger.normalizeUrl(item.url());
            if (key.isBlank()) key = CandidateMerger.normalizeTitle(item.title());
            if (!key.isBlank()) unique.putIfAbsent(key, item);
        }
    }

    public boolean matches(String selectedCategory, String candidateCategory) {
        return "全部".equals(selectedCategory)
                || selectedCategory.equals(NewsService.normalizeCategory(candidateCategory));
    }

    public void clear() {
        snapshots.clear();
        locks.clear();
    }

    @EventListener
    public void onNewsTagsEnriched(NewsTagsEnrichedEvent event) {
        int cleared = snapshots.size();
        snapshots.clear();
        log.info("CURRENT_NEWS_POOL_INVALIDATED reason=TAG_ENRICHED query={} page={} enriched={} cleared={}",
                event.query(), event.page(), event.enrichedCount(), cleared);
    }

    private boolean expired(PoolSnapshot value) {
        return value == null || value.items().isEmpty()
                || Duration.between(value.createdAt(), Instant.now()).toSeconds()
                >= Math.max(1, properties.getCurrentPoolTtlSeconds());
    }

    private boolean usableStale(PoolSnapshot value) {
        if (!resilienceProperties.isEnabled() || !resilienceProperties.isStaleCacheEnabled()
                || value == null || value.items().isEmpty()) return false;
        long ageSeconds = Duration.between(value.createdAt(), Instant.now()).toSeconds();
        return ageSeconds <= Math.max(1, resilienceProperties.getStaleMaxAgeSeconds());
    }

    private void evictExpired() {
        if (snapshots.size() <= NewsService.CATEGORIES.size() * NewsService.MAX_FEED_BATCH) return;
        snapshots.entrySet().removeIf(entry -> expired(entry.getValue()));
    }

    private long elapsedMillis(long started) {
        return Math.max(0, (System.nanoTime() - started) / 1_000_000);
    }

    private String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getName() : message;
    }

    public record PoolLoadResult(List<NewsItemDto> items, boolean cacheHit, long providerLatencyMs) {
        public PoolLoadResult {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
    private record PoolKey(String category, int batch) { }
    private record PoolSnapshot(List<NewsItemDto> items, Instant createdAt) { }
}
