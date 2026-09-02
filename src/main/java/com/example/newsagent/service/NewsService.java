package com.example.newsagent.service;

import com.example.newsagent.client.NewsProvider;
import com.example.newsagent.client.NewsUnavailableException;
import com.example.newsagent.client.ResilientNewsProviderClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleCache;
import com.example.newsagent.repository.ArticleCacheRepository;
import com.example.newsagent.recommendation.NewsFeedService;
import com.example.newsagent.recommendation.NewsFeedResult;
import com.example.newsagent.recommendation.RecallTrigger;
import com.example.newsagent.recommendation.ArticleCacheMutationCoordinator;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class NewsService {
    private static final Logger log = LoggerFactory.getLogger(NewsService.class);
    public static final List<String> CATEGORIES = List.of("全部", "科技", "健康", "财经", "教育", "环保");
    public static final int MAX_FEED_BATCH = 5;

    private final ResilientNewsProviderClient provider;
    private final ArticleCacheRepository repository;
    private final ArticleContentService contentService;
    private final PreferenceService preferenceService;
    private final SemanticTagService semanticTagService;
    private final NewsCandidatePreparationService preparationService;
    private final NewsFeedService newsFeedService;
    private final ArticleCacheMutationCoordinator mutationCoordinator;
    private final ArticleCacheFallbackService databaseFallback;

    @Autowired
    public NewsService(ResilientNewsProviderClient provider, ArticleCacheRepository repository,
                       ArticleContentService contentService, PreferenceService preferenceService,
                       SemanticTagService semanticTagService,
                       NewsCandidatePreparationService preparationService,
                       NewsFeedService newsFeedService,
                       ArticleCacheMutationCoordinator mutationCoordinator,
                       ArticleCacheFallbackService databaseFallback) {
        this.provider = provider;
        this.repository = repository;
        this.contentService = contentService;
        this.preferenceService = preferenceService;
        this.semanticTagService = semanticTagService;
        this.preparationService = preparationService;
        this.newsFeedService = newsFeedService;
        this.mutationCoordinator = mutationCoordinator;
        this.databaseFallback = databaseFallback;
    }

    public NewsService(NewsProvider provider, ArticleCacheRepository repository,
                       ArticleContentService contentService, PreferenceService preferenceService,
                       SemanticTagService semanticTagService,
                       NewsCandidatePreparationService preparationService,
                       NewsFeedService newsFeedService,
                       ArticleCacheMutationCoordinator mutationCoordinator) {
        this(new ResilientNewsProviderClient(provider, new AppProperties(), millis -> { }), repository,
                contentService, preferenceService, semanticTagService, preparationService, newsFeedService,
                mutationCoordinator, null);
    }

    public NewsService(NewsProvider provider, ArticleCacheRepository repository,
                       ArticleContentService contentService, PreferenceService preferenceService,
                       SemanticTagService semanticTagService,
                       NewsCandidatePreparationService preparationService,
                       NewsFeedService newsFeedService) {
        this(provider, repository, contentService, preferenceService, semanticTagService,
                preparationService, newsFeedService, new ArticleCacheMutationCoordinator());
    }

    public List<NewsItemDto> list(Long userId, String category) {
        return list(userId, category, 1, false);
    }

    public List<NewsItemDto> list(Long userId, String category, int batch, boolean refresh) {
        return list(userId, category, batch, refresh, RecallTrigger.PAGE_REFRESH);
    }

    public List<NewsItemDto> list(Long userId, String category, int batch, boolean refresh,
                                  RecallTrigger trigger) {
        return feed(userId, category, batch, refresh, trigger).items();
    }

    public NewsFeedResult feed(Long userId, String category, int batch, boolean refresh) {
        return feed(userId, category, batch, refresh, RecallTrigger.PAGE_REFRESH);
    }

    public NewsFeedResult feed(Long userId, String category, int batch, boolean refresh,
                               RecallTrigger trigger) {
        return newsFeedService.build(userId, normalizeCategory(category), normalizeBatch(batch), refresh, trigger);
    }

    public List<NewsItemDto> cachedList(Long userId, String category) {
        String selected = normalizeCategory(category);
        List<ArticleCache> cached = "全部".equals(selected)
                ? repository.findTop20ByOrderByPublishTimeDesc()
                : repository.findTop20ByBroadCategoryOrderByPublishTimeDesc(selected);
        if (cached == null) return List.of();
        return preferenceService.filterAllowed(userId, cached.stream().map(this::toDto).toList());
    }

    public static String normalizeCategory(String category) {
        return category != null && CATEGORIES.contains(category.trim()) ? category.trim() : "全部";
    }

    public static int normalizeBatch(int batch) {
        return Math.max(1, Math.min(batch, MAX_FEED_BATCH));
    }

    public NewsItemDto article(String url) {
        ArticleCache article = repository.findByUrl(url).orElseGet(() -> {
            preparationService.prepare(searchProvider("全部", 20, 1, false));
            return repository.findByUrl(url).orElseThrow(() -> new IllegalArgumentException("未找到该新闻"));
        });
        ArticleContentService.ContentResult content = contentService.resolve(article);
        String semanticTag = semanticTagService.resolveSemanticTag(article.getTitle(), article.getDescription(),
                content.content(), article.getBroadCategory(), article.getSemanticTag());
        boolean contentChanged = !content.content().equals(article.getContent());
        boolean sourceChanged = !content.source().equals(article.getContentSource());
        if (contentChanged || sourceChanged
                || !semanticTag.equals(article.getSemanticTag())) {
            String previousSource = article.getContentSource();
            int previousLength = article.getContent() == null ? 0 : article.getContent().length();
            article.update(article.getTitle(), article.getDescription(), content.content(), article.getBroadCategory(),
                    semanticTag, article.getSource(), article.getPublishTime(), content.source());
            mutationCoordinator.execute(() -> repository.save(article));
            if (contentChanged || sourceChanged) {
                log.info("ARTICLE_CACHE_REPLACED url={} oldSource={} newSource={} oldLength={} newLength={} " +
                                "contentChanged={} sourceChanged={}", article.getUrl(), previousSource,
                        content.source(), previousLength, content.content().length(), contentChanged, sourceChanged);
            }
        }
        return toDto(article);
    }

    public List<NewsItemDto> searchForAgent(Long userId, String keyword, int limit) {
        return preferenceService.filterAllowed(userId,
                preparationService.prepare(searchProvider(keyword, limit * 2, 1, false)))
                .stream().limit(limit).toList();
    }

    /** Provider 搜索 + 统一语义标签与文章缓存，不执行用户偏好查询，供独立召回通道复用。 */
    public List<NewsItemDto> searchCurrent(String keyword, int limit) {
        return preparationService.prepare(searchProvider(keyword, Math.max(1, limit), 1, false));
    }

    public List<NewsItemDto> prepareCandidates(List<NewsItemDto> fetched) {
        return preparationService.prepare(fetched);
    }

    private NewsItemDto toDto(ArticleCache article) {
        return new NewsItemDto(article.getTitle(), article.getDescription(), article.getContent(),
                article.getBroadCategory(), article.getSemanticTag(), article.getUrl(), article.getSource(),
                article.getPublishTime(), article.getContentSource());
    }

    private List<NewsItemDto> searchProvider(String keyword, int limit, int page, boolean randomize) {
        try {
            return provider.search(keyword, limit, page, randomize);
        } catch (RuntimeException providerFailure) {
            List<NewsItemDto> cached = List.of();
            try {
                if (databaseFallback != null) cached = databaseFallback.search(keyword, limit);
            } catch (RuntimeException databaseFailure) {
                log.error("NEWS_SERVICE_FALLBACK mode=ARTICLE_CACHE_FAILED query={} reason={}",
                        keyword, databaseFailure.getClass().getSimpleName());
            }
            if (!cached.isEmpty()) {
                log.warn("NEWS_SERVICE_FALLBACK mode=ARTICLE_CACHE query={} count={} reason={}",
                        keyword, cached.size(), providerFailure.getClass().getSimpleName());
                return cached;
            }
            if (provider.resilienceEnabled()) throw new NewsUnavailableException(providerFailure);
            throw providerFailure;
        }
    }
}
