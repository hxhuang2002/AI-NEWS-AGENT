package com.example.newsagent.recommendation;

import com.example.newsagent.client.EmbeddingClient;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleCache;
import com.example.newsagent.repository.ArticleCacheRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CandidateVectorServiceTest {
    @Test
    void bulkCacheReturnsReusableVectorWithoutAnotherEmbeddingCall() {
        ArticleCacheRepository repository = mock(ArticleCacheRepository.class);
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        NewsItemDto news = new NewsItemDto("缓存命中", "摘要", "", "科技", "AI Agent",
                "https://example.test/cache-hit", "测试", LocalDateTime.now(), "REMOTE_DESCRIPTION");
        ArticleCache cache = new ArticleCache(news.title(), news.description(), news.content(), news.broadCategory(),
                news.semanticTag(), news.url(), news.source(), news.publishTime(), news.contentSource());
        when(repository.findByUrl(news.url())).thenReturn(Optional.of(cache));
        when(embedding.embed(anyString())).thenReturn(List.of(1.0, 0.0));
        CandidateVectorService service = new CandidateVectorService(repository, embedding,
                new ArticleCacheMutationCoordinator(), Runnable::run,
                new com.example.newsagent.config.AppProperties());
        service.vectorFor(news);
        when(repository.findAllByUrlIn(List.of(news.url()))).thenReturn(List.of(cache));

        assertThat(service.cachedVectors(List.of(news)))
                .containsEntry(CandidateMerger.normalizeUrl(news.url()), List.of(1.0, 0.0));
        verify(embedding, times(1)).embed(anyString());
    }

    @Test
    void reusesVectorWhenLightweightTextHashIsUnchanged() {
        ArticleCacheRepository repository = mock(ArticleCacheRepository.class);
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        NewsItemDto news = new NewsItemDto("AI Agent 工程", "工具调用与审计", "完整正文不应进入候选向量",
                "科技", "AI Agent", "https://example.test/agent", "测试", LocalDateTime.now(), "CLEAN");
        ArticleCache cache = new ArticleCache(news.title(), news.description(), news.content(), news.broadCategory(),
                news.semanticTag(), news.url(), news.source(), news.publishTime(), news.contentSource());
        when(repository.findByUrl(news.url())).thenReturn(Optional.of(cache));
        when(embedding.embed(anyString())).thenReturn(List.of(1.0, 0.0));
        CandidateVectorService service = new CandidateVectorService(repository, embedding,
                new ArticleCacheMutationCoordinator(), Runnable::run, new com.example.newsagent.config.AppProperties());

        assertThat(service.vectorFor(news)).containsExactly(1.0, 0.0);
        assertThat(service.vectorFor(news)).containsExactly(1.0, 0.0);

        verify(embedding, times(1)).embed("AI Agent 工程\n工具调用与审计\nAI Agent");
        verify(repository, times(1)).save(cache);
    }

    @Test
    void missingVectorsAreOnlyScheduledAndNeverEmbeddedOnPageCallerThread() {
        ArticleCacheRepository repository = mock(ArticleCacheRepository.class);
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        NewsItemDto news = new NewsItemDto("待预热", "摘要", "", "科技", "机器人",
                "https://example.test/warm", "测试", LocalDateTime.now(), "REMOTE_DESCRIPTION");
        when(repository.findAllByUrlIn(any())).thenReturn(List.of());
        AtomicInteger scheduled = new AtomicInteger();
        CandidateVectorService service = new CandidateVectorService(repository, embedding,
                new ArticleCacheMutationCoordinator(), command -> scheduled.incrementAndGet(),
                new com.example.newsagent.config.AppProperties());

        assertThat(service.cachedVectors(List.of(news))).isEmpty();
        assertThat(scheduled).hasValue(1);
        verifyNoInteractions(embedding);
        verify(repository, times(1)).findAllByUrlIn(List.of(news.url()));
    }

    @Test
    void warmUpDoesNotInsertArticleWhenNewsCacheIsNotCommittedYet() {
        ArticleCacheRepository repository = mock(ArticleCacheRepository.class);
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        NewsItemDto news = new NewsItemDto("并发候选", "摘要", "", "科技", "AI Agent",
                "https://example.test/not-committed", "测试", LocalDateTime.now(), "REMOTE_DESCRIPTION");
        when(repository.findByUrl(news.url())).thenReturn(Optional.empty());
        CandidateVectorService service = new CandidateVectorService(repository, embedding,
                new ArticleCacheMutationCoordinator(), Runnable::run, new com.example.newsagent.config.AppProperties());

        assertThat(service.vectorFor(news)).isEmpty();

        verifyNoInteractions(embedding);
        verify(repository, never()).save(any());
    }
}
