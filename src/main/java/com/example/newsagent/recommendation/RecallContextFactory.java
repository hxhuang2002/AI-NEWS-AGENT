package com.example.newsagent.recommendation;

import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.KnowledgeMemory;
import com.example.newsagent.entity.Preference;
import com.example.newsagent.repository.KnowledgeMemoryRepository;
import com.example.newsagent.repository.PreferenceRepository;
import com.example.newsagent.repository.UserArticleReadRepository;
import com.example.newsagent.service.SemanticTagService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class RecallContextFactory {
    private final KnowledgeMemoryRepository memoryRepository;
    private final UserArticleReadRepository readRepository;
    private final PreferenceRepository preferenceRepository;
    private final SemanticTagService semanticTagService;
    private final RecommendationExposureTracker exposureTracker;
    private final AppProperties.Recall properties;

    @Autowired
    public RecallContextFactory(KnowledgeMemoryRepository memoryRepository,
                                UserArticleReadRepository readRepository,
                                PreferenceRepository preferenceRepository,
                                SemanticTagService semanticTagService,
                                RecommendationExposureTracker exposureTracker,
                                AppProperties appProperties) {
        this.memoryRepository = memoryRepository;
        this.readRepository = readRepository;
        this.preferenceRepository = preferenceRepository;
        this.semanticTagService = semanticTagService;
        this.exposureTracker = exposureTracker;
        this.properties = appProperties.getRecommendation().getRecall();
    }

    public RecallContextFactory(KnowledgeMemoryRepository memoryRepository,
                                PreferenceRepository preferenceRepository,
                                SemanticTagService semanticTagService,
                                RecommendationExposureTracker exposureTracker,
                                AppProperties appProperties) {
        this(memoryRepository, null, preferenceRepository, semanticTagService, exposureTracker, appProperties);
    }

    public RecallContext create(Long userId) {
        return create(userId, "全部", List.of());
    }

    public RecallContext create(Long userId, String category, List<NewsItemDto> currentNewsPool) {
        String selectedCategory = com.example.newsagent.service.NewsService.normalizeCategory(category);
        LocalDateTime now = LocalDateTime.now();
        List<KnowledgeMemory> allMemories = memoryRepository.findTop20ByUserIdOrderByTimestampDesc(userId).stream()
                .limit(Math.max(1, properties.getRecentMemoryLimit())).toList();
        List<KnowledgeMemory> categoryMemories = allMemories.stream()
                .filter(memory -> "全部".equals(selectedCategory)
                        || selectedCategory.equals(com.example.newsagent.service.NewsService
                        .normalizeCategory(memory.getBroadCategory())))
                .toList();
        List<Preference> preferences = List.copyOf(
                preferenceRepository.findAllByUserIdAndBlockedTrueOrderByLastUpdatedDesc(userId));
        InterestComputation interestComputation = interestScores(categoryMemories, now);
        Set<String> seen = new LinkedHashSet<>();
        LocalDateTime seenCutoff = now.minusHours(Math.max(0, properties.getReadExclusionHours()));
        allMemories.stream().filter(memory -> !memory.getTimestamp().isBefore(seenCutoff))
                .map(KnowledgeMemory::getSourceUrl).filter(url -> url != null && !url.isBlank())
                .map(CandidateMerger::normalizeUrl).forEach(seen::add);
        if (readRepository != null) {
            readRepository.findByUserIdAndLastMeaningfulAtAfterOrderByLastMeaningfulAtDesc(userId, seenCutoff).stream()
                    .map(com.example.newsagent.entity.UserArticleRead::getSourceUrl)
                    .filter(url -> url != null && !url.isBlank())
                    .map(CandidateMerger::normalizeUrl).forEach(seen::add);
        }
        List<NewsItemDto> categoryPool = (currentNewsPool == null ? List.<NewsItemDto>of() : currentNewsPool)
                .stream().filter(item -> "全部".equals(selectedCategory)
                        || selectedCategory.equals(com.example.newsagent.service.NewsService
                        .normalizeCategory(item.broadCategory())))
                .toList();
        return new RecallContext(userId, selectedCategory, now, List.copyOf(categoryMemories), preferences,
                Set.copyOf(seen), interestComputation.scores(), weightedProfile(categoryMemories, now),
                List.copyOf(categoryPool), exposureTracker.penalties(userId, selectedCategory, Instant.now()),
                interestComputation.profiles());
    }

    private InterestComputation interestScores(List<KnowledgeMemory> memories, LocalDateTime now) {
        Map<String, MutableInterest> aggregate = new LinkedHashMap<>();
        double halfLife = Math.max(1.0, properties.getRecentHalfLifeHours());
        for (KnowledgeMemory memory : memories) {
            String tag = semanticTagService.canonicalTag(memory.getSemanticTag(), memory.getBroadCategory(),
                    memory.getDocName(), memory.getTextContent());
            if (tag.isBlank()) continue;
            double ageHours = Math.max(0.0, Duration.between(memory.getTimestamp(), now).toMinutes() / 60.0);
            double recency = Math.pow(0.5, ageHours / halfLife);
            MutableInterest value = aggregate.computeIfAbsent(tag, ignored -> new MutableInterest());
            int readCount = memory.getReadCount();
            value.readCount += readCount;
            value.score += recency * (1.0 + 0.25 * Math.log1p(Math.max(0, readCount - 1)));
            if (value.lastReadAt == null || memory.getTimestamp().isAfter(value.lastReadAt)) {
                value.lastReadAt = memory.getTimestamp();
                value.latestRecency = recency;
                value.broadCategory = com.example.newsagent.service.NewsService
                        .normalizeCategory(memory.getBroadCategory());
            }
        }
        LinkedHashMap<String, Double> sorted = new LinkedHashMap<>();
        aggregate.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, MutableInterest>>comparingDouble(
                        entry -> entry.getValue().score).reversed())
                .limit(Math.max(1, properties.getRecentTopicLimit()))
                .forEach(entry -> sorted.put(entry.getKey(), entry.getValue().score));
        double max = sorted.values().stream().mapToDouble(Double::doubleValue).max().orElse(0.0);
        if (max > 0.0) sorted.replaceAll((ignored, value) -> value / max);
        List<InterestProfileEntry> profiles = sorted.entrySet().stream().map(entry -> {
            MutableInterest value = aggregate.get(entry.getKey());
            return new InterestProfileEntry(entry.getKey(), value.broadCategory, value.readCount,
                    value.lastReadAt, value.latestRecency, entry.getValue());
        }).toList();
        return new InterestComputation(Map.copyOf(sorted), List.copyOf(profiles));
    }

    private List<Double> weightedProfile(List<KnowledgeMemory> memories, LocalDateTime now) {
        int dimensions = memories.stream().map(KnowledgeMemory::getVector)
                .filter(vector -> vector != null && !vector.isEmpty()).mapToInt(List::size).findFirst().orElse(0);
        if (dimensions == 0) return List.of();
        double[] result = new double[dimensions];
        double totalWeight = 0.0;
        double halfLife = Math.max(1.0, properties.getRecentHalfLifeHours());
        for (KnowledgeMemory memory : memories) {
            List<Double> vector = memory.getVector();
            if (vector == null || vector.size() != dimensions) continue;
            double ageHours = Math.max(0.0, Duration.between(memory.getTimestamp(), now).toMinutes() / 60.0);
            double weight = Math.pow(0.5, ageHours / halfLife)
                    * (1.0 + 0.15 * Math.log1p(Math.max(0, memory.getReadCount() - 1)));
            for (int i = 0; i < dimensions; i++) result[i] += vector.get(i) * weight;
            totalWeight += weight;
        }
        if (totalWeight == 0.0) return List.of();
        double norm = 0.0;
        for (double value : result) norm += value * value;
        norm = Math.sqrt(norm);
        if (norm == 0.0) return List.of();
        List<Double> normalized = new ArrayList<>(dimensions);
        for (double value : result) normalized.add(value / norm);
        return List.copyOf(normalized);
    }

    private record InterestComputation(Map<String, Double> scores, List<InterestProfileEntry> profiles) { }

    private static final class MutableInterest {
        private String broadCategory = "全部";
        private int readCount;
        private LocalDateTime lastReadAt;
        private double latestRecency;
        private double score;
    }
}
