package com.example.newsagent.service;

import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleCache;
import com.example.newsagent.recommendation.ArticleCacheMutationCoordinator;
import com.example.newsagent.repository.ArticleCacheRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 统一完成 Provider 新闻的去重、一级分类修正、语义标签解析和文章缓存。
 * 页面新闻池与 Agent 搜索共享这条准备链，避免形成 NewsService/Recall 的循环依赖。
 */
@Service
public class NewsCandidatePreparationService {
    private static final Logger log = LoggerFactory.getLogger(NewsCandidatePreparationService.class);

    private final ArticleCacheRepository repository;
    private final ArticleContentService contentService;
    private final SemanticTagService semanticTagService;
    private final ArticleCacheMutationCoordinator mutationCoordinator;

    @Autowired
    public NewsCandidatePreparationService(ArticleCacheRepository repository,
                                           ArticleContentService contentService,
                                           SemanticTagService semanticTagService,
                                           ArticleCacheMutationCoordinator mutationCoordinator) {
        this.repository = repository;
        this.contentService = contentService;
        this.semanticTagService = semanticTagService;
        this.mutationCoordinator = mutationCoordinator;
    }

    public NewsCandidatePreparationService(ArticleCacheRepository repository,
                                           ArticleContentService contentService,
                                           SemanticTagService semanticTagService) {
        this(repository, contentService, semanticTagService, new ArticleCacheMutationCoordinator());
    }

    public List<NewsItemDto> prepare(List<NewsItemDto> fetched) {
        List<NewsItemDto> distinct = distinctByUrlOrTitle(fetched);
        if (distinct.isEmpty()) return List.of();
        List<NewsItemDto> prepared = distinct.stream().map(this::withBroadCategory).toList();
        List<String> urls = prepared.stream().map(NewsItemDto::url)
                .filter(url -> url != null && !url.isBlank()).distinct().toList();
        Map<String, ArticleCache> cachedByUrl = new HashMap<>();
        repository.findAllByUrlIn(urls).forEach(cache -> cachedByUrl.put(cache.getUrl(), cache));

        List<NewsItemDto> resolved = new ArrayList<>(prepared);
        List<NewsItemDto> needsTagging = new ArrayList<>();
        List<Integer> needsIndices = new ArrayList<>();
        for (int index = 0; index < prepared.size(); index++) {
            NewsItemDto item = prepared.get(index);
            ArticleCache cached = cachedByUrl.get(item.url());
            String cachedTag = cached == null ? "" : semanticTagService.canonicalTag(
                    cached.getSemanticTag(), item.broadCategory(), cached.getTitle(), cached.getDescription());
            if (!cachedTag.isBlank()) {
                resolved.set(index, withTag(item, cachedTag));
            } else {
                needsIndices.add(index);
                needsTagging.add(item);
            }
        }

        SemanticTagService.TaggingOutcome tagging = semanticTagService.generateTagsWithMetrics(needsTagging);
        List<SemanticTagService.TagResult> generated = tagging.results();
        for (SemanticTagService.TagResult result : generated) {
            if (result.index() < 0 || result.index() >= needsIndices.size()) continue;
            int originalIndex = needsIndices.get(result.index());
            resolved.set(originalIndex, withTag(prepared.get(originalIndex), result.semanticTag()));
        }

        int cacheHits = prepared.size() - needsTagging.size()
                + (int) generated.stream().filter(result -> "CACHE".equals(result.source())).count();
        int missing = (int) resolved.stream()
                .filter(item -> item.semanticTag() == null || item.semanticTag().isBlank()).count();
        double coverage = prepared.isEmpty() ? 100.0 : (prepared.size() - missing) * 100.0 / prepared.size();
        log.info("News tagging total={} cache={} primary={} repair={} localFallback={} missing={} "
                        + "validatorRejected={} llmFailure={} coverage={}",
                prepared.size(), cacheHits, tagging.primarySuccess(), tagging.repairSuccess(),
                tagging.localFallbackSuccess(), missing, tagging.validatorRejected(), tagging.llmFailures(),
                String.format(java.util.Locale.ROOT, "%.1f%%", coverage));

        persistAll(resolved);
        return List.copyOf(resolved);
    }

