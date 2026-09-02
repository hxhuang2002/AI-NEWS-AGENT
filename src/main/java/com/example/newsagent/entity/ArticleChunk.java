package com.example.newsagent.entity;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.util.List;

@Entity
@Table(name = "article_chunks",
        uniqueConstraints = @UniqueConstraint(name = "uk_chunk_user_url_index", columnNames = {"userId", "sourceUrl", "chunkIndex"}),
        indexes = @Index(name = "idx_chunk_user_url", columnList = "userId,sourceUrl"))
public class ArticleChunk {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private Long userId;
    @Column(nullable = false)
    private String articleTitle;
    @Column(nullable = false, length = 1000)
    private String sourceUrl;
    @Column(nullable = false)
    private int chunkIndex;
    @Column(nullable = false, length = 4000)
    private String textContent;
    @Convert(converter = VectorListConverter.class)
    @Column(nullable = false, columnDefinition = "TEXT")
    private List<Double> vector;
    @Column(nullable = false)
    private LocalDateTime createdAt;
    @Column(length = 120)
    private String semanticTag;
    @Column(length = 64)
    private String broadCategory;
    @Column(length = 200)
    private String articleSource;
    private LocalDateTime publishedAt;

    protected ArticleChunk() { }

    public ArticleChunk(Long userId, String articleTitle, String sourceUrl, int chunkIndex,
                        String textContent, List<Double> vector) {
        this(userId, articleTitle, sourceUrl, chunkIndex, textContent, vector,
                "", "", "", null);
    }

    public ArticleChunk(Long userId, String articleTitle, String sourceUrl, int chunkIndex,
                        String textContent, List<Double> vector, String semanticTag,
                        String broadCategory, String articleSource, LocalDateTime publishedAt) {
        this.userId = userId;
        this.articleTitle = articleTitle;
        this.sourceUrl = sourceUrl;
        this.chunkIndex = chunkIndex;
        this.textContent = textContent;
        this.vector = vector;
        this.semanticTag = safe(semanticTag);
        this.broadCategory = safe(broadCategory);
        this.articleSource = safe(articleSource);
        this.publishedAt = publishedAt;
        this.createdAt = LocalDateTime.now();
    }

    public boolean refreshMetadata(String semanticTag, String broadCategory,
                                   String articleSource, LocalDateTime publishedAt) {
        String nextTag = safe(semanticTag);
        String nextCategory = safe(broadCategory);
        String nextSource = safe(articleSource);
        boolean changed = !nextTag.equals(safe(this.semanticTag))
                || !nextCategory.equals(safe(this.broadCategory))
                || !nextSource.equals(safe(this.articleSource))
                || !java.util.Objects.equals(publishedAt, this.publishedAt);
        this.semanticTag = nextTag;
        this.broadCategory = nextCategory;
        this.articleSource = nextSource;
        this.publishedAt = publishedAt;
        return changed;
    }

    private static String safe(String value) { return value == null ? "" : value; }

    public Long getId() { return id; }
    public Long getUserId() { return userId; }
    public String getArticleTitle() { return articleTitle; }
    public String getSourceUrl() { return sourceUrl; }
    public int getChunkIndex() { return chunkIndex; }
    public String getTextContent() { return textContent; }
    public List<Double> getVector() { return vector; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public String getSemanticTag() { return semanticTag; }
    public String getBroadCategory() { return broadCategory; }
    public String getArticleSource() { return articleSource; }
    public LocalDateTime getPublishedAt() { return publishedAt; }
}
