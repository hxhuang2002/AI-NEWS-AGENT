package com.example.newsagent.recommendation;

import com.example.newsagent.client.EmbeddingClient;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleCache;
import com.example.newsagent.repository.ArticleCacheRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

@Service
public class CandidateVectorService {
    private static final Logger log = LoggerFactory.getLogger(CandidateVectorService.class);
    private final ArticleCacheRepository repository;
    private final EmbeddingClient embeddingClient;
    private final ArticleCacheMutationCoordinator mutationCoordinator;
    private final Executor executor;
    private final com.example.newsagent.config.AppProperties.Recall properties;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> inFlight = new ConcurrentHashMap<>();

    public CandidateVectorService(ArticleCacheRepository repository, EmbeddingClient embeddingClient,
                                  ArticleCacheMutationCoordinator mutationCoordinator,
                                  @Qualifier("recommendationBackgroundExecutor") Executor executor,
                                  com.example.newsagent.config.AppProperties appProperties) {
        this.repository = repository;
        this.embeddingClient = embeddingClient;
        this.mutationCoordinator = mutationCoordinator;
        this.executor = executor;
        this.properties = appProperties.getRecommendation().getRecall();
    }

    /**
     * 页面 Fast Path：一次批量读取已有向量；缺失或文本变化的候选只在后台限量预热。
     */
    public Map<String, List<Double>> cachedVectors(List<NewsItemDto> newsItems) {
        if (newsItems == null || newsItems.isEmpty()) return Map.of();
        long started = System.nanoTime();
        List<String> urls = newsItems.stream().map(NewsItemDto::url)
                .filter(url -> url != null && !url.isBlank()).distinct().toList();
        Map<String, ArticleCache> cachedByUrl = new LinkedHashMap<>();
        repository.findAllByUrlIn(urls).forEach(cache -> cachedByUrl.put(cache.getUrl(), cache));
        Map<String, List<Double>> result = new LinkedHashMap<>();
        int scheduled = 0;
        int scheduleLimit = Math.max(0, properties.getVectorWarmupLimit());
        for (NewsItemDto news : newsItems) {
            if (news == null || news.url() == null || news.url().isBlank()) continue;
            String hash = sha256(vectorText(news));
            ArticleCache cached = cachedByUrl.get(news.url());
            if (reusable(cached, hash)) {
                result.put(CandidateMerger.normalizeUrl(news.url()), List.copyOf(cached.getSemanticVector()));
            } else if (scheduled < scheduleLimit && scheduleWarmUp(news)) {
                scheduled++;
            }
        }
        log.info("CANDIDATE_VECTOR_CACHE requested={} hits={} misses={} warmupScheduled={} latencyMs={}",
                newsItems.size(), result.size(), Math.max(0, newsItems.size() - result.size()), scheduled,
                (System.nanoTime() - started) / 1_000_000);
        return Map.copyOf(result);
    }

    public Optional<List<Double>> cachedVector(NewsItemDto news) {
        return Optional.ofNullable(cachedVectors(List.of(news)).get(CandidateMerger.normalizeUrl(news.url())));
    }

    public List<Double> vectorFor(NewsItemDto news) {
        return mutationCoordinator.execute(() -> vectorForLocked(news));
    }

    private boolean scheduleWarmUp(NewsItemDto news) {
        String key = CandidateMerger.normalizeUrl(news.url());
        if (key.isBlank() || inFlight.putIfAbsent(key, Boolean.TRUE) != null) return false;
        try {
            executor.execute(() -> {
                try {
                    vectorFor(news);
                } catch (Exception error) {
                    log.warn("Candidate vector warm-up failed url={} reason={}", news.url(), error.getMessage());
                } finally {
                    inFlight.remove(key);
                }
            });
            return true;
        } catch (RuntimeException rejected) {
            inFlight.remove(key);
            log.debug("Candidate vector warm-up skipped url={} reason={}", news.url(), rejected.getMessage());
            return false;
        }
    }

    private List<Double> vectorForLocked(NewsItemDto news) {
        String text = vectorText(news);
        String hash = sha256(text);
        ArticleCache cached = repository.findByUrl(news.url()).orElse(null);
        if (cached == null) {
            log.debug("Candidate vector warm-up deferred url={} reason=ARTICLE_CACHE_NOT_COMMITTED", news.url());
            return List.of();
        }
        if (reusable(cached, hash)) return cached.getSemanticVector();
        String key = news.url() == null ? hash : news.url();
        Object lock = locks.computeIfAbsent(key, ignored -> new Object());
        try {
            synchronized (lock) {
                cached = repository.findByUrl(news.url()).orElse(null);
                if (cached == null) return List.of();
                if (reusable(cached, hash)) return cached.getSemanticVector();
                List<Double> vector = List.copyOf(embeddingClient.embed(text));
                cached.updateSemanticVector(vector, hash);
                repository.save(cached);
                return vector;
            }
        } finally {
            locks.remove(key, lock);
        }
    }

    public String vectorText(NewsItemDto news) {
        return safe(news.title()) + "\n" + safe(news.description()) + "\n" + safe(news.semanticTag());
    }
    private boolean reusable(ArticleCache cache, String hash) {
        return cache != null && hash.equals(cache.getVectorTextHash()) && !cache.getSemanticVector().isEmpty();
    }
    private String safe(String value) { return value == null ? "" : value.trim(); }
    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("无法计算候选向量文本摘要", e);
        }
    }
}
