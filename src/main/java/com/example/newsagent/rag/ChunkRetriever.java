package com.example.newsagent.rag;

import com.example.newsagent.client.EmbeddingClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.entity.ArticleChunk;
import com.example.newsagent.repository.ArticleChunkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class ChunkRetriever {
    private static final Logger log = LoggerFactory.getLogger(ChunkRetriever.class);

    private final ArticleChunkRepository repository;
    private final EmbeddingClient embeddingClient;
    private final List<ChunkRecallChannel> channels;
    private final ReciprocalRankFusion fusion;
    private final ChunkReranker reranker;
    private final AppProperties.Rag properties;

    public ChunkRetriever(ArticleChunkRepository repository, EmbeddingClient embeddingClient,
                          List<ChunkRecallChannel> channels, ReciprocalRankFusion fusion,
                          ChunkReranker reranker, AppProperties appProperties) {
        this.repository = repository;
        this.embeddingClient = embeddingClient;
        this.channels = List.copyOf(channels);
        this.fusion = fusion;
        this.reranker = reranker;
        this.properties = appProperties.getRag();
    }

    public record Result(ArticleChunk chunk, double score, double semanticScore,
                         double keywordScore, double metadataScore, double rrfScore,
                         double rerankScore, List<String> matchedChannels) {
        public Result(ArticleChunk chunk, double score) {
            this(chunk, score, score, 0.0, 0.0, 0.0, -1.0, List.of("SEMANTIC"));
        }
    }

    public List<Result> searchAll(Long userId, String query, int topK, double minScore,
                                  boolean oneChunkPerArticle) {
        if (query == null || query.isBlank()) return List.of();
        return rank(query.trim(), embedSafely(query.trim()),
                repository.findAllByUserIdOrderByCreatedAtDesc(userId), topK, minScore,
                oneChunkPerArticle);
    }

    public List<Result> searchByUrl(Long userId, String sourceUrl, String query, int topK, double minScore) {
        if (sourceUrl == null || sourceUrl.isBlank() || query == null || query.isBlank()) return List.of();
        return rank(query.trim(), embedSafely(query.trim()),
                repository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, sourceUrl),
                topK, minScore, false);
    }

    /** 尚未完成向量索引时，仅使用 BM25 与元数据通道完成本次检索。 */
    public List<Result> searchTransient(String query, List<ArticleChunk> chunks, int topK, double minScore) {
        if (query == null || query.isBlank() || chunks == null || chunks.isEmpty()) return List.of();
        return rank(query.trim(), List.of(), chunks, topK, minScore, false);
    }

    public List<Result> searchRelatedToArticle(Long userId, String currentUrl, int topK, double minScore) {
        List<ArticleChunk> current = repository.findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, currentUrl);
        if (current.isEmpty()) return List.of();
        String currentTitle = current.get(0).getArticleTitle();
        List<ArticleChunk> history = repository.findAllByUserIdOrderByCreatedAtDesc(userId).stream()
                .filter(chunk -> !chunk.getSourceUrl().equals(currentUrl))
                .filter(chunk -> !chunk.getArticleTitle().equals(currentTitle))
                .toList();
        if (history.isEmpty()) return List.of();
        String query = relatedQuery(current);
        return rank(query, averageVector(current), history, topK, minScore, true);
    }

    private List<Result> rank(String query, List<Double> queryVector, List<ArticleChunk> chunks,
                              int topK, double minScore, boolean onePerArticle) {
        if (chunks.isEmpty()) return List.of();
        int safeTopK = Math.max(1, Math.min(topK, 10));
        if (!properties.isHybridEnabled()) {
            if (queryVector == null || queryVector.isEmpty()) return List.of();
            return legacySemanticRank(queryVector, chunks, safeTopK, minScore, onePerArticle);
        }

        int channelLimit = Math.max(safeTopK, Math.min(properties.getChannelCandidateLimit(), 100));
        RetrievalQuery retrievalQuery = new RetrievalQuery(query, queryVector, LocalDateTime.now());
        Map<ChunkRecallChannel.Source, List<ScoredChunk>> channelResults = new EnumMap<>(ChunkRecallChannel.Source.class);
        for (ChunkRecallChannel channel : channels) {
            channelResults.put(channel.source(), channel.recall(retrievalQuery, chunks, channelLimit));
        }
        int fusedLimit = Math.max(channelLimit, Math.max(properties.getRerankCandidateLimit(), safeTopK));
        List<ReciprocalRankFusion.FusedChunk> fused = fusion.fuse(channelResults, fusedLimit);
        if (fused.isEmpty()) return List.of();

        List<BaseCandidate> baseCandidates = fused.stream()
                .map(item -> new BaseCandidate(item, baseScore(item)))
                .sorted(Comparator.comparingDouble(BaseCandidate::baseScore).reversed())
                .toList();
        List<ChunkReranker.Candidate> rerankInput = new ArrayList<>();
        Map<String, BaseCandidate> byId = new LinkedHashMap<>();
        for (int i = 0; i < baseCandidates.size(); i++) {
            String id = "c" + i;
            BaseCandidate candidate = baseCandidates.get(i);
            byId.put(id, candidate);
            rerankInput.add(new ChunkReranker.Candidate(id, candidate.fused().chunk(), candidate.baseScore()));
        }
        Map<String, Double> rerankScores = reranker.rerank(query, rerankInput);
        double rerankBlend = Math.max(0.0, Math.min(1.0, properties.getRerankBlend()));
        List<Result> ranked = new ArrayList<>();
        for (Map.Entry<String, BaseCandidate> entry : byId.entrySet()) {
            BaseCandidate candidate = entry.getValue();
            Double rerankScore = rerankScores.get(entry.getKey());
            double finalScore = rerankScore == null ? candidate.baseScore()
                    : (1.0 - rerankBlend) * candidate.baseScore() + rerankBlend * rerankScore;
            ReciprocalRankFusion.FusedChunk item = candidate.fused();
            ranked.add(new Result(item.chunk(), clamp(finalScore),
                    item.channelScore(ChunkRecallChannel.Source.SEMANTIC),
                    item.channelScore(ChunkRecallChannel.Source.KEYWORD),
                    item.channelScore(ChunkRecallChannel.Source.METADATA),
                    item.rrfScore(), rerankScore == null ? -1.0 : rerankScore,
                    item.sources().stream().map(Enum::name).sorted().toList()));
        }
        List<Result> filtered = ranked.stream().filter(result -> result.score() >= minScore)
                .sorted(Comparator.comparingDouble(Result::score).reversed()).toList();
        List<Result> result = onePerArticle ? deduplicate(filtered, safeTopK)
                : filtered.stream().limit(safeTopK).toList();
        log.debug("RAG_RETRIEVAL queryLength={} chunks={} semantic={} keyword={} metadata={} fused={} final={}",
                query.length(), chunks.size(), channelResults.getOrDefault(ChunkRecallChannel.Source.SEMANTIC, List.of()).size(),
                channelResults.getOrDefault(ChunkRecallChannel.Source.KEYWORD, List.of()).size(),
                channelResults.getOrDefault(ChunkRecallChannel.Source.METADATA, List.of()).size(),
                fused.size(), result.size());
        return result;
    }

    private double baseScore(ReciprocalRankFusion.FusedChunk candidate) {
        double semanticWeight = nonNegative(properties.getFinalSemanticWeight());
        double keywordWeight = nonNegative(properties.getFinalKeywordWeight());
        double metadataWeight = nonNegative(properties.getFinalMetadataWeight());
        double rrfWeight = nonNegative(properties.getFinalRrfWeight());
        double weightSum = semanticWeight + keywordWeight + metadataWeight + rrfWeight;
        if (weightSum <= 0.0) return candidate.rrfScore();
        double weighted = (semanticWeight * candidate.channelScore(ChunkRecallChannel.Source.SEMANTIC)
                + keywordWeight * candidate.channelScore(ChunkRecallChannel.Source.KEYWORD)
                + metadataWeight * candidate.channelScore(ChunkRecallChannel.Source.METADATA)
                + rrfWeight * candidate.rrfScore()) / weightSum;
        double strongest = Math.max(candidate.rrfScore(), candidate.channelScores().values().stream()
                .mapToDouble(Double::doubleValue).max().orElse(0.0));
        return clamp(0.70 * weighted + 0.30 * strongest);
    }

    private List<Result> legacySemanticRank(List<Double> queryVector, List<ArticleChunk> chunks,
                                            int topK, double minScore, boolean onePerArticle) {
        List<Result> matches = chunks.stream().map(chunk -> {
                    double score = Math.max(0.0, VectorUtils.cosineSimilarity(queryVector, chunk.getVector()));
                    return new Result(chunk, score, score, 0.0, 0.0, 0.0, -1.0, List.of("SEMANTIC"));
                }).filter(result -> result.score() >= minScore)
                .sorted(Comparator.comparingDouble(Result::score).reversed()).toList();
        return onePerArticle ? deduplicate(matches, topK) : matches.stream().limit(topK).toList();
    }

    private List<Result> deduplicate(List<Result> matches, int topK) {
        Set<String> used = new HashSet<>();
        List<Result> result = new ArrayList<>();
        for (Result match : matches) {
            if (result.size() >= topK) break;
            if (used.add(match.chunk().getSourceUrl())) result.add(match);
        }
        return List.copyOf(result);
    }

    private List<Double> averageVector(List<ArticleChunk> chunks) {
        int dimensions = chunks.stream().map(ArticleChunk::getVector).filter(vector -> vector != null && !vector.isEmpty())
                .mapToInt(List::size).findFirst().orElse(0);
        if (dimensions == 0) return List.of();
        double[] sum = new double[dimensions];
        int count = 0;
        for (ArticleChunk chunk : chunks) {
            List<Double> vector = chunk.getVector();
            if (vector == null || vector.size() != dimensions) continue;
            for (int i = 0; i < dimensions; i++) sum[i] += vector.get(i);
            count++;
        }
        if (count == 0) return List.of();
        List<Double> average = new ArrayList<>(dimensions);
        for (double value : sum) average.add(value / count);
        return average;
    }

    private String relatedQuery(List<ArticleChunk> chunks) {
        StringBuilder value = new StringBuilder(chunks.get(0).getArticleTitle()).append(' ')
                .append(chunks.get(0).getSemanticTag()).append(' ')
                .append(chunks.get(0).getBroadCategory()).append(' ');
        for (ArticleChunk chunk : chunks.stream().limit(2).toList()) {
            value.append(chunk.getTextContent()).append(' ');
            if (value.length() > 1_400) break;
        }
        return value.length() <= 1_400 ? value.toString().trim() : value.substring(0, 1_400).trim();
    }

    private List<Double> embedSafely(String query) {
        try {
            List<Double> vector = embeddingClient.embed(query);
            return vector == null ? List.of() : vector;
        } catch (RuntimeException e) {
            if (!properties.isHybridEnabled()) throw e;
            log.warn("RAG_RETRIEVAL channel=SEMANTIC status=FALLBACK reason={}",
                    e.getClass().getSimpleName());
            return List.of();
        }
    }

    private double nonNegative(double value) { return Math.max(0.0, value); }
    private double clamp(double value) { return Math.max(0.0, Math.min(1.0, value)); }

    private record BaseCandidate(ReciprocalRankFusion.FusedChunk fused, double baseScore) { }
}
