package com.example.newsagent.client.demo;

import com.example.newsagent.client.LlmClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
@Profile("!real")
public class DemoLlmClient implements LlmClient {

    private final ObjectMapper mapper;

    public DemoLlmClient(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public ChatResponse chat(List<ChatMessage> messages, JsonNode toolDefinitions) {
        if (hasTool(toolDefinitions, "ReadFeedContext")) return feedAgentChat(messages);
        List<ChatMessage> tools = messages.stream().filter(m -> "tool".equals(m.role())).toList();
        if (tools.isEmpty()) return call("ReadUserHistory", JsonNodeFactory.instance.objectNode());

        ChatMessage last = tools.get(tools.size() - 1);
        JsonNode observation = parse(last.content());
        if ("ReadUserHistory".equals(last.toolName())) {
            return call("RecallNewsCandidates", JsonNodeFactory.instance.objectNode());
        }
        if ("RecallNewsCandidates".equals(last.toolName())) {
            if (!"success".equalsIgnoreCase(observation.path("status").asText())
                    || observation.path("candidates").isEmpty()) {
                return new ChatResponse(finalText(messages, "未推荐", "无", "多路召回没有找到可用候选"), List.of());
            }
            JsonNode history = findTool(messages, "ReadUserHistory");
            if (history.path("hasHistory").asBoolean(false)) {
                String query = observation.path("recentInterests").path(0).asText(
                        observation.path("candidates").path(0).path("semanticTag").asText("人工智能"));
                return call("SearchMemory", JsonNodeFactory.instance.objectNode().put("query", query).put("topK", 3));
            }
            return sendFirstCandidate(observation);
        }
        if ("SearchMemory".equals(last.toolName())) {
            return sendFirstCandidate(findTool(messages, "RecallNewsCandidates"));
        }
        if ("SearchNews".equals(last.toolName())) {
            if (!"success".equalsIgnoreCase(observation.path("status").asText())) {
                return new ChatResponse(finalText(messages, "未推荐", "无", "未找到合适的真实新闻候选"), List.of());
            }
            JsonNode news = observation.path("news");
            ObjectNode args = JsonNodeFactory.instance.objectNode()
                    .put("candidateId", news.path("candidateId").asText());
            return call("SendNotification", args);
        }
        if ("SendNotification".equals(last.toolName())) {
            String status = observation.path("status").asText();
            String result = "success".equals(status) ? "推荐成功" : "blocked".equals(status) ? "通知被阻止" : "未推荐";
            JsonNode recall = findTool(messages, "RecallNewsCandidates");
            String title = recall.path("candidates").path(0).path("title").asText(
                    findTool(messages, "SearchNews").path("news").path("title").asText("无"));
            return new ChatResponse(finalText(messages, result, title, observation.path("message").asText("流程完成")), List.of());
        }
        return new ChatResponse(finalText(messages, "未推荐", "无", "演示流程已安全停止"), List.of());
    }

    private ChatResponse feedAgentChat(List<ChatMessage> messages) {
        List<ChatMessage> tools = messages.stream().filter(m -> "tool".equals(m.role())).toList();
        if (tools.isEmpty()) return call("ReadFeedContext", JsonNodeFactory.instance.objectNode());
        ChatMessage last = tools.get(tools.size() - 1);
        if ("ReadFeedContext".equals(last.toolName())) {
            JsonNode context = parse(last.content());
            boolean hasInterest = context.path("recentInterests").isArray()
                    && !context.path("recentInterests").isEmpty();
            String strategy = hasInterest ? "INTEREST_FOCUSED" : "FRESHNESS_FOCUSED";
            ObjectNode args = JsonNodeFactory.instance.objectNode().put("strategy", strategy);
            var channels = args.putArray("focusChannels");
            if (hasInterest) channels.add("RECENT_INTEREST").add("SEMANTIC");
            else channels.add("HOT_FRESH").add("EXPLORATION");
            return call("InspectFeedCandidates", args);
        }
        if ("InspectFeedCandidates".equals(last.toolName())) {
            JsonNode inspection = parse(last.content());
            JsonNode feedContext = findTool(messages, "ReadFeedContext");
            int headSize = Math.max(1, feedContext.path("headSize").asInt(6));
            ObjectNode args = JsonNodeFactory.instance.objectNode()
                    .put("strategy", inspection.path("strategy").asText("BALANCED"))
                    .put("reason", "演示Agent根据用户兴趣、召回通道和多样性选择真实候选");
            var ids = args.putArray("candidateIds");
            int count = 0;
            for (JsonNode candidate : inspection.path("candidates")) {
                if (count++ >= headSize) break;
                ids.add(candidate.path("candidateId").asText());
            }
            return call("FinalizeFeed", args);
        }
        return new ChatResponse("Feed Agent演示决策完成", List.of());
    }

    private boolean hasTool(JsonNode definitions, String name) {
        if (definitions == null || !definitions.isArray()) return false;
        for (JsonNode definition : definitions) {
            if (name.equals(definition.path("function").path("name").asText())) return true;
        }
        return false;
    }

    private ChatResponse call(String name, JsonNode arguments) {
        return new ChatResponse(null, List.of(new ToolCall("demo-" + UUID.randomUUID(), name, arguments)));
    }

    private ChatResponse sendFirstCandidate(JsonNode recall) {
        String candidateId = recall.path("candidates").path(0).path("candidateId").asText("");
        if (candidateId.isBlank()) return new ChatResponse("【推荐结果】未推荐\n【推荐新闻】无\n【推荐理由】候选集合为空", List.of());
        return call("SendNotification", JsonNodeFactory.instance.objectNode().put("candidateId", candidateId));
    }

    private JsonNode parse(String value) {
        try { return mapper.readTree(value); }
        catch (Exception ignored) { return JsonNodeFactory.instance.objectNode(); }
    }

    private JsonNode findTool(List<ChatMessage> messages, String toolName) {
        return messages.stream().filter(m -> "tool".equals(m.role()) && toolName.equals(m.toolName()))
                .reduce((a, b) -> b).map(m -> parse(m.content())).orElse(JsonNodeFactory.instance.objectNode());
    }

    private String finalText(List<ChatMessage> messages, String result, String title, String reason) {
        JsonNode history = findTool(messages, "ReadUserHistory");
        JsonNode memory = findTool(messages, "SearchMemory");
        JsonNode recall = findTool(messages, "RecallNewsCandidates");
        String topic = recall.path("candidates").path(0).path("semanticTag").asText(
                findTool(messages, "SearchNews").path("news").path("semanticTag").asText("热点资讯"));
        String recent = history.path("recent").isArray() && !history.path("recent").isEmpty()
                ? history.path("recent").path(0).path("title").asText("最近阅读") : "暂无历史，使用演示主题";
        String longTerm = "success".equals(memory.path("status").asText())
                ? memory.path("results").path(0).path("articleTitle").asText("已找到相关长期记忆")
                : "未发现足够相关的长期记忆";
        return "【推荐结果】" + result + "\n" +
                "【推荐新闻】" + title + "\n" +
                "【推荐主题】" + topic + "\n" +
                "【近期兴趣依据】" + recent + "\n" +
                "【长期记忆依据】" + longTerm + "\n" +
                "【推荐理由】" + reason + "；候选内容与当前兴趣匹配。\n" +
                "【负面偏好检查】通过";
    }

    @Override
    public String complete(String systemPrompt, String userPrompt) {
        if (systemPrompt != null && systemPrompt.contains("RAG_LLM_RERANK_V1")) {
            return ragRerankResponse(userPrompt);
        }
        if (systemPrompt != null && systemPrompt.contains("NEWS_SEMANTIC_TAGGING_V2_")) {
            return semanticTagResponse(userPrompt);
        }
        if (systemPrompt != null && systemPrompt.contains("NEWS_EXPLORATION_TOPICS_V1")) {
            return "{\"topics\":[\"网络安全\",\"云计算\",\"机器人\",\"数据中心\"]}";
        }
        String compact = userPrompt == null ? "" : userPrompt.replaceAll("\\s+", " ").trim();
        String evidence = compact.length() > 220 ? compact.substring(compact.length() - 220) : compact;
        if (systemPrompt != null && systemPrompt.contains("立场")) {
            return "1. 现有信息可能高估短期收益，应核验成本与执行条件。\n2. 受影响群体的风险与替代方案仍需补充。\n3. 结论依赖当前证据，不应外推为普遍事实。";
        }
        if (systemPrompt != null && systemPrompt.contains("蝴蝶")) {
            return "【推演】若当前趋势持续，三个月内可能先影响行业投入节奏，再传导到产品价格与普通用户选择；这是基于当前事实文本的情景推断，不是确定预测。";
        }
        if (systemPrompt != null && systemPrompt.contains("长期记忆")) {
            return "当前文章与历史阅读在主题和产业逻辑上存在可解释关联；证据来自检索到的历史 Chunk，而非模型常识。";
        }
        return "根据检索证据可知：" + evidence;
    }

    private String ragRerankResponse(String userPrompt) {
        JsonNode request = parse(userPrompt);
        ObjectNode response = mapper.createObjectNode();
        var items = response.putArray("items");
        for (JsonNode candidate : request.path("candidates")) {
            items.addObject().put("id", candidate.path("id").asText())
                    .put("score", Math.max(0.0, Math.min(1.0,
                            candidate.path("baseScore").asDouble(0.0))));
        }
        return response.toString();
    }

    private String semanticTagResponse(String userPrompt) {
        JsonNode request = parse(userPrompt);
        ObjectNode response = mapper.createObjectNode();
        var items = response.putArray("items");
        for (JsonNode item : request.path("items")) {
            String requestId = item.path("requestId").asText("");
            String category = item.path("broadCategory").asText("");
            String text = (item.path("title").asText("") + " " + item.path("description").asText(""))
                    .toLowerCase(java.util.Locale.ROOT);
            String tag = demoSemanticTag(category, text);
            items.addObject().put("requestId", requestId).put("semanticTag", tag)
                    .put("confidence", tag.isBlank() ? 0.2 : 0.92);
        }
        return response.toString();
    }

    private String demoSemanticTag(String category, String text) {
        if ("科技".equals(category)) {
            if (containsAny(text, "ai agent", "智能体", "agent")) return "AI Agent";
            if (containsAny(text, "iphone", "苹果手机")) return "iPhone";
            if (containsAny(text, "gpu", "图形处理器")) return "GPU芯片";
            if (containsAny(text, "芯片", "半导体", "处理器")) return "芯片";
            if (containsAny(text, "自动驾驶", "无人驾驶", "智能驾驶")) return "自动驾驶";
        }
        if ("健康".equals(category)) {
            if (containsAny(text, "睡眠", "失眠", "作息")) return "睡眠健康";
            if (containsAny(text, "心血管", "心脏", "血压")) return "心血管";
            if (containsAny(text, "营养", "膳食", "饮食")) return "营养健康";
        }
        if ("财经".equals(category)) {
            if (containsAny(text, "黄金", "金价")) return "黄金价格";
            if (containsAny(text, "利率", "降息", "加息")) return "利率";
            if (containsAny(text, "资产配置", "投资组合")) return "资产配置";
        }
        if ("教育".equals(category)) {
            if (containsAny(text, "就业", "毕业生")) return "高校就业";
            if (containsAny(text, "数字教育", "智慧教育", "生成式 ai", "生成式ai")) return "教育数字化";
            if (containsAny(text, "考试", "招生", "高考")) return "考试招生";
        }
        if ("环保".equals(category)) {
            if (containsAny(text, "储能电池", "电池储能")) return "储能电池";
            if (containsAny(text, "储能")) return "储能";
            if (containsAny(text, "光伏", "太阳能")) return "光伏";
            if (containsAny(text, "新能源", "清洁能源", "绿色能源")) return "新能源";
        }
        return "";
    }

    private boolean containsAny(String text, String... terms) {
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }
}
