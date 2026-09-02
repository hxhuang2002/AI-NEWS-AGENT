package com.example.newsagent;

import com.example.newsagent.agent.AgentRunCoordinator;
import com.example.newsagent.agent.ToolRegistry;
import com.example.newsagent.dto.AgentRunResult;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleCache;
import com.example.newsagent.entity.KnowledgeMemory;
import com.example.newsagent.repository.AgentTraceRepository;
import com.example.newsagent.repository.ArticleChunkRepository;
import com.example.newsagent.repository.ArticleCacheRepository;
import com.example.newsagent.repository.KnowledgeMemoryRepository;
import com.example.newsagent.repository.RecommendationDecisionRepository;
import com.example.newsagent.repository.RecallRunTraceRepository;
import com.example.newsagent.repository.RecallChannelTraceRepository;
import com.example.newsagent.repository.RecallCandidateTraceRepository;
import com.example.newsagent.repository.RecommendationExposureRepository;
import com.example.newsagent.repository.UserAccountRepository;
import com.example.newsagent.repository.UserArticleReadRepository;
import com.example.newsagent.repository.WebNotificationRepository;
import com.example.newsagent.recommendation.CurrentNewsPoolService;
import com.example.newsagent.recommendation.CandidateMerger;
import com.example.newsagent.recommendation.FeedPageSnapshotService;
import com.example.newsagent.recommendation.NewsSearchCacheService;
import com.example.newsagent.recommendation.RecallContextFactory;
import com.example.newsagent.recommendation.RecommendationExposureTracker;
import com.example.newsagent.service.ArticleContentService;
import com.example.newsagent.service.MemoryService;
import com.example.newsagent.service.NewsService;
import com.example.newsagent.service.PreferenceService;
import com.example.newsagent.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.context.jdbc.SqlConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@Sql(statements = "DELETE FROM article_cache", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD,
        config = @SqlConfig(transactionMode = SqlConfig.TransactionMode.ISOLATED))
class WebFlowIntegrationTest {
    private static final String PHONE = "13800138000";

    @Autowired MockMvc mockMvc;
    @Autowired UserService userService;
    @Autowired UserAccountRepository userRepository;
    @Autowired NewsService newsService;
    @Autowired MemoryService memoryService;
    @Autowired ArticleChunkRepository chunkRepository;
    @Autowired ArticleCacheRepository articleCacheRepository;
    @Autowired KnowledgeMemoryRepository memoryRepository;
    @Autowired UserArticleReadRepository userArticleReadRepository;
    @Autowired PreferenceService preferenceService;
    @Autowired ToolRegistry toolRegistry;
    @Autowired AgentRunCoordinator coordinator;
    @Autowired AgentTraceRepository traceRepository;
    @Autowired RecommendationDecisionRepository decisionRepository;
    @Autowired WebNotificationRepository notificationRepository;
    @Autowired CurrentNewsPoolService currentNewsPoolService;
    @Autowired NewsSearchCacheService newsSearchCacheService;
    @Autowired RecommendationExposureTracker exposureTracker;
    @Autowired FeedPageSnapshotService feedPageSnapshotService;
    @Autowired RecallContextFactory recallContextFactory;
    @Autowired RecallRunTraceRepository recallRunRepository;
    @Autowired RecallChannelTraceRepository recallChannelRepository;
    @Autowired RecallCandidateTraceRepository recallCandidateRepository;
    @Autowired RecommendationExposureRepository recommendationExposureRepository;

    @BeforeEach
    void createUser() {
        currentNewsPoolService.clear();
        newsSearchCacheService.clear();
        exposureTracker.clear();
        feedPageSnapshotService.clear();
        userService.register(PHONE, "secret88", "secret88");
    }

    @Test
    void registrationUsesBCryptAndRedirectsToLogin() throws Exception {
        mockMvc.perform(post("/register").with(csrf())
                        .param("phone", "13900139000")
                        .param("password", "another88")
                        .param("confirmPassword", "another88"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));

        assertThat(userRepository.findByPhone("13900139000").orElseThrow().getPasswordHash())
                .startsWith("$2").doesNotContain("another88");
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void homeAndNewsPagesExposeDirectNewsSearch() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(view().name("index"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("搜索你想看的新闻")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("action=\"/news/search\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("name=\"q\"")));

        mockMvc.perform(get("/news"))
                .andExpect(status().isOk())
                .andExpect(view().name("news"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("DIRECT SEARCH")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("action=\"/news/search\"")));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void directNewsSearchRendersResultsAndReturnsFromDetailToSameQuery() throws Exception {
        mockMvc.perform(get("/news/search").param("q", "AI Agent"))
                .andExpect(status().isOk())
                .andExpect(view().name("news-search"))
                .andExpect(model().attribute("searchQuery", "AI Agent"))
                .andExpect(model().attribute("searchCount", 1))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("开源 AI Agent 进入企业工作流")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("returnQuery=AI%20Agent")));

