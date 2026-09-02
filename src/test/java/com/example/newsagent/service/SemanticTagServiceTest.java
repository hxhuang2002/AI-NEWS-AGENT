package com.example.newsagent.service;

import com.example.newsagent.client.LlmClient;
import com.example.newsagent.client.demo.DemoLlmClient;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.assertj.core.api.Assertions.assertThat;

class SemanticTagServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<SemanticTagService> services = new ArrayList<>();

    @AfterEach
    void shutdownExecutors() {
        services.forEach(SemanticTagService::shutdownExecutor);
    }

    @Test
    void primaryUsesStableRequestIdsAndAcceptsCanonicalTags() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> respond(prompt,
                List.of("AI智能体", "睡眠管理"), List.of(0.94, 0.91)));
        SemanticTagService service = service(llm);

        List<SemanticTagService.TagResult> results = service.generateTags(List.of(
                news("企业将智能体接入客服工作流", "系统能够调用业务工具。", "科技", "batch-1"),
                news("规律作息改善睡眠质量", "健康研究关注失眠人群。", "健康", "batch-2")));

        assertThat(llm.calls()).isEqualTo(1);
        assertThat(llm.lastPrompt()).contains("requestId", "description", "broadCategory", "dataOnly");
        assertThat(results).extracting(SemanticTagService.TagResult::semanticTag)
                .containsExactly("AI Agent", "睡眠健康");
        assertThat(results).extracting(SemanticTagService.TagResult::source).containsOnly("CANONICAL");
        assertThat(results).extracting(SemanticTagService.TagResult::stage).containsOnly("PRIMARY");
    }

    @Test
    void splitsLargeInputIntoConfiguredBoundedBatches() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> respondAll(prompt, "AI Agent", 0.93));
        SemanticTagService service = service(llm);
        List<NewsItemDto> news = java.util.stream.IntStream.range(0, 21)
                .mapToObj(index -> news("智能体进入企业工作流", "企业部署AI系统。", "科技", "limit-" + index))
                .toList();

        assertThat(service.generateTags(news)).hasSize(21)
                .extracting(SemanticTagService.TagResult::semanticTag).containsOnly("AI Agent");
        assertThat(llm.calls()).isEqualTo(2);
    }

    @Test
    void validatedOpenTagIsAcceptedWithoutBeingInCanonicalRegistry() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> respondAll(prompt, "低空经济", 0.88));
        SemanticTagService.TagResult result = service(llm).generateTags(List.of(news(
                "低空经济带动通航产业投资", "多地公布相关产业规划。", "财经", "open-tag"))).get(0);

        assertThat(result.semanticTag()).isEqualTo("低空经济");
        assertThat(result.source()).isEqualTo("LLM_VALIDATED");
        assertThat(result.normalized()).isFalse();
    }

    @Test
    void mediumConfidenceTagIsAcceptedAndCounted() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> respondAll(prompt, "AI Agent", 0.63));
        SemanticTagService.TaggingOutcome outcome = service(llm).generateTagsWithMetrics(List.of(news(
                "智能体进入企业工作流", "企业部署AI系统。", "科技", "medium")));

        assertThat(outcome.results()).singleElement().extracting(SemanticTagService.TagResult::semanticTag)
                .isEqualTo("AI Agent");
        assertThat(outcome.mediumConfidenceAccepted()).isEqualTo(1);
        assertThat(outcome.repairSuccess()).isZero();
    }

    @Test
    void rejectedPrimaryRunsOneRepairPass() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> system.contains("_PRIMARY")
                ? respondAll(prompt, "重磅", 0.99)
                : respondAll(prompt, "芯片", 0.86));
        SemanticTagService.TaggingOutcome outcome = service(llm).generateTagsWithMetrics(List.of(news(
                "芯片产业进入新阶段", "半导体制造企业改进处理器工艺。", "科技", "repair")));

        assertThat(llm.calls()).isEqualTo(2);
        assertThat(outcome.results()).singleElement().satisfies(result -> {
            assertThat(result.semanticTag()).isEqualTo("芯片");
            assertThat(result.stage()).isEqualTo("REPAIR");
        });
        assertThat(outcome.validatorRejected()).isEqualTo(1);
        assertThat(outcome.repairSuccess()).isEqualTo(1);
    }

    @Test
    void rankingNoiseIsRejectedAndRepairCanSelectARealEntity() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> system.contains("_PRIMARY")
                ? respondAll(prompt, "TOP10", 0.99)
                : respondAll(prompt, "腾讯", 0.88));
        SemanticTagService.TaggingOutcome outcome = service(llm).generateTagsWithMetrics(List.of(news(
                "财经TOP10｜腾讯一季度净利润下降", "腾讯公布季度财务数据。", "财经", "ranking-noise")));

        assertThat(outcome.results()).singleElement().satisfies(result -> {
            assertThat(result.semanticTag()).isEqualTo("腾讯");
            assertThat(result.stage()).isEqualTo("REPAIR");
        });
        assertThat(outcome.validatorRejected()).isEqualTo(1);
    }

    @Test
    void cachedOrLocalRankingTokensCannotLeakIntoFastTagResolution() {
        SemanticTagService service = service(new RecordingLlmClient((system, prompt) -> ""));

        String resolved = service.resolveSemanticTag(
                "财经TOP10｜多条互不相关的财经消息",
                "NO.1栏目汇总了多个不同主题。", "", "财经", "TOP10");

        assertThat(resolved).isEmpty();
    }

    @Test
    void fastResolutionRecognizesCrossBorderEcommerceWithoutChangingProviderCategory() {
        SemanticTagService service = service(new RecordingLlmClient((system, prompt) -> ""));

        String resolved = service.resolveSemanticTag(
                "跨境电商下半场要让中国品牌在世界立起来",
                "企业通过跨境电子商务拓展海外市场。", "", "科技", "");

        assertThat(resolved).isEqualTo("跨境电商");
    }

    @Test
    void partialAndMalformedPrimaryItemsDoNotDiscardValidResults() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> {
            if (system.contains("_REPAIR")) return respondAll(prompt, "睡眠健康", 0.84);
            try {
                JsonNode request = mapper.readTree(prompt);
                String firstId = request.path("items").path(0).path("requestId").asText();
                return "{\"items\":[{\"requestId\":\"" + firstId
                        + "\",\"semanticTag\":\"AI Agent\",\"confidence\":0.93},"
                        + "{\"requestId\":42,\"semanticTag\":[],\"confidence\":\"bad\"}]}";
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        SemanticTagService.TaggingOutcome outcome = service(llm).generateTagsWithMetrics(List.of(
                news("智能体进入企业工作流", "AI系统调用业务工具。", "科技", "partial-1"),
                news("睡眠质量影响日常健康", "规律作息有助改善失眠。", "健康", "partial-2")));

        assertThat(outcome.results()).extracting(SemanticTagService.TagResult::semanticTag)
                .containsExactly("AI Agent", "睡眠健康");
        assertThat(outcome.primarySuccess()).isEqualTo(1);
        assertThat(outcome.repairSuccess()).isEqualTo(1);
    }

    @Test
    void repairFailureFallsBackLocallyAndAllFailureCanRemainEmpty() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> "not-json");
        SemanticTagService.TaggingOutcome fallback = service(llm).generateTagsWithMetrics(List.of(news(
                "芯片厂商优化新处理器", "半导体制造工艺继续升级。", "科技", "fallback")));
        SemanticTagService.TaggingOutcome empty = service(new RecordingLlmClient((system, prompt) -> "not-json"))
                .generateTagsWithMetrics(List.of(news(
                        "专项成果正式公布", "公开信息没有提供稳定主题。", "科技", "empty")));

        assertThat(fallback.results()).singleElement().satisfies(result -> {
            assertThat(result.semanticTag()).isEqualTo("芯片");
            assertThat(result.source()).isEqualTo("LOCAL_FALLBACK");
        });
        assertThat(fallback.llmFailures()).isEqualTo(2);
        assertThat(empty.results()).singleElement().extracting(SemanticTagService.TagResult::semanticTag).isEqualTo("");
        assertThat(empty.missing()).isEqualTo(1);
    }

    @Test
    void lowQualityAmountDateAndCrossCategoryTagsNeverLeakThrough() {
        List<String> invalidTags = List.of("1350元", "2026年8月", "AI Agent");
        List<NewsItemDto> items = List.of(
                news("产品售价调整1350元", "价格信息受到关注。", "财经", "amount"),
                news("2026年8月公布新进展", "目前没有可靠的具体主题。", "科技", "date"),
                news("健康生活方式受到关注", "研究讨论日常健康管理。", "健康", "conflict"));
        for (int i = 0; i < items.size(); i++) {
            String tag = invalidTags.get(i);
            var result = service(new RecordingLlmClient((system, prompt) -> respondAll(prompt, tag, 0.99)))
                    .generateTags(List.of(items.get(i))).get(0);
            assertThat(result.semanticTag()).isNotEqualTo(tag);
        }
    }

    @Test
    void representativeCoverageRisesFromPrimaryPlusLocalFiftyPercentToEightySevenPointFivePercent() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> {
            try {
                JsonNode request = mapper.readTree(prompt);
                var response = mapper.createObjectNode();
                var output = response.putArray("items");
                for (JsonNode item : request.path("items")) {
                    String title = item.path("title").asText();
                    String tag = "";
                    double confidence = 0.2;
                    if (system.contains("_PRIMARY")) {
                        if (title.contains("智能体")) tag = "AI Agent";
                        else if (title.contains("芯片")) tag = "芯片";
                        else if (title.contains("睡眠")) tag = "睡眠健康";
                    } else {
                        if (title.contains("可信计算")) tag = "可信计算";
                        else if (title.contains("联邦学习")) tag = "联邦学习";
                        else if (title.contains("数字孪生")) tag = "数字孪生";
                    }
                    if (!tag.isBlank()) confidence = 0.86;
                    output.addObject().put("requestId", item.path("requestId").asText())
                            .put("semanticTag", tag).put("confidence", confidence);
                }
                return response.toString();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        List<NewsItemDto> sample = List.of(
                news("智能体进入企业工作流", "AI系统调用工具。", "科技", "coverage-1"),
                news("芯片制造工艺升级", "半导体产业进展。", "科技", "coverage-2"),
                news("睡眠研究提出新建议", "规律作息有助健康。", "健康", "coverage-3"),
                news("可信计算生态加速落地", "相关方案进入应用阶段。", "科技", "coverage-4"),
                news("联邦学习用于数据协作", "多方开展联合研究。", "科技", "coverage-5"),
                news("数字孪生赋能工业生产", "工厂开展试点应用。", "科技", "coverage-6"),
                news("iPhone供应链迎来调整", "苹果手机零部件需求变化。", "科技", "coverage-7"),
                news("专项成果正式公布", "公开信息没有稳定主题。", "科技", "coverage-8"));

        SemanticTagService.TaggingOutcome outcome = service(llm).generateTagsWithMetrics(sample);
        int baselineCovered = outcome.primarySuccess() + outcome.localFallbackSuccess();
        int finalCovered = sample.size() - outcome.missing();

        assertThat(baselineCovered * 100.0 / sample.size()).isEqualTo(50.0);
        assertThat(finalCovered * 100.0 / sample.size()).isEqualTo(87.5);
        assertThat(outcome.primarySuccess()).isEqualTo(3);
        assertThat(outcome.repairSuccess()).isEqualTo(3);
        assertThat(outcome.localFallbackSuccess()).isEqualTo(1);
        assertThat(outcome.missing()).isEqualTo(1);
    }

    @Test
    void timeoutDoesNotBreakTheNewsResultAndUsesLocalFallback() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> {
            try {
                Thread.sleep(1_500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return respondAll(prompt, "芯片", 0.9);
        });
        SemanticTagService service = service(llm);

        SemanticTagService.TaggingOutcome outcome = service.generateTagsWithMetrics(List.of(news(
                "芯片厂商优化新处理器", "半导体制造工艺继续升级。", "科技", "timeout")));

        assertThat(outcome.results()).singleElement().extracting(SemanticTagService.TagResult::semanticTag)
                .isEqualTo("芯片");
        assertThat(outcome.localFallbackSuccess()).isEqualTo(1);
        assertThat(outcome.llmFailures()).isEqualTo(2);
    }

    @Test
    void emptyResultIsNotPermanentlyCachedAndCanBeRetried() {
        AtomicInteger phaseCalls = new AtomicInteger();
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> phaseCalls.incrementAndGet() <= 2
                ? respondAll(prompt, "", 0.2)
                : respondAll(prompt, "低空经济", 0.88));
        SemanticTagService service = service(llm);
        NewsItemDto item = news("低空经济带动通航产业投资", "多地公布相关产业规划。", "财经", "retry-empty");

        assertThat(service.generateTags(List.of(item))).singleElement()
                .extracting(SemanticTagService.TagResult::semanticTag).isEqualTo("");
        assertThat(service.generateTags(List.of(item))).singleElement()
                .extracting(SemanticTagService.TagResult::semanticTag).isEqualTo("低空经济");
        assertThat(llm.calls()).isEqualTo(3);
    }

    @Test
    void recentSuccessfulResultIsShortTermDeduplicated() {
        RecordingLlmClient llm = new RecordingLlmClient((system, prompt) -> respondAll(prompt, "AI Agent", 0.93));
        SemanticTagService service = service(llm);
        NewsItemDto item = news("智能体进入企业工作流", "企业部署AI系统。", "科技", "dedupe");

        assertThat(service.generateTags(List.of(item)).get(0).semanticTag()).isEqualTo("AI Agent");
        assertThat(service.generateTags(List.of(item)).get(0).semanticTag()).isEqualTo("AI Agent");
        assertThat(llm.calls()).isEqualTo(1);
    }

    @Test
    void demoClientImplementsRequestIdProtocolForPrimaryAndRepair() {
        SemanticTagService service = service(new DemoLlmClient(mapper));
        List<SemanticTagService.TagResult> results = service.generateTags(List.of(
                news("开源智能体进入企业工作流", "Agent可以调用业务工具。", "科技", "demo-1"),
                news("规律睡眠改善健康", "稳定作息有助减少失眠。", "健康", "demo-2")));

        assertThat(results).extracting(SemanticTagService.TagResult::semanticTag)
                .containsExactly("AI Agent", "睡眠健康");
        assertThat(results).extracting(SemanticTagService.TagResult::stage).containsOnly("PRIMARY");
    }

    private SemanticTagService service(LlmClient llm) {
        AppProperties properties = new AppProperties();
        properties.getTagging().setBatchSize(20);
        properties.getTagging().setMinConfidence(0.55);
        properties.getTagging().setHighConfidence(0.82);
        properties.getTagging().setTimeoutMillis(1_000);
        TagNormalizer normalizer = new TagNormalizer();
        SemanticTagService service = new SemanticTagService(llm, mapper, properties,
                normalizer, new TagValidator(normalizer));
        services.add(service);
        return service;
    }

    private String respondAll(String prompt, String tag, double confidence) {
        try {
            JsonNode request = mapper.readTree(prompt);
            var response = mapper.createObjectNode();
            var items = response.putArray("items");
            for (JsonNode item : request.path("items")) {
                items.addObject().put("requestId", item.path("requestId").asText())
                        .put("semanticTag", tag).put("confidence", confidence);
            }
            return response.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String respond(String prompt, List<String> tags, List<Double> confidences) {
        try {
            JsonNode request = mapper.readTree(prompt);
            var response = mapper.createObjectNode();
            var items = response.putArray("items");
            for (int i = 0; i < request.path("items").size(); i++) {
                items.addObject().put("requestId", request.path("items").path(i).path("requestId").asText())
                        .put("semanticTag", tags.get(i)).put("confidence", confidences.get(i));
            }
            return response.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private NewsItemDto news(String title, String description, String category, String id) {
        return new NewsItemDto(title, description, "", category, "", "demo://tag-test/" + id,
                "测试来源", LocalDateTime.now(), ArticleContentService.REMOTE_DESCRIPTION_SOURCE);
    }

    private static class RecordingLlmClient implements LlmClient {
        private final BiFunction<String, String, String> response;
        private final AtomicInteger calls = new AtomicInteger();
        private volatile String lastPrompt = "";

        private RecordingLlmClient(BiFunction<String, String, String> response) { this.response = response; }

        @Override
        public ChatResponse chat(List<ChatMessage> messages, JsonNode toolDefinitions) {
            return new ChatResponse("", List.of());
        }

        @Override
        public String complete(String systemPrompt, String userPrompt) {
            calls.incrementAndGet();
            lastPrompt = userPrompt;
            return response.apply(systemPrompt, userPrompt);
        }

        int calls() { return calls.get(); }
        String lastPrompt() { return lastPrompt; }
    }
}
