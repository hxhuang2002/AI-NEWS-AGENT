package com.example.newsagent.recommendation;

import com.example.newsagent.client.LlmClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class RecallChannelsTest {
    private final AppProperties appProperties = new AppProperties();
    private final CandidateMerger merger = new CandidateMerger();

    @Test
    void recentInterestRecallsCandidatesFromSelectedCategoryPoolOnly() {
        NewsItemDto health = news("睡眠管理新方法", "健康", "睡眠健康");
        NewsItemDto tech = news("睡眠算法芯片", "科技", "芯片");
        RecallContext context = context("健康", Map.of("睡眠健康", 1.0), List.of(), List.of(health, tech));

        List<CandidateNews> result = new RecentInterestRecallChannel(merger, appProperties).recall(context);

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.news()).isEqualTo(health);
            assertThat(candidate.recallSources()).contains(RecallSource.RECENT_INTEREST);
        });
    }

    @Test
    void recentInterestIndependentlySearchesNewsApiForTopInterest() {
        TopicNewsRecallService topicRecall = mock(TopicNewsRecallService.class);
        NewsItemDto apiCandidate = news("AI Agent进入制造业", "科技", "AI Agent");
        when(topicRecall.search(eq(RecallSource.RECENT_INTEREST), anyList())).thenReturn(List.of(
                new TopicNewsRecallService.TopicHit(apiCandidate, "AI Agent", 1.0, 1.0)));
        RecallContext context = context("科技", Map.of("AI Agent", 1.0), List.of(), List.of());

        List<CandidateNews> result = new RecentInterestRecallChannel(merger, appProperties, topicRecall)
                .recall(context);

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.news()).isEqualTo(apiCandidate);
            assertThat(candidate.matchedInterests()).contains("AI Agent");
            assertThat(candidate.recallSources()).contains(RecallSource.RECENT_INTEREST);
            assertThat(candidate.providerRankScore()).isEqualTo(1.0);
        });
        verify(topicRecall).search(eq(RecallSource.RECENT_INTEREST), argThat(topics ->
                topics.size() == 1 && topics.get(0).topic().equals("AI Agent")));
    }

    @Test
    void semanticRecallUsesCachedCurrentCandidateVectorsWithoutSynchronousEmbedding() {
        CandidateVectorService vectors = mock(CandidateVectorService.class);
        NewsItemDto close = news("语义接近", "科技", "AI Agent");
        NewsItemDto far = news("语义较远", "科技", "芯片");
        when(vectors.cachedVectors(anyList())).thenReturn(Map.of(
                CandidateMerger.normalizeUrl(close.url()), List.of(1.0, 0.0),
                CandidateMerger.normalizeUrl(far.url()), List.of(0.0, 1.0)));

        List<CandidateNews> result = new SemanticRecallChannel(vectors, appProperties)
                .recall(context("科技", Map.of(), List.of(1.0, 0.0), List.of(close, far)));

        assertThat(result).extracting(candidate -> candidate.news().title()).containsExactly("语义接近");
        verify(vectors).cachedVectors(List.of(close, far));
        verify(vectors, never()).vectorFor(any());
    }

    @Test
    void explorationUsesCachedTopicsAndReturnsCurrentCategoryCandidate() {
        LlmClient llm = mock(LlmClient.class);
        Executor doNotRunBackground = command -> { };
        ExplorationRecallChannel channel = new ExplorationRecallChannel(llm, new ObjectMapper(), merger,
                appProperties, doNotRunBackground);
        NewsItemDto candidate = news("网络安全平台升级", "科技", "网络安全");
        RecallContext context = context("科技", Map.of("AI Agent", 1.0), List.of(), List.of(candidate));
        channel.putCachedTopics(1L, "科技", List.of("网络安全"));

        List<CandidateNews> result = channel.recall(context);

        assertThat(result).singleElement().satisfies(item ->
                assertThat(item.recallSources()).contains(RecallSource.EXPLORATION));
        verifyNoInteractions(llm);
    }

    @Test
    void explorationIndependentlySearchesNewsApiForLlmTopic() {
        LlmClient llm = mock(LlmClient.class);
        TopicNewsRecallService topicRecall = mock(TopicNewsRecallService.class);
        Executor doNotRunBackground = command -> { };
        ExplorationRecallChannel channel = new ExplorationRecallChannel(llm, new ObjectMapper(), merger,
                appProperties, doNotRunBackground, topicRecall);
        NewsItemDto apiCandidate = news("机器人走进仓储物流", "科技", "机器人");
        when(topicRecall.search(eq(RecallSource.EXPLORATION), anyList())).thenReturn(List.of(
                new TopicNewsRecallService.TopicHit(apiCandidate, "机器人", 1.0, 1.0)));
        RecallContext context = context("科技", Map.of("AI Agent", 1.0), List.of(), List.of());
        channel.putCachedTopics(1L, "科技", List.of("机器人"));

        List<CandidateNews> result = channel.recall(context);

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.news()).isEqualTo(apiCandidate);
            assertThat(candidate.matchedInterests()).contains("机器人");
            assertThat(candidate.recallSources()).contains(RecallSource.EXPLORATION);
            assertThat(candidate.providerRankScore()).isEqualTo(1.0);
        });
        verify(topicRecall).search(eq(RecallSource.EXPLORATION), argThat(topics ->
                topics.size() == 1 && topics.get(0).topic().equals("机器人")));
        verifyNoInteractions(llm);
    }

    @Test
    void explorationKeepsNovelApiTopicWhenReturnedTagOverlapsExistingInterest() {
        LlmClient llm = mock(LlmClient.class);
        TopicNewsRecallService topicRecall = mock(TopicNewsRecallService.class);
        Executor doNotRunBackground = command -> { };
        ExplorationRecallChannel channel = new ExplorationRecallChannel(llm, new ObjectMapper(), merger,
                appProperties, doNotRunBackground, topicRecall);
        NewsItemDto apiCandidate = news("半导体设备国产化提速", "科技", "芯片");
        when(topicRecall.search(eq(RecallSource.EXPLORATION), anyList())).thenReturn(List.of(
                new TopicNewsRecallService.TopicHit(apiCandidate, "半导体设备", 1.0, 0.9)));
        RecallContext context = context("科技", Map.of("芯片", 1.0), List.of(), List.of());
        channel.putCachedTopics(1L, "科技", List.of("半导体设备"));

        List<CandidateNews> result = channel.recall(context);

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.news()).isEqualTo(apiCandidate);
            assertThat(candidate.matchedInterests()).contains("半导体设备");
            assertThat(candidate.recallSources()).contains(RecallSource.EXPLORATION);
        });
    }

    @Test
    void explorationFallsBackToUnseenCurrentPoolTopicWhenTopicApiIsEmpty() {
        LlmClient llm = mock(LlmClient.class);
        TopicNewsRecallService topicRecall = mock(TopicNewsRecallService.class);
        when(topicRecall.search(eq(RecallSource.EXPLORATION), anyList())).thenReturn(List.of());
        Executor doNotRunBackground = command -> { };
        ExplorationRecallChannel channel = new ExplorationRecallChannel(llm, new ObjectMapper(), merger,
                appProperties, doNotRunBackground, topicRecall);
        NewsItemDto existing = news("AI Agent工作流", "科技", "AI Agent");
        NewsItemDto unseen = news("智能汽车产业链升级", "科技", "智能汽车");
        RecallContext context = context("科技", Map.of("AI Agent", 1.0), List.of(), List.of(existing, unseen));
        channel.putCachedTopics(1L, "科技", List.of("机器人"));

        List<CandidateNews> result = channel.recall(context);

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.news()).isEqualTo(unseen);
            assertThat(candidate.matchedInterests()).contains("智能汽车");
            assertThat(candidate.recallSources()).contains(RecallSource.EXPLORATION);
        });
    }

    @Test
    void hotFreshSupportsColdStartWithinSelectedCategory() {
        NewsItemDto health = news("冷启动健康热点", "健康", "运动健康");
        RecallContext context = context("健康", Map.of(), List.of(), List.of(health));

        List<CandidateNews> result = new HotFreshRecallChannel(appProperties).recall(context);

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.news().broadCategory()).isEqualTo("健康");
            assertThat(candidate.recallSources()).contains(RecallSource.HOT_FRESH);
        });
    }

    @Test
    void slowExplorationLlmDoesNotBlockPageRecall() {
        LlmClient llm = mock(LlmClient.class);
        when(llm.complete(anyString(), anyString())).thenAnswer(invocation -> {
            Thread.sleep(5_000);
            return "{\"topics\":[\"机器人\"]}";
        });
        ExecutorService background = Executors.newSingleThreadExecutor();
        try {
            ExplorationRecallChannel channel = new ExplorationRecallChannel(llm, new ObjectMapper(), merger,
                    appProperties, background);
            RecallContext context = context("科技", Map.of("AI Agent", 1.0), List.of(),
                    List.of(news("机器人产业", "科技", "机器人")));

            List<CandidateNews> result = assertTimeout(java.time.Duration.ofMillis(500),
                    () -> channel.recall(context));

            assertThat(result).isNotEmpty();
        } finally {
            background.shutdownNow();
        }
    }

    private RecallContext context(String category, Map<String, Double> interests,
                                  List<Double> profile, List<NewsItemDto> pool) {
        return new RecallContext(1L, category, LocalDateTime.now(), List.of(), List.of(), Set.of(), interests,
                profile, pool, Map.of());
    }

    private NewsItemDto news(String title, String category, String tag) {
        return new NewsItemDto(title, title + "摘要", "", category, tag, "demo://" + title,
                "测试", LocalDateTime.now().minusHours(1), "REMOTE_DESCRIPTION");
    }
}
