package com.example.newsagent.recommendation;

import com.example.newsagent.client.LlmClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/** 当前分类内的探索召回。LLM 只在后台更新主题缓存，页面请求永不等待它。 */
@Component
public class ExplorationRecallChannel implements RecallChannel {
    private static final Logger log = LoggerFactory.getLogger(ExplorationRecallChannel.class);
    private static final Set<String> GENERAL_TOPICS = Set.of(
            "科技", "健康", "财经", "教育", "环保", "新闻", "热点", "资讯", "社会", "全部");
    private static final Map<String, List<String>> LOCAL_TOPICS = Map.of(
            "科技", List.of("机器人", "边缘AI", "网络安全", "云计算", "智能汽车", "芯片"),
            "健康", List.of("运动健康", "营养健康", "心理健康", "心血管", "睡眠健康", "医疗科技"),
            "财经", List.of("黄金", "利率", "消费", "新能源产业", "公司治理", "资本市场"),
            "教育", List.of("职业教育", "教育科技", "科学教育", "校园安全", "终身学习", "AI教育"),
            "环保", List.of("储能", "循环经济", "绿色建筑", "生态保护", "碳中和", "清洁能源"));
    private static final String PROMPT = """
            NEWS_EXPLORATION_TOPICS_V2
            你是个性化新闻推荐的探索主题生成器。根据用户在指定一级新闻分类内的近期兴趣，
            生成 3 到 5 个相邻但不重复的稳定新闻主题。主题必须仍属于 selectedCategory，
            必须具体、可搜索，不得输出一级分类、泛化词、已有兴趣或已屏蔽主题。
            只输出严格 JSON：{"topics":["主题1","主题2"]}，不得输出解释或 Markdown。
            """;

    private final LlmClient llmClient;
    private final ObjectMapper mapper;
    private final CandidateMerger merger;
    private final AppProperties.Recall properties;
    private final Executor executor;
    private final TopicNewsRecallService topicNewsRecallService;
    private final ConcurrentHashMap<TopicKey, TopicSnapshot> topicCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TopicKey, Boolean> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public ExplorationRecallChannel(LlmClient llmClient, ObjectMapper mapper, CandidateMerger merger,
                                    AppProperties appProperties,
                                    @Qualifier("recommendationBackgroundExecutor") Executor executor,
                                    TopicNewsRecallService topicNewsRecallService) {
        this.llmClient = llmClient;
        this.mapper = mapper;
        this.merger = merger;
        this.properties = appProperties.getRecommendation().getRecall();
        this.executor = executor;
        this.topicNewsRecallService = topicNewsRecallService;
    }

    /** 保留轻量单元测试构造方式；Spring 运行时使用带 TopicNewsRecallService 的构造器。 */
    public ExplorationRecallChannel(LlmClient llmClient, ObjectMapper mapper, CandidateMerger merger,
                                    AppProperties appProperties,
                                    @Qualifier("recommendationBackgroundExecutor") Executor executor) {
        this(llmClient, mapper, merger, appProperties, executor, null);
    }

    @Override public RecallSource source() { return RecallSource.EXPLORATION; }

