package com.example.newsagent.service;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class TagValidator {
    public static final int MAX_TAG_LENGTH = 24;

    private static final Set<String> BROAD_CATEGORIES = Set.of("科技", "健康", "财经", "教育", "环保");
    private static final Set<String> NEWS_FALLBACK_FORMS = Set.of(
            "新闻", "资讯", "热点", "要闻", "消息", "动态", "行业动态", "市场动态", "最新消息", "其他", "全部"
    );
    private static final Set<String> RHETORICAL_OR_GRAMMATICAL_TERMS = Set.of(
            "最新", "重磅", "突然", "疯狂", "揭秘", "关注", "重要", "火热", "爆发", "震撼",
            "全面", "全新", "巨大", "明显", "持续", "加速", "推进", "发布", "公布", "回应"
    );
    private static final Map<String, List<String>> DOMAIN_TERMS = Map.of(
            "科技", List.of("ai", "agent", "智能", "模型", "算法", "软件", "平台", "系统", "芯片", "半导体", "gpu",
                    "手机", "iphone", "机器人", "自动驾驶", "网络", "数据", "云计算", "量子", "互联网", "数字技术"),
            "健康", List.of("健康", "睡眠", "心血管", "心脏", "血压", "慢病", "疾病", "医疗", "医院", "药", "营养",
                    "运动", "心理", "器官", "肝", "肾", "肺", "免疫", "诊疗"),
            "财经", List.of("财经", "金融", "经济", "黄金", "金价", "利率", "降息", "股票", "股市", "基金", "投资",
                    "资产", "银行", "信贷", "保险", "汇率", "外汇", "房地产", "楼市", "消费市场"),
            "教育", List.of("教育", "高校", "大学", "学生", "教师", "课堂", "教学", "考试", "招生", "就业", "课程",
                    "职业院校", "研究生", "高考", "数字教育"),
            "环保", List.of("环保", "环境", "生态", "污染", "碳", "新能源", "清洁能源", "可再生能源", "储能", "电池",
                    "光伏", "风电", "回收", "垃圾分类", "电动汽车")
    );
    private static final Pattern NUMERIC_ONLY = Pattern.compile("^[\\d.,%％￥¥$€年月日号时分秒\\-/]+$");
    /** 榜单序号、栏目名和编辑包装词不是可复用的用户兴趣主题。 */
    private static final Pattern EDITORIAL_RANKING_NOISE = Pattern.compile(
            "(?iu)^(?:[\\p{IsHan}]{0,8})?(?:top\\s*\\d{1,3}|no\\.?\\s*\\d{1,3}|"
                    + "第\\s*\\d{1,3}\\s*(?:条|期|名)|前\\s*\\d{1,3}|热搜(?:榜)?|排行榜|榜单|"
                    + "今日(?:要闻|看点|热榜)|每日(?:要闻|速览|一览)|本周(?:要闻|盘点)|一周盘点|"
                    + "早间快讯|晚间快讯|新闻早知道)(?:[\\p{IsHan}]{0,6})?$");
    private static final Pattern STABLE_TOPIC_SHAPE = Pattern.compile(
            ".*(?:技术|平台|系统|产品|芯片|手机|汽车|机器人|健康|疾病|医疗|管理|价格|利率|投资|市场|教育|就业|考试|能源|储能|电池|环保|污染|政策|公司|集团|大学|研究院|实验室)$",
            Pattern.CASE_INSENSITIVE);

    private final TagNormalizer normalizer;

    public TagValidator(TagNormalizer normalizer) {
        this.normalizer = normalizer;
    }

    public Validation validate(String rawTag, String broadCategory, String title, String description,
                               double confidence, double minConfidence) {
        String tag = normalizer.normalize(rawTag);
        String reason = rejectionReason(tag, broadCategory, title, description, confidence, minConfidence);
        return new Validation(reason == null, reason == null ? tag : "", confidence, reason == null ? "ACCEPTED" : reason);
    }

    public boolean isValid(String tag, String broadCategory, String title, String description) {
        return validate(tag, broadCategory, title, description, 1.0, 0.0).valid();
    }

    public boolean isLowQuality(String rawTag, String broadCategory, String title) {
        String tag = normalizer.normalize(rawTag);
        return structuralRejection(tag, broadCategory, title) != null;
    }

    public boolean isCategoryCompatible(String broadCategory, String tag, String title, String description) {
        String category = broadCategory == null ? "" : broadCategory.trim();
        if (!BROAD_CATEGORIES.contains(category)) return false;
        String normalizedTag = normalizeText(tag);
        boolean ownMatch = containsAny(normalizedTag, DOMAIN_TERMS.getOrDefault(category, List.of()));
        boolean foreignMatch = DOMAIN_TERMS.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(category))
                .anyMatch(entry -> containsAny(normalizedTag, entry.getValue()));
        if (ownMatch) return true;
        if (foreignMatch) return false;

        String context = normalizeText((title == null ? "" : title) + " " + (description == null ? "" : description));
        if (!context.contains(normalizedTag) || normalizedTag.isBlank()) return false;
        if (STABLE_TOPIC_SHAPE.matcher(tag).matches()) return true;
        if (looksLikeNamedEntity(tag)) return true;
        return isOpenTopicShape(tag) && !isQuotedOnly(title, tag);
    }

    private String rejectionReason(String tag, String broadCategory, String title, String description,
                                   double confidence, double minConfidence) {
        if (!Double.isFinite(confidence) || confidence < minConfidence || confidence > 1.0) return "LOW_CONFIDENCE";
        String structural = structuralRejection(tag, broadCategory, title);
        if (structural != null) return structural;
        return isCategoryCompatible(broadCategory, tag, title, description) ? null : "CATEGORY_MISMATCH";
    }

    private String structuralRejection(String tag, String broadCategory, String title) {
        if (tag == null || tag.isBlank()) return "EMPTY";
        int length = tag.codePointCount(0, tag.length());
        if (length < 2 || length > MAX_TAG_LENGTH) return "INVALID_LENGTH";
        if (broadCategory != null && tag.equalsIgnoreCase(broadCategory.trim())) return "REPEATS_CATEGORY";
        if (BROAD_CATEGORIES.stream().anyMatch(tag::equalsIgnoreCase)) return "BROAD_CATEGORY";
        if (tag.startsWith("综合") || NEWS_FALLBACK_FORMS.stream().anyMatch(tag::equalsIgnoreCase)
                || tag.matches(".*(?:资讯|早报|日报|要闻|消息|动态)$")) return "GENERIC_NEWS_TERM";
        if (RHETORICAL_OR_GRAMMATICAL_TERMS.stream().anyMatch(tag::equalsIgnoreCase)) return "RHETORICAL_TERM";
        if (NUMERIC_ONLY.matcher(tag).matches() || mostlyDigits(tag)) return "NUMERIC_TAG";
        if (EDITORIAL_RANKING_NOISE.matcher(tag).matches()) return "EDITORIAL_RANKING_NOISE";
        if (hasAbnormalPunctuation(tag)) return "ABNORMAL_PUNCTUATION";
        if (isTitleEquivalent(tag, title)) return "TITLE_COPY";
        if (length > 12 && (tag.contains("的") || tag.matches(".*(?:表示|认为|宣布|引发|推动|导致|成为).*"))) {
            return "SENTENCE_LIKE";
        }
        return null;
    }

    private boolean mostlyDigits(String value) {
        long digits = value.codePoints().filter(Character::isDigit).count();
        return digits > 0 && digits * 2 >= value.codePointCount(0, value.length());
    }

    private boolean hasAbnormalPunctuation(String value) {
        return value.codePoints().anyMatch(codePoint -> {
            int type = Character.getType(codePoint);
            boolean punctuation = type == Character.CONNECTOR_PUNCTUATION
                    || type == Character.DASH_PUNCTUATION
                    || type == Character.START_PUNCTUATION
                    || type == Character.END_PUNCTUATION
                    || type == Character.INITIAL_QUOTE_PUNCTUATION
                    || type == Character.FINAL_QUOTE_PUNCTUATION
                    || type == Character.OTHER_PUNCTUATION;
            return punctuation && codePoint != '+' && codePoint != '#' && codePoint != '.' && codePoint != '-';
        });
    }

    private boolean isTitleEquivalent(String tag, String title) {
        String normalizedTag = comparisonText(tag);
        String normalizedTitle = comparisonText(title);
        if (normalizedTag.isBlank() || normalizedTitle.isBlank()) return false;
        if (normalizedTag.equals(normalizedTitle)) return true;
        return normalizedTitle.contains(normalizedTag)
                && normalizedTag.length() >= 8
                && normalizedTag.length() * 10 >= normalizedTitle.length() * 7;
    }

    private boolean looksLikeNamedEntity(String tag) {
        boolean hasAsciiLetter = tag.chars().anyMatch(ch -> ch < 128 && Character.isLetter(ch));
        boolean hasUpper = tag.chars().anyMatch(Character::isUpperCase);
        boolean hasDigit = tag.chars().anyMatch(Character::isDigit);
        return hasAsciiLetter && (hasUpper || hasDigit) && tag.length() <= 18;
    }

    private boolean isOpenTopicShape(String tag) {
        int length = tag.codePointCount(0, tag.length());
        if (length < 2 || length > 12) return false;
        if (!tag.matches("[\\p{IsHan}A-Za-z0-9+#.\\- ]+")) return false;
        if (tag.matches(".*[的地得着了过].*") || tag.matches(".*(?:不可|如何|为何|怎么|已经|正在|将要|是否).*")) return false;
        return !tag.matches(".*(?:表示|认为|宣布|引发|推动|导致|成为|迎来|受到|开始|继续|加速|提升)$");
    }

    private boolean isQuotedOnly(String title, String tag) {
        if (title == null || title.isBlank() || tag == null || tag.isBlank()) return false;
        return title.contains("“" + tag + "”") || title.contains("‘" + tag + "’")
                || title.contains("\"" + tag + "\"") || title.contains("《" + tag + "》");
    }

    private boolean containsAny(String text, List<String> terms) {
        return terms.stream().map(this::normalizeText).anyMatch(term -> !term.isBlank() && text.contains(term));
    }

    private String comparisonText(String value) {
        return normalizeText(value).replaceAll("[\\s\\p{Punct}，。！？；：、｜]+", "");
    }

    private String normalizeText(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    public record Validation(boolean valid, String normalizedTag, double confidence, String reason) { }
}
