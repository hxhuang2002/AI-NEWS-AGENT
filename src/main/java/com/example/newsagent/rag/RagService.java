package com.example.newsagent.rag;

import com.example.newsagent.client.LlmClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.AnalysisResponse;
import com.example.newsagent.dto.EvidenceDto;
import com.example.newsagent.dto.RagResponse;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleChunk;
import com.example.newsagent.service.ArticleContentService;
import com.example.newsagent.service.ArticleIndexService;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;

@Service
public class RagService {
    private static final String NO_EVIDENCE = "根据当前检索到的文章内容，无法确定。";

    private final ChunkRetriever retriever;
    private final AppProperties.Rag properties;
    private final LlmClient llmClient;
    private final TextChunker textChunker;

    public RagService(ChunkRetriever retriever, AppProperties appProperties, LlmClient llmClient,
                      TextChunker textChunker) {
        this.retriever = retriever;
        this.properties = appProperties.getRag();
        this.llmClient = llmClient;
        this.textChunker = textChunker;
    }

    public RagResponse ask(Long userId, String sourceUrl, String question) {
        return answer(userId, sourceUrl, null, question, ArticleIndexService.State.READY);
    }

    public RagResponse ask(Long userId, NewsItemDto article, String question,
                           ArticleIndexService.State indexState) {
        return answer(userId, article.url(), article, question, indexState);
    }

    private RagResponse answer(Long userId, String sourceUrl, NewsItemDto article, String question,
                               ArticleIndexService.State indexState) {
        List<ChunkRetriever.Result> results = retriever.searchByUrl(userId, sourceUrl, question,
                properties.getArticleQaTopK(), properties.getArticleQaMinSimilarity());
        boolean lexicalFallback = false;
        if (results.isEmpty() && hasFullContent(article)) {
            List<String> rawChunks = textChunker.split(article.content());
            List<ArticleChunk> transientChunks = java.util.stream.IntStream.range(0, rawChunks.size())
                    .mapToObj(index -> new ArticleChunk(userId, article.title(), article.url(), index,
                            rawChunks.get(index), List.of(), article.semanticTag(), article.broadCategory(),
                            article.source(), article.publishTime())).toList();
            results = retriever.searchTransient(question, transientChunks, properties.getArticleQaTopK(),
                    Math.min(properties.getArticleQaMinSimilarity(), 0.15));
            lexicalFallback = !results.isEmpty();
        }
        List<EvidenceDto> evidence = evidence(results);
        if (evidence.isEmpty()) return new RagResponse(NO_EVIDENCE, List.of(), indexState.name(), false);
        String prompt = "问题：" + question + "\n检索证据：\n" + evidenceText(evidence) +
                "\n只能依据以上证据回答；证据不足时明确说无法确定。";
        String answer = llmClient.complete("你是严格的 RAG 问答助手，不使用检索证据以外的常识补答。", prompt);
        return new RagResponse(answer, evidence, indexState.name(), lexicalFallback);
    }

    public AnalysisResponse memoryEcho(Long userId, String sourceUrl) {
        List<ChunkRetriever.Result> results = retriever.searchRelatedToArticle(userId, sourceUrl,
                properties.getRelatedMemoryTopK(), properties.getRelatedMemoryMinSimilarity());
        List<EvidenceDto> evidence = evidence(results);
        if (results.isEmpty() || results.get(0).score() < properties.getMemoryTriggerSimilarity()) {
            return new AnalysisResponse("未发现足够强的长期记忆关联。", evidence, false);
        }
        String answer = llmClient.complete("你负责判断当前文章与长期记忆证据是否存在真实关联，连不上必须回答无关联。",
                evidenceText(evidence));
        return new AnalysisResponse(answer, evidence, false);
    }

    private List<EvidenceDto> evidence(List<ChunkRetriever.Result> results) {
        return java.util.stream.IntStream.range(0, results.size()).mapToObj(i -> {
            ChunkRetriever.Result result = results.get(i);
            return new EvidenceDto(i + 1, result.chunk().getChunkIndex(),
                    Double.parseDouble(String.format(Locale.US, "%.4f", result.score())),
                    result.chunk().getTextContent(), result.chunk().getSourceUrl(), result.chunk().getArticleTitle(),
                    result.matchedChannels(), round(result.semanticScore()), round(result.keywordScore()),
                    round(result.metadataScore()), round(result.rrfScore()), round(result.rerankScore()));
        }).toList();
    }

    private String evidenceText(List<EvidenceDto> evidence) {
        return evidence.stream().map(e -> "[Chunk " + e.chunkIndex() + ", relevance=" + e.similarity()
                        + ", channels=" + String.join("+", e.retrievalChannels()) + "] " + e.text())
                .reduce((a, b) -> a + "\n" + b).orElse("");
    }

    private double round(double value) {
        if (value < 0.0) return value;
        return Double.parseDouble(String.format(Locale.US, "%.4f", value));
    }

    private boolean hasFullContent(NewsItemDto article) {
        return article != null && article.content() != null && !article.content().isBlank()
                && !ArticleContentService.isSummaryOnlySource(article.contentSource());
    }
}
