package com.example.newsagent.controller;

import com.example.newsagent.dto.AnalysisResponse;
import com.example.newsagent.dto.RagResponse;
import com.example.newsagent.rag.RagService;
import com.example.newsagent.service.AnalysisService;
import com.example.newsagent.service.ArticleEngagementService;
import com.example.newsagent.service.ArticleIndexService;
import com.example.newsagent.service.CurrentUserService;
import com.example.newsagent.service.NewsService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RagController {
    private final RagService ragService;
    private final AnalysisService analysisService;
    private final CurrentUserService currentUserService;
    private final NewsService newsService;
    private final ArticleEngagementService engagementService;
    private final ArticleIndexService indexService;

    public RagController(RagService ragService, AnalysisService analysisService,
                         CurrentUserService currentUserService, NewsService newsService,
                         ArticleEngagementService engagementService, ArticleIndexService indexService) {
        this.ragService = ragService;
        this.analysisService = analysisService;
        this.currentUserService = currentUserService;
        this.newsService = newsService;
        this.engagementService = engagementService;
        this.indexService = indexService;
    }

    @PostMapping("/api/rag/ask")
    public ResponseEntity<RagResponse> ask(@RequestBody AskRequest request) {
        Long userId = currentUserService.require().getId();
        var article = newsService.article(request.url());
        engagementService.recordEngagement(userId, article.url(), 0, 0,
                ArticleEngagementService.Reason.QUESTION);
        ArticleIndexService.State state = indexService.requestAndWait(userId, article);
        return ResponseEntity.ok(ragService.ask(userId, article, request.question(), state));
    }

    @PostMapping("/api/memory/echo")
    public ResponseEntity<AnalysisResponse> memory(@RequestBody UrlRequest request) {
        Long userId = currentUserService.require().getId();
        var article = newsService.article(request.url());
        engagementService.recordEngagement(userId, article.url(), 0, 0,
                ArticleEngagementService.Reason.MEMORY_ECHO);
        indexService.requestAndWait(userId, article);
        return ResponseEntity.ok(ragService.memoryEcho(userId, article.url()));
    }

    @PostMapping("/api/stance-prism")
    public ResponseEntity<AnalysisResponse> stance(@RequestBody UrlRequest request) {
        return ResponseEntity.ok(analysisService.stancePrism(request.url()));
    }

    @PostMapping("/api/butterfly")
    public ResponseEntity<AnalysisResponse> butterfly(@RequestBody UrlRequest request) {
        return ResponseEntity.ok(analysisService.butterfly(request.url()));
    }

    public record AskRequest(String url, String question) { }
    public record UrlRequest(String url) { }
}