    /**
     * 页面快速路径：只复用缓存标签或本地规则，不同步等待远程 LLM。
     * 缺失标签由 NewsSearchCacheService 在后台调用完整 prepare 补齐。
     */
    public List<NewsItemDto> prepareFast(List<NewsItemDto> fetched) {
        List<NewsItemDto> distinct = distinctByUrlOrTitle(fetched);
        if (distinct.isEmpty()) return List.of();
        List<NewsItemDto> prepared = distinct.stream().map(this::withBroadCategory).toList();
        List<String> urls = prepared.stream().map(NewsItemDto::url)
                .filter(url -> url != null && !url.isBlank()).distinct().toList();
        Map<String, ArticleCache> cachedByUrl = new HashMap<>();
        repository.findAllByUrlIn(urls).forEach(cache -> cachedByUrl.put(cache.getUrl(), cache));

        List<NewsItemDto> resolved = new ArrayList<>(prepared.size());
        for (NewsItemDto item : prepared) {
            ArticleCache cached = cachedByUrl.get(item.url());
            String cachedTag = cached == null ? "" : semanticTagService.canonicalTag(
                    cached.getSemanticTag(), item.broadCategory(), cached.getTitle(), cached.getDescription());
            String tag = cachedTag.isBlank() ? semanticTagService.resolveSemanticTag(
                    item.title(), item.description(), item.content(), item.broadCategory(), item.semanticTag())
                    : cachedTag;
            resolved.add(withTag(item, tag));
        }
        persistAll(resolved);
        long missing = resolved.stream().filter(item -> item.semanticTag() == null
                || item.semanticTag().isBlank()).count();
        log.info("News fast preparation total={} missing={} backgroundTaggingRequired={}",
                resolved.size(), missing, missing > 0);
        return List.copyOf(resolved);
    }

    public List<NewsItemDto> distinctByUrlOrTitle(List<NewsItemDto> items) {
        if (items == null || items.isEmpty()) return List.of();
        Map<String, NewsItemDto> unique = new LinkedHashMap<>();
        for (NewsItemDto item : items) {
            if (item == null) continue;
            String key = item.url() == null || item.url().isBlank() ? item.title() : item.url();
            if (key != null && !key.isBlank()) unique.putIfAbsent(key, item);
        }
        return List.copyOf(unique.values());
    }

    private ArticleCache cacheResolved(NewsItemDto item) {
        Optional<ArticleCache> existing = repository.findByUrl(item.url());
        String existingTag = existing.map(cache -> semanticTagService.canonicalTag(cache.getSemanticTag(),
                item.broadCategory(), cache.getTitle(), cache.getDescription())).orElse("");
        String incomingTag = semanticTagService.canonicalTag(item.semanticTag(), item.broadCategory(),
                item.title(), item.description());
        String finalTag = existingTag.isBlank() ? incomingTag : existingTag;

        ArticleCache cache = existing.orElseGet(() -> new ArticleCache(
                item.title(), item.description(), item.content(), item.broadCategory(), finalTag,
                item.url(), item.source(), item.publishTime(), item.contentSource()));
        boolean incomingHasFullContent = contentService.isReusableFullContent(item.content(), item.contentSource(),
                item.title(), item.description());
        boolean preserveFullText = contentService.hasReusableFullContent(cache) && !incomingHasFullContent;
        String content = preserveFullText ? cache.getContent() : item.content();
        String contentSource = preserveFullText ? cache.getContentSource() : item.contentSource();
        cache.update(item.title(), item.description(), content, item.broadCategory(), finalTag,
                item.source(), item.publishTime(), contentSource);
        return repository.save(cache);
    }

    private void persistAll(List<NewsItemDto> items) {
        mutationCoordinator.execute(() -> {
            items.forEach(this::cacheResolved);
            return null;
        });
    }

    private NewsItemDto withBroadCategory(NewsItemDto item) {
        String category = semanticTagService.resolveBroadCategory(
                item.broadCategory(), item.title(), item.description());
        return new NewsItemDto(item.title(), item.description(), item.content(), category, item.semanticTag(),
                item.url(), item.source(), item.publishTime(), item.contentSource());
    }

    private NewsItemDto withTag(NewsItemDto item, String semanticTag) {
        return new NewsItemDto(item.title(), item.description(), item.content(), item.broadCategory(),
                semanticTag == null ? "" : semanticTag, item.url(), item.source(), item.publishTime(),
                item.contentSource());
    }
}
