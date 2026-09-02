package com.example.newsagent.recommendation;

import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 在当前分类候选池内按真实阅读形成的近期细粒度兴趣召回新闻。 */
@Component
public class RecentInterestRecallChannel implements RecallChannel {
    private final CandidateMerger merger;
    private final AppProperties.Recall properties;
    private final TopicNewsRecallService topicNewsRecallService;

    @Autowired
    public RecentInterestRecallChannel(CandidateMerger merger, AppProperties appProperties,
                                       TopicNewsRecallService topicNewsRecallService) {
        this.merger = merger;
        this.properties = appProperties.getRecommendation().getRecall();
        this.topicNewsRecallService = topicNewsRecallService;
    }

    /** 保留轻量单元测试构造方式；Spring 运行时使用带 TopicNewsRecallService 的构造器。 */
    public RecentInterestRecallChannel(CandidateMerger merger, AppProperties appProperties) {
        this(merger, appProperties, null);
    }

    @Override public RecallSource source() { return RecallSource.RECENT_INTEREST; }

    @Override
    public List<CandidateNews> recall(RecallContext context) {
        if (context.recentInterestScores().isEmpty()) return List.of();
        List<CandidateNews> candidates = new ArrayList<>();
        // 当前池匹配是快速兜底；即使新闻 API 暂时不可用，也保留上一版行为。
        for (NewsItemDto news : context.currentNewsPool()) {
            if (!context.matchesSelectedCategory(news)) continue;
            for (Map.Entry<String, Double> interest : context.recentInterestScores().entrySet()) {
                double contentMatch = match(news, interest.getKey());
                if (contentMatch <= 0.0) continue;
                double score = 0.78 * clamp(interest.getValue()) + 0.22 * contentMatch;
                candidates.add(CandidateNews.recalled(news, source(), score, interest.getKey()));
            }
        }

        // 近期兴趣的前几个标签分别检索新闻 API，不再受当前 20 条候选池限制。
        if (topicNewsRecallService != null) {
            List<TopicNewsRecallService.TopicQuery> topics = context.recentInterestScores().entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                    .map(entry -> new TopicNewsRecallService.TopicQuery(entry.getKey(), entry.getValue()))
                    .toList();
            for (TopicNewsRecallService.TopicHit hit : topicNewsRecallService.search(source(), topics)) {
                if (!context.matchesSelectedCategory(hit.news())) continue;
                double lexicalEvidence = Math.max(0.55, match(hit.news(), hit.topic()));
                double score = 0.62 * clamp(hit.topicWeight())
                        + 0.23 * lexicalEvidence + 0.15 * clamp(hit.providerRank());
                CandidateNews candidate = CandidateNews.recalled(hit.news(), source(), score, hit.topic());
                candidate.providerRankScore(hit.providerRank());
                candidates.add(candidate);
            }
        }
        return merger.merge(candidates).stream()
                .sorted((left, right) -> Double.compare(
                        right.sourceScores().getOrDefault(source(), 0.0),
                        left.sourceScores().getOrDefault(source(), 0.0)))
                .limit(Math.max(1, properties.getRecentRecallLimit())).toList();
    }

    @Override
    public ChannelTraceInput traceInput(RecallContext context, List<CandidateNews> candidates) {
        List<ChannelTraceInput.TraceSignal> signals = context.interestProfiles().stream()
                .map(item -> new ChannelTraceInput.TraceSignal(
                        item.tag(), item.broadCategory(), item.finalWeight())).toList();
        if (signals.isEmpty()) {
            signals = context.recentInterestScores().entrySet().stream()
                    .map(item -> new ChannelTraceInput.TraceSignal(
                            item.getKey(), context.selectedCategory(), item.getValue())).toList();
        }
        String reason = "";
        if (signals.isEmpty()) reason = "当前分类没有真实阅读形成的近期兴趣";
        else if (candidates == null || candidates.isEmpty()) reason = "新闻 API 与当前候选池均未召回近期兴趣新闻";
        return new ChannelTraceInput("RECENT_INTEREST_TAGS", signals, 0,
                context.currentNewsPool().size() + (candidates == null ? 0 : candidates.size()),
                properties.isTopicApiEnabled() ? "NEWS_API+CURRENT_POOL" : "CURRENT_POOL", reason);
    }

    private double match(NewsItemDto news, String interest) {
        String needle = normalized(interest);
        if (needle.isBlank()) return 0.0;
        String tag = normalized(news.semanticTag());
        if (tag.equals(needle)) return 1.0;
        if (!tag.isBlank() && (tag.contains(needle) || needle.contains(tag))) {
            return 0.92;
        }
        if (normalized(news.title()).contains(needle)) return 0.84;
        if (normalized(news.description()).contains(needle)) return 0.68;
        return 0.0;
    }

    private String normalized(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{P}]+", "");
    }

    private double clamp(double value) { return Math.max(0.0, Math.min(1.0, value)); }
}
