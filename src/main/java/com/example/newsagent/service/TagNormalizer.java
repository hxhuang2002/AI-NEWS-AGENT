package com.example.newsagent.service;

import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@Component
public class TagNormalizer {
    private static final Map<String, String> CANONICAL_ALIASES = buildAliases();

    public String normalize(String rawTag) {
        if (rawTag == null) return "";
        String cleaned = Normalizer.normalize(rawTag, Normalizer.Form.NFKC)
                .replaceAll("^[\\s'\"“”‘’《》【】]+|[\\s'\"“”‘’《》【】]+$", "")
                .replaceAll("\\s+", " ")
                .trim();
        if (cleaned.isBlank()) return "";
        return CANONICAL_ALIASES.getOrDefault(key(cleaned), cleaned);
    }

    public boolean isKnownTag(String rawTag) {
        return rawTag != null && CANONICAL_ALIASES.containsKey(key(rawTag));
    }

    private static Map<String, String> buildAliases() {
        Map<String, String> aliases = new LinkedHashMap<>();
        canonical(aliases, "AI Agent", "AI智能体", "AI 智能体", "人工智能Agent", "Agent智能体", "智能体", "智能代理", "Agent");
        canonical(aliases, "生成式AI", "生成式人工智能", "生成式 AI", "AIGC");
        canonical(aliases, "大模型", "大型语言模型", "语言大模型", "LLM");
        canonical(aliases, "iPhone", "苹果手机", "iPhone手机", "苹果iPhone");
        canonical(aliases, "芯片", "半导体芯片", "半导体", "处理器芯片");
        canonical(aliases, "GPU芯片", "GPU", "图形处理器", "GPU 芯片");
        canonical(aliases, "自动驾驶", "无人驾驶", "智能驾驶");
        canonical(aliases, "智能手机", "智能终端手机", "手机产业");
        canonical(aliases, "跨境电商", "跨境电子商务", "跨境电商平台");
        canonical(aliases, "品牌出海", "出海品牌", "品牌全球化", "中国品牌出海");
        canonical(aliases, "睡眠健康", "睡眠管理", "睡眠问题", "失眠健康");
        canonical(aliases, "心血管", "心血管健康", "心脏健康");
        canonical(aliases, "心理健康", "心理卫生", "情绪健康");
        canonical(aliases, "慢病管理", "慢性病管理", "慢病健康管理");
        canonical(aliases, "营养健康", "饮食健康", "膳食营养");
        canonical(aliases, "运动健康", "运动健身", "体育锻炼");
        canonical(aliases, "器官健康", "脏器健康", "器官保健");
        canonical(aliases, "黄金价格", "黄金", "金价", "黄金行情");
        canonical(aliases, "降息预期", "利率下调预期", "降息预测");
        canonical(aliases, "股票市场", "股市", "股票行情", "证券市场");
        canonical(aliases, "资产配置", "投资组合配置", "家庭资产配置");
        canonical(aliases, "房地产", "房地产市场", "楼市");
        canonical(aliases, "汇率", "外汇汇率", "货币汇率");
        canonical(aliases, "高校就业", "大学生就业", "高校毕业生就业", "大学毕业生就业");
        canonical(aliases, "教育数字化", "数字教育", "智慧教育", "教育信息化");
        canonical(aliases, "职业教育", "职教", "职业技能教育");
        canonical(aliases, "考试招生", "招生考试", "升学考试");
        canonical(aliases, "储能", "能源储存", "新型储能");
        canonical(aliases, "储能电池", "电池储能", "储能电池技术");
        canonical(aliases, "新能源", "清洁能源", "可再生能源", "绿色能源");
        canonical(aliases, "新能源汽车", "新能源车", "电动汽车");
        canonical(aliases, "碳排放", "碳中和", "双碳");
        canonical(aliases, "污染治理", "环境污染治理", "污染防治");
        return Map.copyOf(aliases);
    }

    private static void canonical(Map<String, String> aliases, String canonical, String... variants) {
        aliases.put(key(canonical), canonical);
        for (String variant : variants) aliases.put(key(variant), canonical);
    }

    private static String key(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[\\s_\\-]+", "")
                .trim();
    }
}