        mockMvc.perform(get("/news/detail")
                        .param("url", "demo://news/ai-agent")
                        .param("returnQuery", "AI Agent"))
                .andExpect(status().isOk())
                .andExpect(view().name("detail"))
                .andExpect(model().attribute("returnQuery", "AI Agent"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("返回搜索结果")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/news/search?q=AI%20Agent")));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void authenticatedNewsDetailIndexesOnFirstQuestionAndAnswersWithEvidence() throws Exception {
        mockMvc.perform(get("/news"))
                .andExpect(status().isOk())
                .andExpect(view().name("news"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("开源 AI Agent 进入企业工作流")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("data-refresh-recommendation-popup"))));

        mockMvc.perform(get("/news/detail").param("url", "demo://news/ai-agent"))
                .andExpect(status().isOk())
                .andExpect(view().name("detail"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("CHUNK RAG")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("完整正文")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("DEMO_FULL_TEXT"))));

        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        assertThat(chunkRepository.countByUserIdAndSourceUrl(userId, "demo://news/ai-agent")).isZero();
        assertThat(memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(
                userId, "demo://news/ai-agent")).isEmpty();
        assertThat(userArticleReadRepository.findByUserIdAndSourceUrl(userId, "demo://news/ai-agent"))
                .isPresent().get().extracting(read -> read.getOpenCount()).isEqualTo(1);

