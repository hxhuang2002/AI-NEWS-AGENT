package com.example.newsagent.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TagValidatorTest {
    private final TagNormalizer normalizer = new TagNormalizer();
    private final TagValidator validator = new TagValidator(normalizer);

    @Test
    void normalizesCommonSynonymsToCanonicalNames() {
        assertThat(List.of("AI智能体", "人工智能Agent", "Agent智能体", "智能体"))
                .allSatisfy(alias -> assertThat(normalizer.normalize(alias)).isEqualTo("AI Agent"));
        assertThat(normalizer.normalize("金价")).isEqualTo("黄金价格");
        assertThat(normalizer.normalize("数字教育")).isEqualTo("教育数字化");
        assertThat(normalizer.normalize("跨境电子商务")).isEqualTo("跨境电商");
        assertThat(normalizer.normalize("中国品牌出海")).isEqualTo("品牌出海");
    }

    @Test
    void rejectsWholeClassesOfLowQualityTags() {
        assertThat(List.of("最新", "突然", "发布", "行业动态", "综合科技", "2026年8月", "1350元",
                        "TOP10", "财经TOP10", "NO.1", "今日热榜", "一周盘点"))
                .allSatisfy(tag -> assertThat(validator.isLowQuality(tag, "科技", "普通新闻标题")).isTrue());
    }

    @Test
    void rejectsTitleCopyAndAbnormalSentencePunctuation() {
        assertThat(validator.isValid("黄金价格持续上涨引发市场关注", "财经",
                "黄金价格持续上涨引发市场关注", "贵金属行情波动。"))
                .isFalse();
        assertThat(validator.isValid("黄金价格；市场上涨", "财经",
                "黄金价格上涨", "贵金属行情波动。"))
                .isFalse();
    }

    @Test
    void categoryCompatibilityRejectsObviousCrossDomainOutput() {
        assertThat(validator.isCategoryCompatible("健康", "AI Agent",
                "健康生活方式受到关注", "研究讨论日常健康管理。"))
                .isFalse();
        assertThat(validator.isCategoryCompatible("科技", "AI Agent",
                "智能体进入工作流", "企业部署AI系统。"))
                .isTrue();
    }

    @Test
    void confidenceThresholdCannotBeBypassedByAValidLookingTag() {
        assertThat(validator.validate("AI Agent", "科技", "智能体进入工作流", "企业部署AI系统。",
                0.51, 0.72).valid()).isFalse();
        assertThat(validator.validate("AI Agent", "科技", "智能体进入工作流", "企业部署AI系统。",
                0.91, 0.72).valid()).isTrue();
    }

    @Test
    void acceptsStableOpenTopicsButStillRejectsQuotedSlogans() {
        assertThat(validator.isCategoryCompatible("财经", "低空经济",
                "低空经济带动通航产业投资", "多地公布相关产业规划。"))
                .isTrue();
        assertThat(validator.isCategoryCompatible("健康", "会呼吸的未来",
                "“会呼吸的未来”成为活动口号", "主办方公布健康主题活动。"))
                .isFalse();
    }
}
