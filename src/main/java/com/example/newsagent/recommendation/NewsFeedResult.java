package com.example.newsagent.recommendation;

import com.example.newsagent.dto.NewsItemDto;

import java.util.List;

public record NewsFeedResult(
        List<NewsItemDto> items,
        List<FeedItem> metadata,
        List<CandidateNews> personalized,
        MultiRecallResult recall,
        int naturalCount,
        long totalLatencyMillis,
        FeedAgentDecision feedAgentDecision
) {
    public NewsFeedResult(List<NewsItemDto> items, List<FeedItem> metadata,
                          List<CandidateNews> personalized, MultiRecallResult recall,
                          int naturalCount, long totalLatencyMillis) {
        this(items, metadata, personalized, recall, naturalCount, totalLatencyMillis,
                FeedAgentDecision.disabled());
    }
}