    @Override
    public List<CandidateNews> recall(RecallContext context) {
        TopicResolution resolution = cachedOrFallbackTopics(context);
        List<String> topics = resolution.topics();
        boolean refreshScheduled = scheduleTopicRefresh(context);
        log.info("EXPLORATION_TOPIC_CACHE userId={} category={} cacheHit={} topicCount={} "
                        + "backgroundRefreshScheduled={}",
                context.userId(), context.selectedCategory(), resolution.cacheHit(), topics.size(),
                refreshScheduled);
        if (topics.isEmpty()) return List.of();
        List<CandidateNews> candidates = new ArrayList<>();
        int poolTopicMatched = 0;
        int apiRawHits = 0;
        int apiAccepted = 0;
        int categoryRejected = 0;
        int existingTopicRejected = 0;
        // 当前池匹配保留为低延迟兜底。
        for (NewsItemDto news : context.currentNewsPool()) {
            if (!context.matchesSelectedCategory(news)) continue;
            for (int topicIndex = 0; topicIndex < topics.size(); topicIndex++) {
                String topic = topics.get(topicIndex);
                double match = match(news, topic);
                if (match <= 0.0 || isExistingInterest(news, context)) continue;
                double score = Math.max(0.0, 0.78 * match + 0.22 * (1.0 - topicIndex /
                        (double) Math.max(1, topics.size())));
                candidates.add(CandidateNews.recalled(news, source(), score, topic));
                poolTopicMatched++;
            }
        }

        // LLM（或本地兜底）生成的探索主题分别检索新闻 API，形成真正独立的探索候选池。
        if (topicNewsRecallService != null) {
            List<TopicNewsRecallService.TopicQuery> queries = new ArrayList<>();
            for (int index = 0; index < topics.size(); index++) {
                double topicWeight = 1.0 - 0.20 * index / (double) Math.max(1, topics.size());
                queries.add(new TopicNewsRecallService.TopicQuery(topics.get(index), topicWeight));
            }
            List<TopicNewsRecallService.TopicHit> hits = topicNewsRecallService.search(source(), queries);
            apiRawHits = hits.size();
            for (TopicNewsRecallService.TopicHit hit : hits) {
                if (!context.matchesSelectedCategory(hit.news())) {
                    categoryRejected++;
                    continue;
                }
                // 探索主题在生成与校验阶段已经排除了已有兴趣。这里不能再根据新闻的宽泛
                // semanticTag 排除，否则“半导体设备”返回“芯片”新闻时会被错误清空。
                if (isExistingTopic(hit.topic(), context)) {
                    existingTopicRejected++;
                    continue;
                }
                double lexicalEvidence = Math.max(0.55, match(hit.news(), hit.topic()));
                double score = 0.65 * lexicalEvidence + 0.20 * clamp(hit.providerRank())
                        + 0.15 * clamp(hit.topicWeight());
                CandidateNews candidate = CandidateNews.recalled(hit.news(), source(), score, hit.topic());
                candidate.providerRankScore(hit.providerRank());
                candidates.add(candidate);
                apiAccepted++;
            }
        }

        int noveltyFallback = 0;
        if (candidates.isEmpty()) {
            List<CandidateNews> fallback = novelCurrentPoolCandidates(context);
            candidates.addAll(fallback);
            noveltyFallback = fallback.size();
        }
        List<CandidateNews> result = merger.merge(candidates).stream()
                .sorted((left, right) -> Double.compare(
                        right.sourceScores().getOrDefault(source(), 0.0),
                        left.sourceScores().getOrDefault(source(), 0.0)))
                .limit(Math.max(1, properties.getExplorationRecallLimit())).toList();
        log.info("EXPLORATION_RECALL userId={} category={} topics={} poolTopicMatched={} apiRawHits={} "
                        + "apiAccepted={} categoryRejected={} existingTopicRejected={} noveltyFallback={} final={}",
                context.userId(), context.selectedCategory(), topics, poolTopicMatched, apiRawHits, apiAccepted,
                categoryRejected, existingTopicRejected, noveltyFallback, result.size());
        return result;
    }

    @Override
    public ChannelTraceInput traceInput(RecallContext context, List<CandidateNews> candidates) {
        TopicResolution resolution = cachedOrFallbackTopics(context);
        List<ChannelTraceInput.TraceSignal> topics = resolution.topics().stream()
                .map(topic -> new ChannelTraceInput.TraceSignal(topic, context.selectedCategory(), 1.0)).toList();
        String reason = "";
        if (topics.isEmpty()) reason = "没有有效探索主题（缓存未就绪且本地主题不可用）";
        else if (candidates == null || candidates.isEmpty()) reason = "探索主题存在，但新闻 API 与当前候选池均未召回匹配新闻";
        return new ChannelTraceInput("EXPLORATION_TOPICS", topics, 0,
                context.currentNewsPool().size() + (candidates == null ? 0 : candidates.size()),
                resolution.source() + (properties.isTopicApiEnabled() ? "+NEWS_API+CURRENT_POOL" : "+CURRENT_POOL"),
                reason);
    }

    private TopicResolution cachedOrFallbackTopics(RecallContext context) {
        TopicSnapshot cached = topicCache.get(new TopicKey(context.userId(), context.selectedCategory()));
        if (cached != null && !expired(cached)) return new TopicResolution(cached.topics(), true, cached.source());
        List<String> categoryTopics = "全部".equals(context.selectedCategory())
                ? LOCAL_TOPICS.values().stream().flatMap(List::stream).toList()
                : LOCAL_TOPICS.getOrDefault(context.selectedCategory(), List.of());
        Set<String> existing = normalizedSet(context.recentInterestScores().keySet());
        List<String> fallback = categoryTopics.stream().filter(topic -> !existing.contains(normalized(topic)))
                .limit(Math.max(1, properties.getExplorationTopicCount())).toList();
        return new TopicResolution(fallback, false, fallback.isEmpty() ? "NONE" : "LOCAL_FALLBACK");
    }

    private boolean scheduleTopicRefresh(RecallContext context) {
        TopicKey key = new TopicKey(context.userId(), context.selectedCategory());
        TopicSnapshot cached = topicCache.get(key);
        if (cached != null && !expired(cached)) return false;
        if (inFlight.putIfAbsent(key, Boolean.TRUE) != null) return false;
        try {
            executor.execute(() -> {
                try {
                    ObjectNode input = mapper.createObjectNode();
                    input.put("selectedCategory", context.selectedCategory());
                    input.putPOJO("recentInterests", context.recentInterestScores().keySet());
                    input.putPOJO("blocked", context.blockedPreferences().stream()
                            .map(preference -> preference.getKeyword()).toList());
                    input.put("maxTopics", Math.max(3, properties.getExplorationTopicCount()));
                    JsonNode root = mapper.readTree(llmClient.complete(PROMPT, input.toString()));
                    List<String> validated = validate(root.path("topics"), context);
                    if (!validated.isEmpty()) topicCache.put(key, new TopicSnapshot(validated, Instant.now(), "LLM"));
                } catch (Exception error) {
                    log.debug("Exploration topic refresh skipped userId={} category={} reason={}",
                            context.userId(), context.selectedCategory(), error.getMessage());
                } finally {
                    inFlight.remove(key);
                }
            });
            return true;
        } catch (RuntimeException rejected) {
            inFlight.remove(key);
            log.debug("Exploration topic refresh queue rejected: {}", rejected.getMessage());
            return false;
        }
    }

