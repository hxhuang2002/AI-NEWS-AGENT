package com.example.newsagent.service;

import com.example.newsagent.client.EmbeddingClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.entity.ArticleChunk;
import com.example.newsagent.entity.KnowledgeMemory;
import com.example.newsagent.repository.ArticleChunkRepository;
import com.example.newsagent.repository.KnowledgeMemoryRepository;
import com.example.newsagent.rag.TextChunker;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;

@Service
public class MemoryService {
    @FunctionalInterface
    public interface ProgressListener {
        ProgressListener NOOP = (stage, completed, total, message) -> { };

        void update(String stage, int completed, int total, String message);
    }

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);
    private final KnowledgeMemoryRepository memoryRepository;
    private final ArticleChunkRepository chunkRepository;
    private final EmbeddingClient embeddingClient;
    private final TextChunker textChunker;
    private final SemanticTagService semanticTagService;
    private final ArticleIndexPersistenceService indexPersistenceService;
    private final AppProperties.Rag ragProperties;
    private final Object[] indexLocks = java.util.stream.IntStream.range(0, 64)
            .mapToObj(ignored -> new Object()).toArray();

    public MemoryService(KnowledgeMemoryRepository memoryRepository, ArticleChunkRepository chunkRepository,
                         EmbeddingClient embeddingClient, TextChunker textChunker,
                         SemanticTagService semanticTagService,
                         ArticleIndexPersistenceService indexPersistenceService,
                         com.example.newsagent.config.AppProperties appProperties) {
        this.memoryRepository = memoryRepository;
        this.chunkRepository = chunkRepository;
        this.embeddingClient = embeddingClient;
        this.textChunker = textChunker;
        this.semanticTagService = semanticTagService;
        this.indexPersistenceService = indexPersistenceService;
        this.ragProperties = appProperties.getRag();
    }

    public void recordReadAndIndex(Long userId, NewsItemDto article) {
        recordReadAndIndex(userId, article, ProgressListener.NOOP);
    }

    public void recordReadAndIndex(Long userId, NewsItemDto article, ProgressListener progress) {
        ProgressListener listener = progress == null ? ProgressListener.NOOP : progress;
        ensureIndexed(userId, article, listener);
        if (!hasIndexableFullContent(article)) return;
        Object lock = lockFor(userId, article.url());
        synchronized (lock) {
            String material = article.content();
            String contentHash = sha256(material);
            String boundedMaterial = abbreviate(material, KnowledgeMemory.MAX_TEXT_CONTENT_LENGTH);
            List<KnowledgeMemory> existingRows = memoryRepository
                    .findByUserIdAndSourceUrlOrderByTimestampDesc(userId, article.url());
            KnowledgeMemory existing = existingRows.isEmpty() ? null : existingRows.get(0);
            String semanticTag = semanticTagService.resolveSemanticTag(article.title(), article.description(),
                    article.content(), article.broadCategory(), article.semanticTag());
            if (existing == null) {
                report(listener, "MEMORY", 0, 1, "正在生成并保存长期记忆向量");
                memoryRepository.save(new KnowledgeMemory(userId, article.title(), semanticTag,
                        article.broadCategory(), boundedMaterial, embeddingClient.embed(material),
                        article.url(), article.contentSource(), contentHash));
                report(listener, "MEMORY_SAVED", 1, 1, "长期记忆已保存");
                return;
            }
            boolean sameContent = contentHash.equals(existing.getContentHash())
                    || (existing.getContentHash().isBlank() && boundedMaterial.equals(existing.getTextContent()));
            report(listener, "MEMORY", 0, 1, sameContent
                    ? "正在更新长期记忆，复用已有文章向量"
                    : "正文已变化，正在重新生成长期记忆向量");
            List<Double> vector = sameContent ? existing.getVector() : embeddingClient.embed(material);
            boolean incrementReadCount = existing.getTimestamp() == null
                    || existing.getTimestamp().isBefore(LocalDateTime.now().minusMinutes(
                    Math.max(0, ragProperties.getReadSessionDedupMinutes())));
            existing.keepAtLeastReadCount(existingRows.stream().mapToInt(KnowledgeMemory::getReadCount).sum());
            existing.refreshRead(article.title(), semanticTag, article.broadCategory(), boundedMaterial,
                    vector, article.contentSource(), contentHash, incrementReadCount);
            memoryRepository.save(existing);
            if (existingRows.size() > 1) {
                memoryRepository.deleteAllInBatch(existingRows.subList(1, existingRows.size()));
                log.info("KNOWLEDGE_MEMORY action=CONSOLIDATE url={} removedDuplicates={}",
                        article.url(), existingRows.size() - 1);
            }
            report(listener, "MEMORY_SAVED", 1, 1,
                    "长期记忆已更新 · 累计有效阅读 " + existing.getReadCount() + " 次");
        }
    }

    public void ensureIndexed(Long userId, NewsItemDto article) {
        ensureIndexed(userId, article, ProgressListener.NOOP);
    }

    public void ensureIndexed(Long userId, NewsItemDto article, ProgressListener progress) {
        ProgressListener listener = progress == null ? ProgressListener.NOOP : progress;
        Object lock = lockFor(userId, article == null ? "" : article.url());
        synchronized (lock) {
            String sourceUrl = article == null ? "" : article.url();
            List<ArticleChunk> existing = chunkRepository
                    .findByUserIdAndSourceUrlOrderByChunkIndexAsc(userId, sourceUrl);
            if (!hasIndexableFullContent(article)) {
                if (!existing.isEmpty()) {
                    indexPersistenceService.delete(userId, sourceUrl);
                    log.info("RAG_INDEX action=DELETE url={} oldChunks={} reason=CONTENT_NOT_INDEXABLE",
                            sourceUrl, existing.size());
                }
                report(listener, "NOT_INDEXED", 0, 0, "当前仅有摘要，暂不写入向量库");
                return;
            }
            String material = article.content();
            report(listener, "CHUNKING", 0, 0, "正在切分新闻正文");
            List<String> chunks = textChunker.split(material);
            boolean unchanged = existing.size() == chunks.size();
            for (int i = 0; unchanged && i < chunks.size(); i++) {
                unchanged = chunks.get(i).equals(existing.get(i).getTextContent());
            }
            String contentHash = sha256(material);
            if (unchanged) {
                boolean metadataChanged = existing.stream()
                        .map(chunk -> chunk.refreshMetadata(article.semanticTag(), article.broadCategory(),
                                article.source(), article.publishTime()))
                        .reduce(false, Boolean::logicalOr);
                if (metadataChanged) indexPersistenceService.saveMetadata(existing);
                log.debug("RAG_INDEX action=REUSE url={} chunks={} contentHash={}",
                        article.url(), chunks.size(), contentHash);
                report(listener, "REUSED", chunks.size(), chunks.size(),
                        "正文未变化，已复用 " + chunks.size() + " 个 Chunk 向量");
                return;
            }
            log.info("RAG_INDEX action=REBUILD url={} oldChunks={} newChunks={} contentHash={}",
                    article.url(), existing.size(), chunks.size(), contentHash);
            List<ArticleChunk> replacements = new java.util.ArrayList<>(chunks.size());
            report(listener, "EMBEDDING", 0, chunks.size(),
                    "正在生成 Chunk 向量（0/" + chunks.size() + "）");
            for (int i = 0; i < chunks.size(); i++) {
                replacements.add(new ArticleChunk(userId, article.title(), article.url(), i,
                        chunks.get(i), embeddingClient.embed(chunks.get(i)), article.semanticTag(),
                        article.broadCategory(), article.source(), article.publishTime()));
                report(listener, "EMBEDDING", i + 1, chunks.size(),
                        "正在生成 Chunk 向量（" + (i + 1) + "/" + chunks.size() + "）");
            }
            report(listener, "SAVING", 0, chunks.size(),
                    "正在保存 " + chunks.size() + " 个 Chunk 向量");
            indexPersistenceService.replace(userId, article.url(), replacements);
            report(listener, "VECTOR_SAVED", chunks.size(), chunks.size(),
                    "已保存 " + chunks.size() + " 个 Chunk 向量");
        }
    }

    public boolean isIndexed(Long userId, String sourceUrl) {
        return chunkRepository.countByUserIdAndSourceUrl(userId, sourceUrl) > 0;
    }

    public long indexedChunkCount(Long userId, String sourceUrl) {
        return chunkRepository.countByUserIdAndSourceUrl(userId, sourceUrl);
    }

    public boolean isIndexable(NewsItemDto article) { return hasIndexableFullContent(article); }

    public List<KnowledgeMemory> recent(Long userId) { return memoryRepository.findTop5ByUserIdOrderByTimestampDesc(userId); }

    public List<String> recentTags(Long userId) {
        return new LinkedHashSet<>(memoryRepository.findTop20ByUserIdOrderByTimestampDesc(userId).stream()
                .map(this::validatedRecentTag)
                .filter(tag -> tag != null && !tag.isBlank()).toList()).stream().limit(8).toList();
    }

    public String resolvedSemanticTag(KnowledgeMemory memory) {
        return semanticTagService.resolveSemanticTag(memory.getDocName(), memory.getTextContent(),
                memory.getTextContent(), memory.getBroadCategory(), memory.getSemanticTag());
    }

    private String validatedRecentTag(KnowledgeMemory memory) {
        String tag = resolvedSemanticTag(memory);
        return semanticTagService.isHighQualityTag(tag, memory.getBroadCategory(),
                memory.getDocName(), memory.getTextContent()) ? tag : "";
    }

    private boolean hasIndexableFullContent(NewsItemDto article) {
        return article != null && article.content() != null && !article.content().isBlank()
                && !ArticleContentService.isSummaryOnlySource(article.contentSource());
    }

    private String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private Object lockFor(Long userId, String sourceUrl) {
        int hash = java.util.Objects.hash(userId, sourceUrl == null ? "" : sourceUrl);
        return indexLocks[Math.floorMod(hash, indexLocks.length)];
    }

    private void report(ProgressListener listener, String stage, int completed, int total, String message) {
        try {
            listener.update(stage, completed, total, message);
        } catch (RuntimeException failure) {
            log.debug("RAG_INDEX action=PROGRESS_NOTIFY status=IGNORED stage={} reason={}",
                    stage, failure.getMessage());
        }
    }

    static String abbreviate(String value, int max) {
        if (value == null) return null;
        if (max <= 0) return "";
        if (value.length() <= max) return value;
        if (max == 1) return "…";
        return value.substring(0, max - 1) + "…";
    }
}
