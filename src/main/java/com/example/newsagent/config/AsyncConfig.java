package com.example.newsagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class AsyncConfig {

    @Bean(name = "agentExecutor")
    public Executor agentExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("news-agent-");
        executor.initialize();
        return executor;
    }

    @Bean(name = "recallExecutor")
    public Executor recallExecutor(AppProperties appProperties) {
        AppProperties.Recall properties = appProperties.getRecommendation().getRecall();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, properties.getExecutorCoreSize()));
        executor.setMaxPoolSize(Math.max(properties.getExecutorCoreSize(), properties.getExecutorMaxSize()));
        executor.setQueueCapacity(Math.max(1, properties.getExecutorQueueCapacity()));
        executor.setThreadNamePrefix("news-recall-");
        executor.initialize();
        return executor;
    }

    /** 远程向量预热和探索主题生成不得占用四路召回执行器。 */
    @Bean(name = "recommendationBackgroundExecutor")
    public Executor recommendationBackgroundExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("news-recall-background-");
        executor.initialize();
        return executor;
    }

    /** Recent/Explore 的多主题新闻 API 检索使用独立线程池，避免阻塞四路召回调度线程。 */
    @Bean(name = "topicNewsRecallExecutor")
    public Executor topicNewsRecallExecutor(AppProperties appProperties) {
        AppProperties.Recall properties = appProperties.getRecommendation().getRecall();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        int size = Math.max(1, properties.getTopicApiExecutorSize());
        executor.setCorePoolSize(size);
        executor.setMaxPoolSize(size);
        executor.setQueueCapacity(Math.max(1, properties.getTopicApiQueueCapacity()));
        executor.setThreadNamePrefix("topic-news-recall-");
        executor.initialize();
        return executor;
    }

    /** 新闻列表先走本地标签快速路径，远程 LLM 标签补全使用独立线程池。 */
    @Bean(name = "newsPreparationExecutor")
    public Executor newsPreparationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("news-tag-background-");
        executor.initialize();
        return executor;
    }

    /** 正文切片与远程 Embedding 独立执行，避免阻塞详情页和推荐召回。 */
    @Bean(name = "articleIndexExecutor")
    public Executor articleIndexExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("article-index-");
        executor.initialize();
        return executor;
    }

    /** 用户主动跨文章检索时，并行执行历史记忆召回与实时新闻搜索。 */
    @Bean(name = "agentSearchExecutor")
    public Executor agentSearchExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("agent-search-");
        executor.initialize();
        return executor;
    }

    /** 资讯页 Agent 与主动通知 Agent 隔离，避免刷新请求占用通知编排线程。 */
    @Bean(name = "feedAgentExecutor")
    public Executor feedAgentExecutor(AppProperties appProperties) {
        AppProperties.FeedAgent properties = appProperties.getRecommendation().getFeedAgent();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, properties.getExecutorCoreSize()));
        executor.setMaxPoolSize(Math.max(properties.getExecutorCoreSize(), properties.getExecutorMaxSize()));
        executor.setQueueCapacity(Math.max(1, properties.getExecutorQueueCapacity()));
        executor.setThreadNamePrefix("feed-agent-");
        executor.initialize();
        return executor;
    }
}