    private List<String> validate(JsonNode topics, RecallContext context) {
        if (!topics.isArray()) return List.of();
        Set<String> existing = normalizedSet(context.recentInterestScores().keySet());
        Set<String> blocked = new HashSet<>();
        context.blockedPreferences().forEach(preference -> blocked.add(normalized(preference.getKeyword())));
        List<String> result = new ArrayList<>();
        for (JsonNode node : topics) {
            String topic = node.asText("").replaceAll("[\\r\\n\"'`]+", "").trim();
            String normalized = normalized(topic);
            if (topic.length() < 2 || topic.length() > 20 || GENERAL_TOPICS.contains(topic)
                    || existing.contains(normalized)
                    || blocked.stream().anyMatch(value -> !value.isBlank() && normalized.contains(value))
                    || result.stream().anyMatch(value -> value.equalsIgnoreCase(topic))) continue;
            result.add(topic);
            if (result.size() >= Math.max(3, properties.getExplorationTopicCount())) break;
        }
        return List.copyOf(result);
    }

    private boolean isExistingInterest(NewsItemDto news, RecallContext context) {
        String tag = normalized(news.semanticTag());
        if (tag.isBlank()) return false;
        return context.recentInterestScores().keySet().stream()
                .map(this::normalized).anyMatch(interest -> !interest.isBlank()
                        && (tag.equals(interest) || tag.contains(interest) || interest.contains(tag)));
    }

    private boolean isExistingTopic(String topic, RecallContext context) {
        String value = normalized(topic);
        if (value.isBlank()) return true;
        return context.recentInterestScores().keySet().stream().map(this::normalized)
                .anyMatch(interest -> !interest.isBlank()
                        && (value.equals(interest) || value.contains(interest) || interest.contains(value)));
    }

    /**
     * 主题接口暂时无结果时，从当前分类池选择用户尚未覆盖的具体主题。
     * 这是 Explore 的可解释降级路径，不依赖随机新闻，也不会重复已有兴趣标签。
     */
    private List<CandidateNews> novelCurrentPoolCandidates(RecallContext context) {
        int limit = Math.min(3, Math.max(1, properties.getExplorationRecallLimit()));
        List<CandidateNews> result = new ArrayList<>();
        for (int index = 0; index < context.currentNewsPool().size(); index++) {
            NewsItemDto news = context.currentNewsPool().get(index);
            if (!context.matchesSelectedCategory(news) || isExistingInterest(news, context)) continue;
            String topic = news.semanticTag() == null ? "" : news.semanticTag().trim();
            if (topic.isBlank() || GENERAL_TOPICS.contains(topic)) continue;
            double providerRank = 1.0 - index / (double) Math.max(1, context.currentNewsPool().size());
            double score = Math.max(0.62, 0.84 - index * 0.025);
            CandidateNews candidate = CandidateNews.recalled(news, source(), score, topic);
            candidate.providerRankScore(providerRank);
            result.add(candidate);
            if (result.size() >= limit) break;
        }
        return List.copyOf(result);
    }

    private double match(NewsItemDto news, String topic) {
        String needle = normalized(topic);
        if (needle.isBlank()) return 0.0;
        String tag = normalized(news.semanticTag());
        if (tag.equals(needle)) return 1.0;
        if (!tag.isBlank() && (tag.contains(needle) || needle.contains(tag))) return 0.9;
        if (normalized(news.title()).contains(needle)) return 0.82;
        if (normalized(news.description()).contains(needle)) return 0.65;
        return 0.0;
    }

    private boolean expired(TopicSnapshot snapshot) {
        return Duration.between(snapshot.createdAt(), Instant.now()).toMinutes()
                >= Math.max(1, properties.getExplorationTtlMinutes());
    }

    private Set<String> normalizedSet(Iterable<String> values) {
        Set<String> result = new HashSet<>();
        values.forEach(value -> result.add(normalized(value)));
        return result;
    }

    private String normalized(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{P}]+", "");
    }

    private double clamp(double value) { return Math.max(0.0, Math.min(1.0, value)); }

    void putCachedTopics(Long userId, String category, List<String> topics) {
        topicCache.put(new TopicKey(userId, category), new TopicSnapshot(List.copyOf(topics), Instant.now(), "CACHE"));
    }

    private record TopicKey(Long userId, String category) { }
    private record TopicSnapshot(List<String> topics, Instant createdAt, String source) { }
    private record TopicResolution(List<String> topics, boolean cacheHit, String source) { }
}
