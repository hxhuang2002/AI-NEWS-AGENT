package com.example.newsagent.recommendation;

import com.example.newsagent.dto.NewsItemDto;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public class CandidateNews {
    private final NewsItemDto news;
    private final EnumSet<RecallSource> recallSources = EnumSet.noneOf(RecallSource.class);
    private final EnumMap<RecallSource, Double> sourceScores = new EnumMap<>(RecallSource.class);
    private final Set<String> matchedInterests = new LinkedHashSet<>();
    private String candidateId;
    private double providerRankScore;
    private double freshnessScore;
    private double exposurePenalty;
    private double finalScore;

    public CandidateNews(NewsItemDto news) { this.news = news; }

    public static CandidateNews recalled(NewsItemDto news, RecallSource source, double score, String interest) {
        return new CandidateNews(news).addSignal(source, score, interest);
    }

    public CandidateNews addSignal(RecallSource source, double score, String interest) {
        recallSources.add(source);
        sourceScores.merge(source, clamp(score), Math::max);
        if (interest != null && !interest.isBlank()) matchedInterests.add(interest.trim());
        return this;
    }

    public void merge(CandidateNews other) {
        other.sourceScores.forEach((source, score) -> addSignal(source, score, null));
        matchedInterests.addAll(other.matchedInterests);
        providerRankScore = Math.max(providerRankScore, other.providerRankScore);
    }

    public CandidateNews copy() {
        CandidateNews copy = new CandidateNews(news);
        copy.merge(this);
        copy.candidateId = candidateId;
        copy.providerRankScore = providerRankScore;
        copy.freshnessScore = freshnessScore;
        copy.exposurePenalty = exposurePenalty;
        copy.finalScore = finalScore;
        return copy;
    }

    private double clamp(double value) { return Math.max(0.0, Math.min(1.0, value)); }
    public NewsItemDto news() { return news; }
    public Set<RecallSource> recallSources() { return Collections.unmodifiableSet(recallSources); }
    public Map<RecallSource, Double> sourceScores() { return Collections.unmodifiableMap(sourceScores); }
    public Set<String> matchedInterests() { return Collections.unmodifiableSet(matchedInterests); }
    public String candidateId() { return candidateId; }
    public void candidateId(String value) { candidateId = value; }
    public double providerRankScore() { return providerRankScore; }
    public void providerRankScore(double value) { providerRankScore = clamp(value); }
    public double freshnessScore() { return freshnessScore; }
    public void freshnessScore(double value) { freshnessScore = clamp(value); }
    public double exposurePenalty() { return exposurePenalty; }
    public void exposurePenalty(double value) { exposurePenalty = clamp(value); }
    public double finalScore() { return finalScore; }
    public void finalScore(double value) { finalScore = Math.max(0.0, value); }
}
