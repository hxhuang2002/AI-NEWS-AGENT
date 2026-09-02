package com.example.newsagent.dto;

import java.util.List;

public record RagResponse(String answer, List<EvidenceDto> evidence,
                          String indexStatus, boolean lexicalFallback) {
    public RagResponse(String answer, List<EvidenceDto> evidence) {
        this(answer, evidence, "READY", false);
    }
}
