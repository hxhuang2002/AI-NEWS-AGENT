package com.example.newsagent.recommendation;

import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.service.NewsService;
import com.example.newsagent.service.RecommendationTraceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** `/news` 与首页共用的个性化 Feed 构建链；Feed Agent关闭或失败时完整保留该基线结果。 */
@Service
public class NewsFeedService {
    private static final Logger log = LoggerFactory.getLogger(NewsFeedService.class);

    private final CurrentNewsPoolService poolService;
    private final RecallContextFactory contextFactory;
    private final MultiChannelRecallService recallService;
    private final PreferenceFilter preferenceFilter;
    private final NewsFeedComposer composer;
    private final RecommendationExposureTracker exposureTracker;
    private final RecommendationTraceService traceService;
    private final NewsFeedAgentCoordinator feedAgentCoordinator;

    @Autowired
    public NewsFeedService(CurrentNewsPoolService poolService, RecallContextFactory contextFactory,
                           MultiChannelRecallService recallService, PreferenceFilter preferenceFilter,
                           NewsFeedComposer composer, RecommendationExposureTracker exposureTracker,
                           RecommendationTraceService traceService,
                           NewsFeedAgentCoordinator feedAgentCoordinator) {
        this.poolService = poolService;
        this.contextFactory = contextFactory;
        this.recallService = recallService;
        this.preferenceFilter = preferenceFilter;
        this.composer = composer;
        this.exposureTracker = exposureTracker;
        this.traceService = traceService;
        this.feedAgentCoordinator = feedAgentCoordinator;
    }

    public NewsFeedService(CurrentNewsPoolService poolService, RecallContextFactory contextFactory,
                           MultiChannelRecallService recallService, PreferenceFilter preferenceFilter,
                           NewsFeedComposer composer, RecommendationExposureTracker exposureTracker,
                           RecommendationTraceService traceService) {
        this(poolService, contextFactory, recallService, preferenceFilter, composer, exposureTracker,
                traceService, null);
    }

    public NewsFeedService(CurrentNewsPoolService poolService, RecallContextFactory contextFactory,
                           MultiChannelRecallService recallService, PreferenceFilter preferenceFilter,
                           NewsFeedComposer composer, RecommendationExposureTracker exposureTracker) {
        this(poolService, contextFactory, recallService, preferenceFilter, composer, exposureTracker,
                null, null);
    }

    public NewsFeedResult build(Long userId, String category, int batch, boolean refresh) {
        return build(userId, category, batch, refresh, RecallTrigger.PAGE_REFRESH);
    }

    public NewsFeedResult build(Long userId, String category, int batch, boolean refresh,
                                RecallTrigger trigger) {
        long started = System.nanoTime();
        String selected = NewsService.normalizeCategory(category);
        CurrentNewsPoolService.PoolLoadResult poolLoad = poolService.currentPoolResult(selected, batch, refresh);
        List<NewsItemDto> pool = poolLoad.items();
        RecallContext context = contextFactory.create(userId, selected, pool);
        long recallStarted = System.nanoTime();
        MultiRecallResult recall = recallService.recall(context, trigger, "");
        long recallLatency = (System.nanoTime() - recallStarted) / 1_000_000;

        List<NewsItemDto> natural = preferenceFilter.filterNews(context, pool);
        List<CandidateNews> personalized = recall.candidates();
        List<NewsItemDto> baselineItems = composer.compose(personalized, natural);
        Instant shownAt = Instant.now();
        Map<String, CandidateNews> personalizedByKey = personalized.stream().collect(Collectors.toMap(
                candidate -> candidateKey(candidate.news()), Function.identity(),
                (left, right) -> left));
        List<FeedItem> baselineMetadata = metadata(baselineItems, personalizedByKey, shownAt);
        List<NewsItemDto> items = baselineItems;
        FeedAgentDecision feedAgentDecision = FeedAgentDecision.disabled();
        if (feedAgentCoordinator != null) {
            NewsFeedAgentCoordinator.Result agentResult = feedAgentCoordinator.refine(userId, selected,
                    NewsService.normalizeBatch(batch), refresh, baselineItems, baselineMetadata, recall);
            items = agentResult.items();
            feedAgentDecision = agentResult.decision();
        }
        List<FeedItem> metadata = metadata(items, personalizedByKey, shownAt);
        exposureTracker.record(userId, selected, personalized, shownAt);
        long totalLatency = (System.nanoTime() - started) / 1_000_000;
        if (traceService != null) {
            traceService.recordPageSafely(userId, selected, recall, metadata, natural.size(), totalLatency);
        }
        log.info("FEED_BUILD category={} batch={} refresh={} poolCacheHit={} providerLatencyMs={} natural={} "
                        + "blocked={} recent={} semantic={} exploration={} hotFresh={} recallStatus={} "
                        + "personalized={} final={} feedAgentStatus={} recallLatencyMs={} totalLatencyMs={}",
                selected, NewsService.normalizeBatch(batch), refresh, poolLoad.cacheHit(),
                poolLoad.providerLatencyMs(), pool.size(), pool.size() - natural.size(),
                recall.channelCounts().getOrDefault(RecallSource.RECENT_INTEREST, 0),
                recall.channelCounts().getOrDefault(RecallSource.SEMANTIC, 0),
                recall.channelCounts().getOrDefault(RecallSource.EXPLORATION, 0),
                recall.channelCounts().getOrDefault(RecallSource.HOT_FRESH, 0),
                recall.status().wireValue(), personalized.size(), items.size(), feedAgentDecision.status(),
                recallLatency, totalLatency);
        return new NewsFeedResult(items, metadata, personalized, recall, natural.size(), totalLatency,
                feedAgentDecision);
    }

    private List<FeedItem> metadata(List<NewsItemDto> items, Map<String, CandidateNews> personalizedByKey,
                                    Instant shownAt) {
        return java.util.stream.IntStream.range(0, items.size()).mapToObj(index -> {
            NewsItemDto item = items.get(index);
            CandidateNews candidate = personalizedByKey.get(candidateKey(item));
            return new FeedItem(index + 1, candidate == null ? CandidateIds.from(item) : candidate.candidateId(),
                    item, candidate != null,
                    candidate == null ? java.util.Set.of() : candidate.recallSources(),
                    candidate == null ? java.util.Set.of() : candidate.matchedInterests(),
                    candidate == null ? 0.0 : candidate.finalScore(), shownAt);
        }).toList();
    }

    private String candidateKey(NewsItemDto item) {
        String key = CandidateMerger.normalizeUrl(item.url());
        return key.isBlank() ? CandidateMerger.normalizeTitle(item.title()) : key;
    }
}
