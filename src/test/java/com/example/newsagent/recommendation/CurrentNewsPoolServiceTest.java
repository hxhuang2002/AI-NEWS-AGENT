package com.example.newsagent.recommendation;

import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CurrentNewsPoolServiceTest {
    @Test
    void cachesPoolByCategoryAndKeepsSelectedCategoryAsHardConstraint() {
        AppProperties properties = new AppProperties();
        properties.getRecommendation().getRecall().setCurrentPoolSize(2);
        NewsSearchCacheService search = mock(NewsSearchCacheService.class);
        NewsItemDto tech = news("科技候选", "科技");
        NewsItemDto wrong = news("健康候选", "健康");
        when(search.search("科技", 2, 1, false)).thenReturn(List.of(tech, wrong));
        CurrentNewsPoolService service = new CurrentNewsPoolService(search, properties);

        assertThat(service.currentPool("科技", 1, false)).containsExactly(tech);
        assertThat(service.currentPool("科技", 1, false)).containsExactly(tech);

        verify(search, times(1)).search("科技", 2, 1, false);
    }

    @Test
    void refreshBatchLoadsItsOwnProviderPage() {
        AppProperties properties = new AppProperties();
        properties.getRecommendation().getRecall().setCurrentPoolSize(1);
        NewsSearchCacheService search = mock(NewsSearchCacheService.class);
        NewsItemDto second = news("第二批科技", "科技");
        when(search.search("科技", 1, 2, true)).thenReturn(List.of(second));

        List<NewsItemDto> result = new CurrentNewsPoolService(search, properties)
                .currentPool("科技", 2, true);

        assertThat(result).containsExactly(second);
        verify(search).search("科技", 1, 2, true);
    }

    @Test
    void explicitRefreshBypassesAnUnexpiredPoolSnapshot() {
        AppProperties properties = new AppProperties();
        properties.getRecommendation().getRecall().setCurrentPoolSize(1);
        NewsSearchCacheService search = mock(NewsSearchCacheService.class);
        NewsItemDto first = news("缓存科技", "科技");
        NewsItemDto refreshed = news("刷新科技", "科技");
        when(search.search("科技", 1, 1, false)).thenReturn(List.of(first));
        when(search.search("科技", 1, 1, true)).thenReturn(List.of(refreshed));
        CurrentNewsPoolService service = new CurrentNewsPoolService(search, properties);

        assertThat(service.currentPool("科技", 1, false)).containsExactly(first);
        assertThat(service.currentPool("科技", 1, true)).containsExactly(refreshed);

        verify(search).search("科技", 1, 1, false);
        verify(search).search("科技", 1, 1, true);
    }

    @Test
    void completedTagEnrichmentInvalidatesOldPoolSnapshot() {
        AppProperties properties = new AppProperties();
        properties.getRecommendation().getRecall().setCurrentPoolSize(1);
        NewsSearchCacheService search = mock(NewsSearchCacheService.class);
        NewsItemDto provisional = news("待补标签", "科技");
        NewsItemDto enriched = new NewsItemDto(provisional.title(), provisional.description(), "", "科技",
                "AI Agent", provisional.url(), provisional.source(), provisional.publishTime(), "REMOTE_DESCRIPTION");
        when(search.search("科技", 1, 1, false)).thenReturn(List.of(provisional), List.of(enriched));
        CurrentNewsPoolService service = new CurrentNewsPoolService(search, properties);

        assertThat(service.currentPool("科技", 1, false)).containsExactly(provisional);
        service.onNewsTagsEnriched(new NewsTagsEnrichedEvent("科技", 1, 1));
        assertThat(service.currentPool("科技", 1, false)).containsExactly(enriched);

        verify(search, times(2)).search("科技", 1, 1, false);
    }

    @Test
    void failedExplicitRefreshReturnsLastPoolSnapshot() {
        AppProperties properties = new AppProperties();
        properties.getRecommendation().getRecall().setCurrentPoolSize(1);
        NewsSearchCacheService search = mock(NewsSearchCacheService.class);
        NewsItemDto existing = news("最后成功候选", "科技");
        when(search.search("科技", 1, 1, false)).thenReturn(List.of(existing));
        when(search.search("科技", 1, 1, true)).thenThrow(new IllegalStateException("provider down"));
        CurrentNewsPoolService service = new CurrentNewsPoolService(search, properties);

        assertThat(service.currentPool("科技", 1, false)).containsExactly(existing);
        assertThat(service.currentPool("科技", 1, true)).containsExactly(existing);
    }

    private NewsItemDto news(String title, String category) {
        return new NewsItemDto(title, "摘要", "", category, title,
                "demo://" + title, "测试", LocalDateTime.now(), "REMOTE_DESCRIPTION");
    }
}
