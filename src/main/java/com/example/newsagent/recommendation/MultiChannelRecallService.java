package com.example.newsagent.recommendation;

import com.example.newsagent.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.EnumMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class MultiChannelRecallService {
    private static final Logger log = LoggerFactory.getLogger(MultiChannelRecallService.class);

    private final RecallContextFactory contextFactory;
    private final CurrentNewsPoolService currentNewsPoolService;
    private final List<RecallChannel> channels;
    private final CandidateMerger merger;
    private final PreferenceFilter preferenceFilter;
    private final RecentlyReadFilter recentlyReadFilter;
    private final CandidateRanker ranker;
    private final DiversityReranker diversityReranker;
    private final Executor executor;
    private final AppProperties.Recall properties;

    public MultiChannelRecallService(RecallContextFactory contextFactory,
                                     CurrentNewsPoolService currentNewsPoolService,
                                     List<RecallChannel> channels,
                                     CandidateMerger merger, PreferenceFilter preferenceFilter,
                                     RecentlyReadFilter recentlyReadFilter, CandidateRanker ranker,
                                     DiversityReranker diversityReranker,
                                     @Qualifier("recallExecutor") Executor executor,
                                     AppProperties appProperties) {
        this.contextFactory = contextFactory;
        this.currentNewsPoolService = currentNewsPoolService;
        this.channels = List.copyOf(channels);
        this.merger = merger;
        this.preferenceFilter = preferenceFilter;
        this.recentlyReadFilter = recentlyReadFilter;
        this.ranker = ranker;
        this.diversityReranker = diversityReranker;
        this.executor = executor;
        this.properties = appProperties.getRecommendation().getRecall();
        log.info("MULTI_RECALL_CONFIG channelTimeoutMs={} overallTimeoutMs={} executorCoreSize={} "
                        + "executorMaxSize={} executorQueueCapacity={}",
                properties.getChannelTimeoutMillis(), properties.getOverallTimeoutMillis(),
                properties.getExecutorCoreSize(), properties.getExecutorMaxSize(),
                properties.getExecutorQueueCapacity());
    }

    public MultiRecallResult recall(Long userId) {
        return recall(userId, "全部", 1, false, RecallTrigger.AGENT_MANUAL, "");
    }

    /** Agent 与页面共用的核心入口；候选池和 RecallContext 在四路执行前只构建一次。 */
    public MultiRecallResult recall(Long userId, String category, int batch, boolean refresh) {
        return recall(userId, category, batch, refresh, RecallTrigger.PAGE_REFRESH, "");
    }

    public MultiRecallResult recall(Long userId, String category, int batch, boolean refresh,
                                    RecallTrigger trigger, String parentRunId) {
        long started = System.nanoTime();
        String traceId = UUID.randomUUID().toString();
        CurrentNewsPoolService.PoolLoadResult pool;
        try {
            pool = currentNewsPoolService.currentPoolResult(category, batch, refresh);
        } catch (RuntimeException failure) {
            return preparationFailure(started, RecallFailureStage.CURRENT_NEWS_POOL, failure,
                    traceId, trigger, parentRunId);
        }
        RecallContext context;
        try {
            context = contextFactory.create(userId, category, pool.items());
        } catch (RuntimeException failure) {
            return preparationFailure(started, RecallFailureStage.RECALL_CONTEXT, failure,
                    traceId, trigger, parentRunId);
        }
        log.info("MULTI_RECALL_START userId={} category={} poolSize={} poolCacheHit={} providerLatencyMs={} "
                        + "channelTimeoutMs={} overallTimeoutMs={}",
                userId, context.selectedCategory(), pool.items().size(), pool.cacheHit(),
                pool.providerLatencyMs(), properties.getChannelTimeoutMillis(),
                properties.getOverallTimeoutMillis());
        try {
            return recall(context, started, traceId, trigger, parentRunId);
        } catch (RuntimeException failure) {
            return preparationFailure(started, RecallFailureStage.CHANNEL_EXECUTION, failure,
                    traceId, trigger, parentRunId);
        }
    }

    /** 已持有页面候选池时使用，避免任何通道重复加载 CurrentNewsPool。 */
    public MultiRecallResult recall(RecallContext context) {
        return recall(context, RecallTrigger.PAGE_REFRESH, "");
    }

    public MultiRecallResult recall(RecallContext context, RecallTrigger trigger, String parentRunId) {
        return recall(context, System.nanoTime(), UUID.randomUUID().toString(), trigger, parentRunId);
    }

    private MultiRecallResult recall(RecallContext context, long overallStarted, String traceId,
                                     RecallTrigger trigger, String parentRunId) {
        if (!properties.isEnabled()) {
            return new MultiRecallResult(List.of(), Map.of(), interests(context), MultiRecallStatus.ERROR,
                    RecallFailureStage.CHANNEL_EXECUTION, "RECALL_DISABLED", "多路召回已禁用",
                    elapsedMillis(overallStarted), traceId, trigger, parentRunId,
                    baseTraceData(context, Map.of(), List.of(), 0, 0, 0));
        }

        long channelTimeoutMs = Math.max(100, properties.getChannelTimeoutMillis());
        long overallTimeoutMs = Math.max(200, properties.getOverallTimeoutMillis());
        Map<RecallSource, ChannelExecution> executions = new EnumMap<>(RecallSource.class);
        for (RecallChannel channel : channels) {
            executions.put(channel.source(), submit(channel, context, channelTimeoutMs));
        }

        boolean deadlineReached = false;
        try {
            CompletableFuture.allOf(executions.values().stream()
                            .map(ChannelExecution::future).toArray(CompletableFuture[]::new))
                    .get(overallTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            deadlineReached = true;
            log.warn("MULTI_RECALL_DEADLINE userId={} category={} overallTimeoutMs={} completed={}/{}",
                    context.userId(), context.selectedCategory(), overallTimeoutMs,
                    executions.values().stream().filter(execution -> execution.future().isDone()).count(),
                    executions.size());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            deadlineReached = true;
            log.warn("MULTI_RECALL_INTERRUPTED userId={} category={}",
                    context.userId(), context.selectedCategory(), interrupted);
        } catch (Exception unexpected) {
            log.error("MULTI_RECALL_WAIT_FAILED userId={} category={} reason={}",
                    context.userId(), context.selectedCategory(), safeMessage(unexpected), unexpected);
        }

        Map<RecallSource, ChannelResult> channelResults = new EnumMap<>(RecallSource.class);
        for (Map.Entry<RecallSource, ChannelExecution> entry : executions.entrySet()) {
            RecallSource source = entry.getKey();
            ChannelExecution execution = entry.getValue();
            ChannelResult result;
            if (execution.future().isDone()) {
                try {
                    result = execution.future().join();
                } catch (CompletionException failure) {
                    result = ChannelResult.failed(source, elapsedMillis(execution.submittedNanos()), failure);
                }
            } else {
                result = ChannelResult.timeout(source, elapsedMillis(execution.submittedNanos()),
                        "超过整体召回截止时间 " + overallTimeoutMs + "ms");
                execution.future().cancel(true);
            }
            channelResults.put(source, result);
            logChannel(execution, result, deadlineReached);
        }

        List<CandidateNews> recalled = channelResults.values().stream()
                .flatMap(result -> result.candidates().stream()).toList();
        List<CandidateNews> merged = merger.merge(recalled);
        List<CandidateNews> categoryAllowed = merged.stream()
                .filter(candidate -> context.matchesSelectedCategory(candidate.news())).toList();
        List<CandidateNews> allowed = preferenceFilter.filter(context, categoryAllowed);
        int blockedCount = categoryAllowed.size() - allowed.size();
        List<CandidateNews> unread = recentlyReadFilter.filter(context, allowed);
        int readFilteredCount = allowed.size() - unread.size();
        List<CandidateNews> ranked = ranker.rank(context, unread);
        List<CandidateNews> finalCandidates = diversityReranker.rerank(context, ranked);

        Map<RecallSource, ChannelTraceInput> channelInputs = channelTraceInputs(context, channelResults);
        RecallTraceData traceData = buildTraceData(context, channelInputs, merged, categoryAllowed,
                allowed, unread, ranked, finalCandidates, blockedCount, readFilteredCount);

        MultiRecallStatus status = status(channelResults, finalCandidates);
        String failureType = "";
        String failureMessage = "";
        RecallFailureStage failureStage = RecallFailureStage.NONE;
        if (status == MultiRecallStatus.ERROR) {
            failureStage = RecallFailureStage.CHANNEL_EXECUTION;
            long failedCount = channelResults.values().stream()
                    .filter(result -> !result.executionSucceeded()).count();
            failureType = failedCount == channelResults.size()
                    ? "ALL_CHANNELS_FAILED" : "CHANNEL_FAILURE_WITHOUT_CANDIDATE";
            failureMessage = channelFailureSummary(channelResults);
        }
        long totalLatencyMs = elapsedMillis(overallStarted);
        log.info("MULTI_RECALL_END userId={} category={} status={} channelCounts={} merged={} "
                        + "categoryAllowed={} blocked={} recentReadFiltered={} final={} failedChannels={} "
                        + "deadlineReached={} totalLatencyMs={}",
                context.userId(), context.selectedCategory(), status.wireValue(), counts(channelResults),
                merged.size(), categoryAllowed.size(), blockedCount, readFilteredCount, finalCandidates.size(),
                channelResults.entrySet().stream().filter(item -> !item.getValue().executionSucceeded())
                        .map(item -> item.getKey().name()).toList(),
                deadlineReached, totalLatencyMs);
        if (!channelFailureSummary(channelResults).isBlank()) {
            log.warn("MULTI_RECALL_FAILURES {}", channelFailureSummary(channelResults));
        }
        return new MultiRecallResult(finalCandidates, channelResults, interests(context), status,
                failureStage, failureType, failureMessage, totalLatencyMs,
                traceId, trigger, parentRunId, traceData);
    }

    private ChannelExecution submit(RecallChannel channel, RecallContext context, long channelTimeoutMs) {
        long submittedNanos = System.nanoTime();
        long submittedEpochMs = System.currentTimeMillis();
        AtomicLong actualStartEpochMs = new AtomicLong(0);
        try {
            CompletableFuture<ChannelResult> future = CompletableFuture.supplyAsync(() -> {
                actualStartEpochMs.compareAndSet(0, System.currentTimeMillis());
                try {
                    return ChannelResult.completed(channel.source(), channel.recall(context),
                            elapsedMillis(submittedNanos));
                } catch (Throwable failure) {
                    return ChannelResult.failed(channel.source(), elapsedMillis(submittedNanos), failure);
                }
            }, executor).completeOnTimeout(
                    ChannelResult.timeout(channel.source(), channelTimeoutMs,
                            "超过单通道时限 " + channelTimeoutMs + "ms"),
                    channelTimeoutMs, TimeUnit.MILLISECONDS);
            return new ChannelExecution(future, submittedNanos, submittedEpochMs, actualStartEpochMs);
        } catch (RuntimeException submissionFailure) {
            ChannelResult failed = ChannelResult.failed(channel.source(), elapsedMillis(submittedNanos),
                    submissionFailure);
            return new ChannelExecution(CompletableFuture.completedFuture(failed), submittedNanos,
                    submittedEpochMs, actualStartEpochMs);
        }
    }

    private void logChannel(ChannelExecution execution, ChannelResult result, boolean deadlineReached) {
        long actualStart = execution.actualStartEpochMs().get();
        long endEpochMs = Math.max(execution.submittedEpochMs() + result.latencyMs(), actualStart);
        long queueWaitMs = actualStart == 0 ? result.latencyMs()
                : Math.max(0, actualStart - execution.submittedEpochMs());
        String startTime = actualStart == 0 ? "NOT_STARTED" : Instant.ofEpochMilli(actualStart).toString();
        log.info("MULTI_RECALL_CHANNEL source={} submittedAt={} startTime={} endTime={} queueWaitMs={} "
                        + "latencyMs={} status={} candidateCount={} failureClass={} failureMessage={} "
                        + "overallDeadlineReached={}",
                result.source(), Instant.ofEpochMilli(execution.submittedEpochMs()), startTime,
                Instant.ofEpochMilli(endEpochMs), queueWaitMs, result.latencyMs(), result.status(),
                result.candidates().size(), blankAsNone(result.failureType()),
                blankAsNone(result.failureMessage()), deadlineReached);
    }

    private MultiRecallResult preparationFailure(long started, RecallFailureStage stage, Throwable failure,
                                                 String traceId, RecallTrigger trigger, String parentRunId) {
        Throwable root = rootCause(failure);
        long totalLatencyMs = elapsedMillis(started);
        log.error("MULTI_RECALL_PREPARATION_FAILED stage={} failureClass={} failureMessage={} totalLatencyMs={}",
                stage, root.getClass().getSimpleName(), safeMessage(root), totalLatencyMs, root);
        return new MultiRecallResult(List.of(), Map.of(), List.of(), MultiRecallStatus.ERROR, stage,
                root.getClass().getSimpleName(), safeMessage(root), totalLatencyMs,
                traceId, trigger, parentRunId, RecallTraceData.empty());
    }

    private Map<RecallSource, ChannelTraceInput> channelTraceInputs(
            RecallContext context, Map<RecallSource, ChannelResult> results) {
        Map<RecallSource, ChannelTraceInput> inputs = new EnumMap<>(RecallSource.class);
        Map<RecallSource, RecallChannel> bySource = new EnumMap<>(RecallSource.class);
        channels.forEach(channel -> bySource.put(channel.source(), channel));
        for (RecallSource source : RecallSource.values()) {
            ChannelResult result = results.get(source);
            RecallChannel channel = bySource.get(source);
            try {
                ChannelTraceInput input = channel == null ? null
                        : channel.traceInput(context, result == null ? List.of() : result.candidates());
                inputs.put(source, input == null ? new ChannelTraceInput("NONE", List.of(), 0,
                        context.currentNewsPool().size(), "NONE", "通道输入不可用") : input);
            } catch (RuntimeException traceFailure) {
                log.warn("RECALL_TRACE_INPUT_FAILED source={} reason={}", source, safeMessage(traceFailure));
                inputs.put(source, new ChannelTraceInput("TRACE_UNAVAILABLE", List.of(), 0,
                        context.currentNewsPool().size(), "NONE", "输入诊断生成失败"));
            }
        }
        return Map.copyOf(inputs);
    }

    private RecallTraceData buildTraceData(RecallContext context,
                                           Map<RecallSource, ChannelTraceInput> channelInputs,
                                           List<CandidateNews> merged,
                                           List<CandidateNews> categoryAllowed,
                                           List<CandidateNews> allowed,
                                           List<CandidateNews> unread,
                                           List<CandidateNews> ranked,
                                           List<CandidateNews> selected,
                                           int blockedCount, int readFilteredCount) {
        Set<String> categoryKeys = keys(categoryAllowed);
        Set<String> allowedKeys = keys(allowed);
        Set<String> unreadKeys = keys(unread);
        Set<String> rankedKeys = keys(ranked);
        Set<String> selectedKeys = keys(selected);
        Set<String> actualInterests = new HashSet<>(context.recentInterestScores().keySet());
        List<CandidateTraceSnapshot> snapshots = new ArrayList<>();
        for (CandidateNews candidate : merged) {
            String key = key(candidate);
            String filterReason = "";
            if (!categoryKeys.contains(key)) filterReason = "CATEGORY_MISMATCH";
            else if (!allowedKeys.contains(key)) filterReason = "BLOCKED_PREFERENCE";
            else if (!unreadKeys.contains(key)) filterReason = "RECENTLY_READ";
            else if (!rankedKeys.contains(key)) filterReason = "BELOW_SCORE";
            else if (!selectedKeys.contains(key)) filterReason = "DIVERSITY_LIMIT";
            List<String> matchedTags = candidate.matchedInterests().stream()
                    .filter(actualInterests::contains).toList();
            List<String> signals = new ArrayList<>();
            if (candidate.recallSources().contains(RecallSource.SEMANTIC)) signals.add("长期语义相似");
            if (candidate.recallSources().contains(RecallSource.HOT_FRESH)) signals.add("热点时效");
            if (candidate.recallSources().contains(RecallSource.EXPLORATION)) {
                candidate.matchedInterests().stream().filter(value -> !actualInterests.contains(value))
                        .forEach(value -> signals.add("探索主题：" + value));
            }
            if (candidate.recallSources().size() > 1) signals.add("多路命中");
            snapshots.add(new CandidateTraceSnapshot(candidate.candidateId(), candidate.news().title(),
                    candidate.news().url(), candidate.news().broadCategory(), candidate.news().semanticTag(),
                    candidate.news().publishTime(), providerRank(context, candidate), candidate.recallSources(),
                    score(candidate, RecallSource.RECENT_INTEREST),
                    score(candidate, RecallSource.SEMANTIC), score(candidate, RecallSource.EXPLORATION),
                    score(candidate, RecallSource.HOT_FRESH), candidate.freshnessScore(),
                    Math.max(0, candidate.recallSources().size() - 1) * properties.getMultiHitBonus(),
                    candidate.exposurePenalty(), candidate.finalScore(), matchedTags, signals,
                    !filterReason.isBlank(), filterReason));
        }
        int vectorCount = (int) context.recentMemories().stream()
                .filter(memory -> memory.getVector() != null && !memory.getVector().isEmpty()).count();
        return new RecallTraceData(context.currentNewsPool().size(), merged.size(), blockedCount,
                readFilteredCount, context.recentlySeenUrls().size(), vectorCount,
                context.interestProfiles(), context.blockedPreferences().stream()
                .map(preference -> preference.getKeyword()).filter(value -> value != null && !value.isBlank()).toList(),
                channelInputs, snapshots);
    }

    private RecallTraceData baseTraceData(RecallContext context,
                                          Map<RecallSource, ChannelTraceInput> channelInputs,
                                          List<CandidateTraceSnapshot> candidates,
                                          int merged, int blocked, int readFiltered) {
        if (context == null) return RecallTraceData.empty();
        int vectorCount = (int) context.recentMemories().stream()
                .filter(memory -> memory.getVector() != null && !memory.getVector().isEmpty()).count();
        return new RecallTraceData(context.currentNewsPool().size(), merged, blocked, readFiltered,
                context.recentlySeenUrls().size(), vectorCount, context.interestProfiles(),
                context.blockedPreferences().stream().map(preference -> preference.getKeyword()).toList(),
                channelInputs, candidates);
    }

    private Set<String> keys(List<CandidateNews> candidates) {
        Set<String> result = new HashSet<>();
        candidates.forEach(candidate -> result.add(key(candidate)));
        return result;
    }

    private String key(CandidateNews candidate) {
        String url = CandidateMerger.normalizeUrl(candidate.news().url());
        return url.isBlank() ? CandidateMerger.normalizeTitle(candidate.news().title()) : url;
    }

    private double score(CandidateNews candidate, RecallSource source) {
        return candidate.sourceScores().getOrDefault(source, 0.0);
    }

    private double providerRank(RecallContext context, CandidateNews candidate) {
        double rank = candidate.providerRankScore();
        String candidateKey = key(candidate);
        for (int i = 0; i < context.currentNewsPool().size(); i++) {
            var news = context.currentNewsPool().get(i);
            String url = CandidateMerger.normalizeUrl(news.url());
            String poolKey = url.isBlank() ? CandidateMerger.normalizeTitle(news.title()) : url;
            if (candidateKey.equals(poolKey)) {
                rank = Math.max(rank, 1.0 - i / (double) Math.max(1, context.currentNewsPool().size()));
                break;
            }
        }
        return rank;
    }

    private MultiRecallStatus status(Map<RecallSource, ChannelResult> channelResults,
                                     List<CandidateNews> finalCandidates) {
        boolean failed = channelResults.values().stream().anyMatch(result -> !result.executionSucceeded());
        if (!finalCandidates.isEmpty()) return failed ? MultiRecallStatus.PARTIAL_SUCCESS : MultiRecallStatus.SUCCESS;
        return failed ? MultiRecallStatus.ERROR : MultiRecallStatus.NO_MATCH;
    }

    private Map<RecallSource, Integer> counts(Map<RecallSource, ChannelResult> channelResults) {
        Map<RecallSource, Integer> counts = new EnumMap<>(RecallSource.class);
        channelResults.forEach((source, result) -> counts.put(source, result.candidates().size()));
        return Map.copyOf(counts);
    }

    private List<String> interests(RecallContext context) {
        return context == null ? List.of() : List.copyOf(context.recentInterestScores().keySet());
    }

    private String channelFailureSummary(Map<RecallSource, ChannelResult> channelResults) {
        return channelResults.values().stream().filter(result -> !result.executionSucceeded())
                .map(result -> result.source() + "[" + result.status() + "," + result.failureType()
                        + "]: " + result.failureMessage())
                .reduce((left, right) -> left + "; " + right).orElse("");
    }

    private long elapsedMillis(long startedNanos) {
        return Math.max(0, (System.nanoTime() - startedNanos) / 1_000_000);
    }

    private Throwable rootCause(Throwable failure) {
        Throwable current = failure == null ? new IllegalStateException("未知召回异常") : failure;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current;
    }

    private String safeMessage(Throwable failure) {
        Throwable root = rootCause(failure);
        String message = root.getMessage();
        return message == null || message.isBlank() ? root.getClass().getName() : message;
    }

    private String blankAsNone(String value) {
        return value == null || value.isBlank() ? "NONE" : value.replaceAll("[\\r\\n]+", " ");
    }

    private record ChannelExecution(CompletableFuture<ChannelResult> future,
                                    long submittedNanos, long submittedEpochMs,
                                    AtomicLong actualStartEpochMs) { }
}
