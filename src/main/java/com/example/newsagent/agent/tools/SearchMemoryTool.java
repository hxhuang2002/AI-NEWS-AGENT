package com.example.newsagent.agent.tools;

import com.example.newsagent.agent.AgentContext;
import com.example.newsagent.agent.AgentTool;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.rag.ChunkRetriever;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@Order(2)
public class SearchMemoryTool implements AgentTool {
    private final ChunkRetriever retriever;
    private final AppProperties.Rag properties;
    private final ObjectMapper mapper;

    public SearchMemoryTool(ChunkRetriever retriever, AppProperties appProperties, ObjectMapper mapper) {
        this.retriever = retriever;
        this.properties = appProperties.getRag();
        this.mapper = mapper;
    }

    public String getName() { return "SearchMemory"; }
    public String getDescription() { return "在当前用户过去阅读过的文章 Chunk 中执行语义、BM25 与元数据混合检索，用于确认长期关注主题。"; }
    public JsonNode getParametersSchema() {
        ObjectNode propertiesNode = mapper.createObjectNode();
        propertiesNode.set("query", mapper.createObjectNode().put("type", "string")
                .put("description", "单个具体语义主题；不要拼接多个分类或兴趣词"));
        propertiesNode.set("candidateId", mapper.createObjectNode().put("type", "string")
                .put("description", "可选；若已选择召回候选，则优先用该候选 semanticTag 检索"));
        propertiesNode.set("topK", mapper.createObjectNode().put("type", "integer").put("description", "1 到 5"));
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        schema.set("properties", propertiesNode);
        schema.set("required", mapper.createArrayNode().add("query"));
        return schema;
    }

    public JsonNode execute(AgentContext context, JsonNode arguments) {
        String requestedQuery = arguments.path("query").asText("").trim();
        String query = resolveQuery(context, arguments.path("candidateId").asText("").trim(), requestedQuery);
        if (query.isEmpty()) return mapper.createObjectNode().put("status", "error").put("message", "query 不能为空");
        int topK = Math.max(1, Math.min(arguments.path("topK").asInt(properties.getAgentMemoryTopK()), 5));
        List<ChunkRetriever.Result> matches = retriever.searchAll(context.userId(), query, topK,
                properties.getAgentMemoryMinSimilarity(), true);
        if (matches.isEmpty()) return mapper.createObjectNode().put("status", "no_match")
                .put("requestedQuery", requestedQuery).put("query", query)
                .put("message", "没有找到足够相关的历史阅读记忆");
        ObjectNode result = mapper.createObjectNode().put("status", "success")
                .put("requestedQuery", requestedQuery).put("query", query).put("count", matches.size());
        ArrayNode items = result.putArray("results");
        for (int i = 0; i < matches.size(); i++) {
            ChunkRetriever.Result match = matches.get(i);
            items.addObject().put("rank", i + 1).put("articleTitle", match.chunk().getArticleTitle())
                    .put("sourceUrl", match.chunk().getSourceUrl()).put("chunkIndex", match.chunk().getChunkIndex())
                    .put("relevance", match.score()).put("similarity", match.score())
                    .putPOJO("retrievalChannels", match.matchedChannels())
                    .put("semanticScore", match.semanticScore()).put("keywordScore", match.keywordScore())
                    .put("metadataScore", match.metadataScore()).put("rrfScore", match.rrfScore())
                    .put("rerankScore", match.rerankScore()).put("content", match.chunk().getTextContent());
        }
        return result;
    }

    private String resolveQuery(AgentContext context, String candidateId, String requestedQuery) {
        Object metadataObject = context.state().get(RecallNewsCandidatesTool.STATE_CANDIDATE_METADATA);
        if (!(metadataObject instanceof Map<?, ?> metadata)) return requestedQuery;
        if (!candidateId.isBlank() && metadata.get(candidateId)
                instanceof com.example.newsagent.recommendation.CandidateNews selected) {
            String tag = safeTag(selected);
            if (!tag.isBlank()) return tag;
        }
        List<com.example.newsagent.recommendation.CandidateNews> candidates = metadata.values().stream()
                .filter(com.example.newsagent.recommendation.CandidateNews.class::isInstance)
                .map(com.example.newsagent.recommendation.CandidateNews.class::cast)
                .sorted(java.util.Comparator.comparingDouble(
                        (com.example.newsagent.recommendation.CandidateNews candidate) ->
                                candidate.finalScore()).reversed())
                .toList();
        List<String> matchingTags = candidates.stream().map(this::safeTag).filter(tag -> !tag.isBlank())
                .filter(tag -> normalize(requestedQuery).contains(normalize(tag))).distinct().toList();
        if (matchingTags.size() == 1) return matchingTags.get(0);
        if (looksLikeMultipleTopics(requestedQuery) && !candidates.isEmpty()) {
            String topTag = safeTag(candidates.get(0));
            if (!topTag.isBlank()) return topTag;
        }
        return requestedQuery;
    }

    private boolean looksLikeMultipleTopics(String query) {
        if (query == null || query.isBlank()) return false;
        if (query.matches(".*[，,、;；/|].*")) return true;
        String[] tokens = query.trim().split("\\s+");
        return tokens.length >= 3;
    }

    private String safeTag(com.example.newsagent.recommendation.CandidateNews candidate) {
        String tag = candidate.news().semanticTag();
        return tag == null ? "" : tag.trim();
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s\\p{P}]+", "");
    }
}
