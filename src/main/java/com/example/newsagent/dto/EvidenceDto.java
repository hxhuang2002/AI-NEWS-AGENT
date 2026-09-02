package com.example.newsagent.dto;

import java.util.List;

public record EvidenceDto(
        int rank,
        int chunkIndex,
        double similarity,
        String text,
        String sourceUrl,
        String articleTitle,
        List<String> retrievalChannels,
        double semanticScore,
        double keywordScore,
        double metadataScore,
        double rrfScore,
        double rerankScore
) { }
