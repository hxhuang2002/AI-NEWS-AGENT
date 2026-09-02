package com.example.newsagent.controller;

import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.recommendation.FeedAgentDecision;
import com.example.newsagent.recommendation.FeedItem;
import com.example.newsagent.recommendation.FeedPageSnapshotService;
import com.example.newsagent.recommendation.NewsSearchCacheService;
import com.example.newsagent.service.ArticleContentService;
import com.example.newsagent.service.ArticleEngagementService;
import com.example.newsagent.service.ArticleIndexService;
import com.example.newsagent.service.CurrentUserService;
import com.example.newsagent.service.NewsService;
import com.example.newsagent.service.PreferenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class NewsController {
    private static final Logger log = LoggerFactory.getLogger(NewsController.class);
    private final CurrentUserService currentUserService;
    private final NewsService newsService;
    private final ArticleEngagementService engagementService;
    private final ArticleIndexService indexService;
    private final PreferenceService preferenceService;
    private final AppProperties.Rag ragProperties;
    private final FeedPageSnapshotService feedSnapshotService;
    private final NewsSearchCacheService newsSearchService;

    public NewsController(CurrentUserService currentUserService, NewsService newsService,
                          ArticleEngagementService engagementService, ArticleIndexService indexService,
                          PreferenceService preferenceService, AppProperties appProperties,
                          FeedPageSnapshotService feedSnapshotService,
                          NewsSearchCacheService newsSearchService) {
        this.currentUserService = currentUserService;
        this.newsService = newsService;
        this.engagementService = engagementService;
        this.indexService = indexService;
        this.preferenceService = preferenceService;
        this.ragProperties = appProperties.getRag();
        this.feedSnapshotService = feedSnapshotService;
        this.newsSearchService = newsSearchService;
    }

    @GetMapping("/news")
    public String news(@RequestParam(defaultValue = "全部") String category,
                       @RequestParam(defaultValue = "1") int batch,
                       @RequestParam(defaultValue = "false") boolean refresh,
                       @RequestParam(defaultValue = "false") boolean restore,
                       @RequestParam(required = false) String viewId,
                       Model model) {
        var user = currentUserService.require();
        String selectedCategory = NewsService.normalizeCategory(category);
        int selectedBatch = NewsService.normalizeBatch(batch);
        model.addAttribute("categories", NewsService.CATEGORIES);
        model.addAttribute("selectedCategory", selectedCategory);
        model.addAttribute("selectedBatch", selectedBatch);
        model.addAttribute("nextBatch", selectedBatch >= NewsService.MAX_FEED_BATCH ? 1 : selectedBatch + 1);
        model.addAttribute("feedRefreshed", refresh);
        model.addAttribute("feedRestored", false);
        model.addAttribute("refreshRecommendationItems", java.util.List.of());
        model.addAttribute("refreshPersonalizedCount", 0);
        if (restore && !refresh) {
            var snapshot = feedSnapshotService.restore(
                    user.getId(), viewId, selectedCategory, selectedBatch).orElse(null);
            if (snapshot != null) {
                applyFeedModel(model, snapshot.items(), snapshot.metadata(), snapshot.feedAgentDecision());
                model.addAttribute("feedViewId", viewId);
                model.addAttribute("feedRestored", true);
                return "news";
            }
        }
        try {
            var feed = newsService.feed(user.getId(), selectedCategory, selectedBatch, refresh);
            applyFeedModel(model, feed.items(), feed.metadata(), feed.feedAgentDecision());
            model.addAttribute("feedViewId", feedSnapshotService.save(
                    user.getId(), selectedCategory, selectedBatch, feed));
        } catch (Exception primaryFailure) {
            log.warn("NEWS_PAGE category={} batch={} refresh={} status=FALLBACK reason={}",
                    selectedCategory, selectedBatch, refresh, safeMessage(primaryFailure));
            try {
                var cached = newsService.cachedList(user.getId(), selectedCategory);
                applyFeedModel(model, cached, java.util.List.of(), FeedAgentDecision.disabled());
                model.addAttribute("feedViewId", feedSnapshotService.save(user.getId(), selectedCategory,
                        selectedBatch, cached, java.util.List.of(), FeedAgentDecision.disabled()));
                model.addAttribute("error", "实时新闻暂不可用，已展示最近缓存。");
            } catch (Exception cacheFailure) {
                log.error("NEWS_PAGE category={} batch={} refresh={} status=EMPTY_FALLBACK reason={}",
                        selectedCategory, selectedBatch, refresh, safeMessage(cacheFailure), cacheFailure);
                model.addAttribute("news", java.util.List.of());
                model.addAttribute("error", "新闻服务暂时繁忙，请稍后重试；页面其他功能仍可使用。");
            }
        }
        return "news";
    }

    @GetMapping("/news/search")
    public String search(@RequestParam(name = "q", defaultValue = "") String rawQuery, Model model) {
        currentUserService.require();
        String query = normalizeSearchQuery(rawQuery);
        model.addAttribute("searchQuery", query);
        model.addAttribute("searchResults", java.util.List.of());
        model.addAttribute("searchCount", 0);
        model.addAttribute("searchPerformed", !query.isBlank());
        if (query.isBlank()) return "news-search";
        if (query.length() > 80) {
            model.addAttribute("searchError", "搜索关键词不能超过 80 个字符。");
            return "news-search";
        }
        try {
            var results = newsSearchService.search(query, 20, 1, false);
            model.addAttribute("searchResults", results);
            model.addAttribute("searchCount", results.size());
        } catch (RuntimeException failure) {
            log.warn("NEWS_USER_SEARCH query={} status=FAILED reason={}", query, safeMessage(failure));
            model.addAttribute("searchError", "暂时无法完成搜索，请稍后重试。");
        }
        return "news-search";
    }

    @GetMapping("/news/detail")
    public String detail(@RequestParam String url,
                         @RequestParam(required = false) String returnCategory,
                         @RequestParam(defaultValue = "1") int returnBatch,
                         @RequestParam(required = false) String returnViewId,
                         @RequestParam(required = false) String returnQuery,
                         Model model) {
        var user = currentUserService.require();
        NewsItemDto article = newsService.article(url);
        engagementService.recordOpen(user.getId(), article.url());
        indexService.markShortRead(user.getId(), article.url());
        if (ragProperties.isIndexOnOpen()) {
            engagementService.recordEngagement(user.getId(), article.url(), 0, 0,
                    ArticleEngagementService.Reason.INDEX_ON_OPEN);
            indexService.request(user.getId(), article);
        }
        model.addAttribute("article", article);
        String resolvedReturnCategory = returnCategory == null || returnCategory.isBlank()
                ? NewsService.normalizeCategory(article.broadCategory())
                : NewsService.normalizeCategory(returnCategory);
        model.addAttribute("returnCategory", resolvedReturnCategory);
        model.addAttribute("returnBatch", NewsService.normalizeBatch(returnBatch));
        model.addAttribute("returnViewId", returnViewId == null ? "" : returnViewId.trim());
        model.addAttribute("returnQuery", normalizeSearchQuery(returnQuery));
        model.addAttribute("summaryFallback", ArticleContentService.isSummaryOnlySource(article.contentSource()));
        model.addAttribute("engagementMinSeconds", ragProperties.getEngagementMinSeconds());
        model.addAttribute("engagementMinScrollPercent", ragProperties.getEngagementMinScrollPercent());
        model.addAttribute("originalUrlAvailable", article.url() != null
                && (article.url().startsWith("http://") || article.url().startsWith("https://")));
        return "detail";
    }

    @PostMapping("/news/dislike")
    public String dislike(@RequestParam String keyword, @RequestParam String broadCategory,
                          @RequestParam(defaultValue = "") String title,
                          @RequestParam(defaultValue = "") String description,
                          @RequestParam(defaultValue = "全部") String returnCategory, RedirectAttributes attributes) {
        String storedKeyword = preferenceService.block(currentUserService.require().getId(), keyword, broadCategory,
                title, description);
        attributes.addFlashAttribute("success", "已记录“不感兴趣”：" + storedKeyword);
        return "redirect:/news?category=" + java.net.URLEncoder.encode(returnCategory, java.nio.charset.StandardCharsets.UTF_8);
    }

    private String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName()
                : message.replaceAll("[\\r\\n]+", " ");
    }

    private String normalizeSearchQuery(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n\\t]+", " ").trim();
    }

    private void applyFeedModel(Model model, java.util.List<NewsItemDto> items,
                                java.util.List<FeedItem> metadata, FeedAgentDecision decision) {
        model.addAttribute("news", items == null ? java.util.List.of() : items);
        var visiblePersonalized = (metadata == null ? java.util.List.<FeedItem>of() : metadata).stream()
                .filter(item -> item.personalized() && !item.recallSources().isEmpty())
                .toList();
        model.addAttribute("refreshRecommendationItems", visiblePersonalized);
        model.addAttribute("refreshPersonalizedCount", visiblePersonalized.size());
        FeedAgentDecision safeDecision = decision == null ? FeedAgentDecision.disabled() : decision;
        model.addAttribute("feedAgentDecision", safeDecision);
        model.addAttribute("feedAgentApplied", safeDecision.isApplied());
        model.addAttribute("feedAgentAttempted", safeDecision.isAttempted());
    }
}