        mockMvc.perform(post("/api/rag/ask").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"demo://news/ai-agent\",\"question\":\"Agent 为什么需要可审计轨迹？\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").isNotEmpty())
                .andExpect(jsonPath("$.evidence[0].chunkIndex").isNumber())
                .andExpect(jsonPath("$.evidence[0].similarity").isNumber())
                .andExpect(jsonPath("$.indexStatus").value("READY"));

        assertThat(chunkRepository.countByUserIdAndSourceUrl(userId, "demo://news/ai-agent")).isPositive();
        assertThat(memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(userId, "demo://news/ai-agent")
                .orElseThrow().getSemanticTag()).isEqualTo("AI Agent");
        assertThat(memoryService.recentTags(userId)).contains("AI Agent").doesNotContain("科技");
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void categoryTabRefreshesRequestedNewsBatchAndRendersNextBatchLink() throws Exception {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        memoryRepository.save(new KnowledgeMemory(userId, "近期阅读 AI Agent", "AI Agent", "科技",
                "用户近期持续阅读 AI Agent 工具调用与企业应用新闻。", List.of(1.0, 0.0, 0.0),
                "demo://memory/refresh-popup", ArticleContentService.CLEAN_CONTENT_SOURCE));

        mockMvc.perform(get("/news")
                        .param("category", "科技")
                        .param("batch", "2")
                        .param("refresh", "true"))
                .andExpect(status().isOk())
                .andExpect(view().name("news"))
                .andExpect(model().attribute("selectedCategory", "科技"))
                .andExpect(model().attribute("selectedBatch", 2))
                .andExpect(model().attribute("nextBatch", 3))
                .andExpect(model().attribute("feedRefreshed", true))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("已刷新“科技”推荐 · 第 2 批")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-refresh-recommendation-popup")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("本次刷新推荐说明")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Recent · 近期兴趣")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("长期兴趣语义相似")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("相邻主题探索")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("热点与时效")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("↻ 换一批")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("单击标签切换分类，双击标签刷新")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-refresh-url")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/js/news.js")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("batch=3")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("refresh=true")));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    @SuppressWarnings("unchecked")
    void returningFromDetailRestoresExactFeedWithoutRecallOrExposure() throws Exception {
        MockHttpSession session = new MockHttpSession();
        var initial = mockMvc.perform(get("/news").session(session)
                        .param("category", "科技")
                        .param("batch", "2")
                        .param("refresh", "true"))
                .andExpect(status().isOk())
                .andExpect(model().attributeExists("feedViewId"))
                .andReturn();
        String viewId = (String) initial.getModelAndView().getModel().get("feedViewId");
        List<NewsItemDto> original = (List<NewsItemDto>) initial.getModelAndView().getModel().get("news");
        assertThat(viewId).isNotBlank();
        assertThat(original).isNotEmpty();
        long traceCount = recallRunRepository.count();
        long exposureCount = recommendationExposureRepository.count();

        NewsItemDto opened = original.get(0);
        mockMvc.perform(get("/news/detail").session(session)
                        .param("url", opened.url())
                        .param("returnCategory", "科技")
                        .param("returnBatch", "2")
                        .param("returnViewId", viewId))
                .andExpect(status().isOk())
                .andExpect(model().attribute("returnViewId", viewId))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("restore=true")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(viewId)));

        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        assertThat(userArticleReadRepository.findByUserIdAndSourceUrl(userId, opened.url()))
                .isPresent().get().extracting(read -> read.getLastMeaningfulAt()).isNull();
        assertThat(recallContextFactory.create(userId, "科技", original).recentlySeenUrls())
                .doesNotContain(CandidateMerger.normalizeUrl(opened.url()));

        var restoredResult = mockMvc.perform(get("/news").session(session)
                        .param("category", "科技")
                        .param("batch", "2")
                        .param("restore", "true")
                        .param("viewId", viewId))
                .andExpect(status().isOk())
                .andExpect(model().attribute("feedRestored", true))
                .andExpect(model().attribute("feedRefreshed", false))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("已恢复进入详情前的资讯列表")))
                .andReturn();
        List<NewsItemDto> restored = (List<NewsItemDto>) restoredResult.getModelAndView().getModel().get("news");
        assertThat(restored).extracting(NewsItemDto::url)
                .containsExactlyElementsOf(original.stream().map(NewsItemDto::url).toList());
        assertThat(recallRunRepository.count()).isEqualTo(traceCount);
        assertThat(recommendationExposureRepository.count()).isEqualTo(exposureCount);

        mockMvc.perform(post("/api/article/engagement").session(session).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + opened.url()
                                + "\",\"dwellSeconds\":30,\"scrollPercent\":60}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qualified").value(true));
        assertThat(recallContextFactory.create(userId, "科技", original).recentlySeenUrls())
                .contains(CandidateMerger.normalizeUrl(opened.url()));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void selectedCategoryIsHardConstraintForRenderedFeed() throws Exception {
        var result = mockMvc.perform(get("/news").param("category", "健康"))
                .andExpect(status().isOk())
                .andExpect(view().name("news"))
                .andExpect(model().attribute("selectedCategory", "健康"))
                .andReturn();

        @SuppressWarnings("unchecked")
        List<NewsItemDto> news = (List<NewsItemDto>) result.getModelAndView().getModel().get("news");
        assertThat(news).isNotEmpty().allMatch(item -> "健康".equals(item.broadCategory()));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void detailBackLinkReturnsToOriginCategoryBatchAndFeedSnapshot() throws Exception {
        String viewId = "test-feed-view";
        mockMvc.perform(get("/news/detail")
                        .param("url", "demo://news/ai-agent")
                        .param("returnCategory", "科技")
                        .param("returnBatch", "2")
                        .param("returnViewId", viewId))
                .andExpect(status().isOk())
                .andExpect(model().attribute("returnCategory", "科技"))
                .andExpect(model().attribute("returnBatch", 2))
                .andExpect(model().attribute("returnViewId", viewId))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "href=\"/news?category=%E7%A7%91%E6%8A%80&amp;batch=2&amp;restore=true"
                                + "&amp;viewId=" + viewId + "\"")));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void agentPageSupportsUserDrivenMemoryAndLiveNewsSearch() throws Exception {
        mockMvc.perform(get("/agent"))
                .andExpect(status().isOk())
                .andExpect(view().name("agent"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("跨文章记忆与实时新闻联合检索")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("agentSearchForm")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/js/agent-search.js")));

        mockMvc.perform(post("/api/agent/search").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"AI Agent\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newsKeyword").value("AI Agent"))
                .andExpect(jsonPath("$.liveNewsStatus").value("success"))
                .andExpect(jsonPath("$.liveNewsResults[0].title").value(
                        org.hamcrest.Matchers.containsString("AI Agent")))
                .andExpect(jsonPath("$.memoryResults").isArray())
                .andExpect(jsonPath("$.latencyMs").isNumber());
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void agentUsesMultiRecallAndPersistsStructuredOutcome() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        memoryRepository.save(new KnowledgeMemory(userId, "最近关注 AI Agent 工程", "AI Agent", "科技",
                "工具调用、权限边界与可审计轨迹", List.of(1.0, 0.0, 0.0),
                "demo://memory/agent-interest", ArticleContentService.CLEAN_CONTENT_SOURCE));

        AgentRunResult result = coordinator.requestRun(userId, "TEST");

        assertThat(result.status()).isEqualTo("SUCCESS");
        assertThat(toolRegistry.size()).isEqualTo(5);
        assertThat(toolRegistry.buildToolDefinitions().findValuesAsText("name"))
                .containsExactlyInAnyOrder("ReadUserHistory", "SearchMemory", "RecallNewsCandidates",
                        "SearchNews", "SendNotification");
        List<String> toolNames = traceRepository.findByUserIdAndRunIdOrderByStepAscIdAsc(userId, result.runId())
                .stream().map(trace -> trace.getToolName()).toList();
        assertThat(toolNames).contains("ReadUserHistory", "RecallNewsCandidates", "SearchMemory",
                "SendNotification", "FINAL").doesNotContain("SearchNews");
        assertThat(traceRepository.findByUserIdAndRunIdOrderByStepAscIdAsc(userId, result.runId()).stream()
                .filter(trace -> "RecallNewsCandidates".equals(trace.getToolName()))
                .findFirst().orElseThrow().getOutputSummary()).contains("channelCounts", "HOT_FRESH", "count");
        assertThat(notificationRepository.findAllByUserIdOrderByCreatedAtDesc(userId)).hasSize(1);
        var decision = decisionRepository.findFirstByUserIdOrderByCreatedAtDesc(userId).orElseThrow();
        assertThat(decision.getSelectedCandidateId()).isNotBlank();
        assertThat(decision.getRecallSources()).isNotBlank();
        assertThat(decision.getScoreBreakdownJson()).contains("FINAL");
        assertThat(result.message()).contains("【推荐结果】", "【负面偏好检查】");
        var recallRun = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId).stream()
                .filter(run -> "AGENT_MANUAL".equals(run.getTrigger())).findFirst().orElseThrow();
        assertThat(recallRun.getParentRunId()).isEqualTo(result.runId());
    }

    @Test
    void articleChunksRemainIsolatedByUserId() {
        var first = userRepository.findByPhone(PHONE).orElseThrow();
        var second = userService.register("13700137000", "secret99", "secret99");
        NewsItemDto article = newsService.list(first.getId(), "科技").get(0);

        memoryService.recordReadAndIndex(first.getId(), article);

        assertThat(chunkRepository.countByUserIdAndSourceUrl(first.getId(), article.url())).isPositive();
        assertThat(chunkRepository.countByUserIdAndSourceUrl(second.getId(), article.url())).isZero();
    }

    @Test
    void articleChunksAreRebuiltWhenCleanedContentChanges() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        String url = "demo://news/reindex-test";
        NewsItemDto dirty = new NewsItemDto("索引刷新测试", "摘要",
                "首页 > 科技 2026/8/10 来源：测试。旧的污染正文和相关阅读标题会进入向量索引。",
                "科技", "索引", url, "测试来源", LocalDateTime.now(), "SCRAPED_FULL_TEXT");
        NewsItemDto cleaned = new NewsItemDto("索引刷新测试", "摘要",
                "这是清洗后的文章正文，只保留新闻事实内容，不再包含网页导航、作者栏或相关阅读。",
                "科技", "索引", url, "测试来源", LocalDateTime.now(), ArticleContentService.CLEAN_CONTENT_SOURCE);

        memoryService.ensureIndexed(userId, dirty);
        assertThat(chunkRepository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, url))
                .extracting(chunk -> chunk.getTextContent()).anyMatch(text -> text.contains("旧的污染正文"));

        memoryService.ensureIndexed(userId, cleaned);
        assertThat(chunkRepository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, url))
                .extracting(chunk -> chunk.getTextContent())
                .allMatch(text -> text.contains("清洗后的文章正文") && !text.contains("旧的污染正文"));
    }

    @Test
    void unchangedCleanContentKeepsExistingChunksAndEmbeddings() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        String url = "demo://news/reindex-unchanged";
        String content = "第一段干净正文记录已经核验的事件背景、参与方和实施范围。\n\n"
                + "第二段干净正文继续说明后续安排、影响边界和公开数据，不包含其他文章或平台声明。";
        NewsItemDto article = new NewsItemDto("索引无变化测试", "摘要", content,
                "科技", "索引", url, "测试来源", LocalDateTime.now(), ArticleContentService.CLEAN_CONTENT_SOURCE);

        memoryService.ensureIndexed(userId, article);
        var before = chunkRepository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, url);
        var beforeIds = before.stream().map(chunk -> chunk.getId()).toList();
        var beforeTimes = before.stream().map(chunk -> chunk.getCreatedAt()).toList();
        var beforeVectors = before.stream().map(chunk -> chunk.getVector()).toList();

        memoryService.ensureIndexed(userId, article);
        var after = chunkRepository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, url);

        assertThat(after.stream().map(chunk -> chunk.getId()).toList()).isEqualTo(beforeIds);
        assertThat(after.stream().map(chunk -> chunk.getCreatedAt()).toList()).isEqualTo(beforeTimes);
        assertThat(after.stream().map(chunk -> chunk.getVector()).toList()).isEqualTo(beforeVectors);
    }

    @Test
    void descriptionFallbackIsNotIndexedAndFullContentCanUpgradeIt() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        String url = "https://example.test/news/fallback-upgrade";
        NewsItemDto fallback = new NewsItemDto("摘要升级测试", "当前只有一小段摘要。", "当前只有一小段摘要。",
                "科技", "索引", url, "测试来源", LocalDateTime.now(),
                ArticleContentService.DESCRIPTION_FALLBACK_SOURCE);
        NewsItemDto full = new NewsItemDto("摘要升级测试", "当前只有一小段摘要。",
                "第一段是成功抓取的真实正文，包含事件背景、公开事实和明确的数据来源。\n\n" +
                        "第二段继续说明事件影响、后续安排和需要关注的风险，使完整正文能够进入 RAG 向量索引。",
                "科技", "索引", url, "测试来源", LocalDateTime.now(),
                ArticleContentService.CLEAN_CONTENT_SOURCE);

        memoryService.ensureIndexed(userId, fallback);
        assertThat(chunkRepository.countByUserIdAndSourceUrl(userId, url)).isZero();

        memoryService.ensureIndexed(userId, full);
        assertThat(chunkRepository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, url))
                .extracting(chunk -> chunk.getTextContent())
                .anyMatch(text -> text.contains("成功抓取的真实正文"));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void detailShowsFriendlySummaryFallbackWithoutInternalStatus() throws Exception {
        String url = "demo://news/summary-only";
        articleCacheRepository.save(new ArticleCache("暂时只有摘要的新闻", "这是 Provider 返回的新闻摘要。",
                "这是 Provider 返回的新闻摘要。", "科技", "测试", url, "测试来源",
                LocalDateTime.now(), ArticleContentService.DESCRIPTION_FALLBACK_SOURCE));

        mockMvc.perform(get("/news/detail").param("url", url))
                .andExpect(status().isOk())
                .andExpect(view().name("detail"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("暂未获取到完整正文，当前显示新闻摘要。")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("新闻摘要")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                         org.hamcrest.Matchers.containsString(ArticleContentService.DESCRIPTION_FALLBACK_SOURCE))));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void detailAlwaysShowsOriginalArticleLinkForValidRemoteUrl() throws Exception {
        String url = "https://example.test/news/full-article";
        String content = "第一段完整正文介绍事件背景、参与方、实施范围和已经公开的事实信息，"
                + "同时列出可以核验的时间节点与公开数据，确保页面展示的是新闻正文而不是简短摘要。\n\n"
                + "第二段完整正文继续说明后续安排、影响范围和需要关注的风险边界，"
                + "并引用相关机构已经发布的公开回应，使文章具备连续、完整的新闻叙事。\n\n"
                + "第三段补充下一阶段计划和读者需要关注的信息来源，避免使用未经证实的内容。";
        articleCacheRepository.save(new ArticleCache("带原文入口的完整新闻", "新闻摘要", content,
                "科技", "原文入口", url, "测试来源", LocalDateTime.now(),
                ArticleContentService.CLEAN_CONTENT_SOURCE));

        mockMvc.perform(get("/news/detail").param("url", url))
                .andExpect(status().isOk())
                .andExpect(view().name("detail"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("source-flag\">完整正文")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("查看原文 ↗")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("href=\"" + url + "\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("target=\"_blank\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("rel=\"noopener noreferrer nofollow\"")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("当前显示新闻摘要"))));
    }

    @Test
    void repeatedSemanticTagInOldArticleCacheIsUpdatedWhenNewsIsFetchedAgain() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        String url = "demo://news/ai-agent";
        articleCacheRepository.save(new ArticleCache("开源 AI Agent 进入企业工作流", "企业正在部署智能体。",
                "", "科技", "综合科技", url, "Demo News Lab", LocalDateTime.now(),
                ArticleContentService.REMOTE_DESCRIPTION_SOURCE));

        NewsItemDto item = newsService.list(userId, "科技").stream()
                .filter(news -> news.url().equals(url)).findFirst().orElseThrow();

        assertThat(item.semanticTag()).isEqualTo("AI Agent").isNotEqualTo(item.broadCategory());
        assertThat(articleCacheRepository.findByUrl(url).orElseThrow().getSemanticTag()).isEqualTo("AI Agent");
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void dislikeStoresSpecificSemanticTagInsteadOfWholeCategory() throws Exception {
        mockMvc.perform(post("/news/dislike").with(csrf())
                        .param("keyword", "睡眠健康")
                        .param("broadCategory", "健康")
                        .param("returnCategory", "健康"))
                .andExpect(status().is3xxRedirection());

        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        assertThat(preferenceService.blocked(userId))
                .extracting(preference -> preference.getKeyword())
                .contains("睡眠健康")
                .doesNotContain("健康");
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void invalidDislikeTagFallsBackToExplicitBroadCategoryPreference() throws Exception {
        mockMvc.perform(post("/news/dislike").with(csrf())
                        .param("keyword", "突然")
                        .param("broadCategory", "健康")
                        .param("returnCategory", "健康"))
                .andExpect(status().is3xxRedirection());

        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        assertThat(preferenceService.blocked(userId))
                .extracting(preference -> preference.getKeyword())
                .contains("健康")
                .doesNotContain("突然");
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void dislikeCanStoreValidatedOpenSemanticTagWithItsNewsContext() throws Exception {
        mockMvc.perform(post("/news/dislike").with(csrf())
                        .param("keyword", "低空经济")
                        .param("broadCategory", "财经")
                        .param("title", "低空经济带动通航产业投资")
                        .param("description", "多地公布相关产业规划")
                        .param("returnCategory", "财经"))
                .andExpect(status().is3xxRedirection());

        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        assertThat(preferenceService.blocked(userId))
                .extracting(preference -> preference.getKeyword())
                .contains("低空经济");
    }

    @Test
    void recentTagsFiltersLegacyRhetoricalMemoryTag() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        memoryRepository.save(new KnowledgeMemory(userId, "一项活动引发讨论", "重磅", "健康",
                "公开信息只说明活动受到关注，没有提供可复用的具体健康主题。", List.of(0.1, 0.2),
                "demo://memory/legacy-dirty-tag", ArticleContentService.CLEAN_CONTENT_SOURCE));

        assertThat(memoryService.recentTags(userId)).doesNotContain("重磅", "健康");
    }

    @Test
    void concreteEventTagFlowsThroughArticleCacheAndKnowledgeMemory() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        String url = "demo://news/iphone-price-memory";
        String content = "苹果正在评估新一代手机的产品定价，公开信息显示部分新款机型售价可能调整。"
                .repeat(5);
        articleCacheRepository.save(new ArticleCache("iPhone最高或涨价1350元", "新款苹果手机售价可能上涨。",
                content, "科技", "综合科技", url, "测试来源", LocalDateTime.now(),
                ArticleContentService.CLEAN_CONTENT_SOURCE));

        NewsItemDto article = newsService.article(url);
        assertThat(article.semanticTag()).isEqualTo("iPhone涨价");
        assertThat(articleCacheRepository.findByUrl(url).orElseThrow().getSemanticTag()).isEqualTo("iPhone涨价");

        memoryService.recordReadAndIndex(userId, article);
        assertThat(memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(userId, url)
                .orElseThrow().getSemanticTag()).isEqualTo("iPhone涨价");
        assertThat(memoryService.recentTags(userId)).contains("iPhone涨价").doesNotContain("综合科技", "科技");
    }

    @Test
    void repeatedMeaningfulReadUpdatesOneKnowledgeMemoryInsteadOfInsertingDuplicate() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        NewsItemDto article = newsService.list(userId, "科技").stream()
                .filter(item -> "demo://news/ai-agent".equals(item.url())).findFirst().orElseThrow();

        memoryService.recordReadAndIndex(userId, article);
        memoryService.recordReadAndIndex(userId, article);

        assertThat(memoryRepository.countByUserIdAndSourceUrl(userId, article.url())).isEqualTo(1);
        assertThat(memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(userId, article.url())
                .orElseThrow().getReadCount()).isEqualTo(1);
    }

    @Test
    void nextMeaningfulReadConsolidatesLegacyDuplicateMemories() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        newsService.list(userId, "科技");
        NewsItemDto article = newsService.article("demo://news/ai-agent");
        memoryRepository.save(new KnowledgeMemory(userId, article.title(), article.semanticTag(),
                article.broadCategory(), article.content(), List.of(0.1, 0.2), article.url(),
                article.contentSource()));
        memoryRepository.save(new KnowledgeMemory(userId, article.title(), article.semanticTag(),
                article.broadCategory(), article.content(), List.of(0.1, 0.2), article.url(),
                article.contentSource()));

        memoryService.recordReadAndIndex(userId, article);

        assertThat(memoryRepository.countByUserIdAndSourceUrl(userId, article.url())).isEqualTo(1);
        assertThat(memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(userId, article.url())
                .orElseThrow().getReadCount()).isEqualTo(2);
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void longArticleSavesBoundedKnowledgeMemoryAndBuildsChunks() throws Exception {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        String url = "demo://news/long-memory-boundary";
        String longContent = "这是一段用于验证长正文阅读记忆、文本切片和向量索引能够正常持久化的测试内容。"
                .repeat(180);
        assertThat(longContent.length()).isGreaterThan(5_000);
        articleCacheRepository.save(new ArticleCache("AI Agent 长文章记忆边界测试", "长正文测试摘要", longContent,
                "科技", "AI Agent", url, "测试来源", LocalDateTime.now(),
                ArticleContentService.CLEAN_CONTENT_SOURCE));

        mockMvc.perform(get("/news/detail").param("url", url))
                .andExpect(status().isOk())
                .andExpect(view().name("detail"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                         org.hamcrest.Matchers.containsString("向量索引暂不可用"))));

        assertThat(memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(userId, url)).isEmpty();
        assertThat(chunkRepository.countByUserIdAndSourceUrl(userId, url)).isZero();
        mockMvc.perform(get("/api/article/index-status").param("url", url))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stage").value("SHORT_READ"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("短期阅读")));
        mockMvc.perform(post("/api/article/engagement").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\",\"dwellSeconds\":30,\"scrollPercent\":60}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qualified").value(true))
                .andExpect(jsonPath("$.indexStatus").value("READY"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("索引完成")));

        mockMvc.perform(get("/api/article/index-status").param("url", url))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("READY"))
                .andExpect(jsonPath("$.stage").value("READY"))
                .andExpect(jsonPath("$.total").value(org.hamcrest.Matchers.greaterThan(1)));

        memoryRepository.flush();
        var memory = memoryRepository.findFirstByUserIdAndSourceUrlOrderByTimestampDesc(userId, url).orElseThrow();
        assertThat(memory.getTextContent())
                .hasSize(KnowledgeMemory.MAX_TEXT_CONTENT_LENGTH)
                .endsWith("…");
        assertThat(chunkRepository.countByUserIdAndSourceUrl(userId, url)).isGreaterThan(1);
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void pageRefreshPersistsVisualRecallTraceAndDoesNotConsumeNotificationQuota() throws Exception {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        notificationRepository.save(new com.example.newsagent.entity.WebNotification(
                userId, "已有主动通知", "用于验证页面刷新不会计数", "/notifications"));
        long beforeNotifications = notificationRepository.countByUserIdAndCreatedAtBetween(userId,
                java.time.LocalDate.now().atStartOfDay(), java.time.LocalDate.now().plusDays(1).atStartOfDay());

        for (int i = 0; i < 10; i++) {
            newsService.list(userId, "科技", i % NewsService.MAX_FEED_BATCH + 1, true);
        }

        var runs = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId);
        assertThat(runs).hasSizeGreaterThanOrEqualTo(10);
        var latest = runs.get(0);
        assertThat(latest.getTrigger()).isEqualTo("PAGE_REFRESH");
        assertThat(latest.getSelectedCategory()).isEqualTo("科技");
        assertThat(recallChannelRepository.findByTraceIdAndUserIdOrderByIdAsc(latest.getTraceId(), userId))
                .hasSize(4)
                .extracting(channel -> channel.getSource())
                .containsExactlyInAnyOrder("RECENT_INTEREST", "SEMANTIC", "EXPLORATION", "HOT_FRESH");
        assertThat(recallCandidateRepository.findByTraceIdAndUserIdOrderByFinalPositionAscIdAsc(
                latest.getTraceId(), userId)).anyMatch(candidate -> candidate.getFinalPosition() != null);
        assertThat(recommendationExposureRepository.count()).isPositive();
        assertThat(notificationRepository.countByUserIdAndCreatedAtBetween(userId,
                java.time.LocalDate.now().atStartOfDay(), java.time.LocalDate.now().plusDays(1).atStartOfDay()))
                .isEqualTo(beforeNotifications);

        mockMvc.perform(get("/recommendation/recall"))
                .andExpect(status().isOk()).andExpect(view().name("recall-dashboard"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("今日主动通知")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("页面个性化")));
        mockMvc.perform(get("/recommendation/recall/{traceId}", latest.getTraceId()))
                .andExpect(status().isOk()).andExpect(view().name("recall-detail"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("候选融合、过滤与分数")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("最终前 6")));
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void realReadChangesInterestSnapshotWhilePlainRefreshDoesNotInventTags() throws Exception {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        newsService.list(userId, "科技", 1, true);
        var before = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId).get(0);
        assertThat(before.getInterestSnapshotJson()).doesNotContain("AI Agent");

        mockMvc.perform(get("/news/detail").param("url", "demo://news/ai-agent"))
                .andExpect(status().isOk());
        newsService.list(userId, "科技", 2, true);
        var afterOpen = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId).get(0);
        assertThat(afterOpen.getInterestSnapshotJson()).doesNotContain("AI Agent");

        mockMvc.perform(post("/api/article/engagement").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"demo://news/ai-agent\",\"dwellSeconds\":30,\"scrollPercent\":60}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qualified").value(true));
        newsService.list(userId, "科技", 3, true);
        var afterRead = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId).get(0);
        assertThat(afterRead.getInterestSnapshotJson()).contains("AI Agent", "readCount", "lastReadAt");
        assertThat(afterRead.getInterestChangeJson()).contains("AI Agent", "newReadDetected");

        newsService.list(userId, "科技", 4, true);
        var plainRefresh = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId).get(0);
        assertThat(plainRefresh.getInterestSnapshotJson()).contains("AI Agent");
        assertThat(plainRefresh.getInterestChangeJson())
                .contains("本次刷新前没有新增阅读行为")
                .doesNotContain("随机");
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void blockedCandidateAndExplorationEmptyReasonAreVisibleInTrace() {
        Long userId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        preferenceService.block(userId, "AI Agent", "科技", "开源 AI Agent 进入企业工作流",
                "企业开始采用智能代理");
        newsService.list(userId, "全部", 1, true);
        var latest = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(userId).get(0);
        assertThat(latest.getBlockedSnapshotJson()).contains("AI Agent");
        assertThat(recallCandidateRepository.findByTraceIdAndUserIdOrderByFinalPositionAscIdAsc(
                latest.getTraceId(), userId))
                .anyMatch(candidate -> "BLOCKED_PREFERENCE".equals(candidate.getFilterReason()));

        var exploration = recallChannelRepository.findByTraceIdAndUserIdOrderByIdAsc(
                latest.getTraceId(), userId).stream()
                .filter(channel -> "EXPLORATION".equals(channel.getSource())).findFirst().orElseThrow();
        if ("EMPTY".equals(exploration.getStatus())) {
            assertThat(exploration.getInputSummaryJson()).contains("emptyReason").doesNotContain("FAILED");
        }
    }

    @Test
    @WithMockUser(username = PHONE, roles = "USER")
    void recallTraceDetailIsIsolatedToCurrentUser() throws Exception {
        Long firstUserId = userRepository.findByPhone(PHONE).orElseThrow().getId();
        newsService.list(firstUserId, "科技", 1, true);
        String firstTraceId = recallRunRepository.findTop50ByUserIdOrderByCreatedAtDescIdDesc(firstUserId)
                .get(0).getTraceId();
        userService.register("13600136000", "secret77", "secret77");

        mockMvc.perform(get("/recommendation/recall/{traceId}", firstTraceId)
                        .with(user("13600136000").roles("USER")))
                .andExpect(status().is4xxClientError());
    }
}
