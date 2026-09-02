package com.example.newsagent.client.real;

import com.example.newsagent.client.NewsProvider;
import com.example.newsagent.client.NewsProviderException;
import com.example.newsagent.config.AppProperties;
import com.example.newsagent.dto.NewsItemDto;
import com.example.newsagent.service.SemanticTagService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.LocalDateTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
@Profile("real")
public class TianApiNewsProvider implements NewsProvider {
    private final AppProperties properties;
    private final ObjectMapper mapper;
    private final SemanticTagService semanticTagService;
    private final RestClient restClient;

    public TianApiNewsProvider(AppProperties properties, ObjectMapper mapper, SemanticTagService semanticTagService) {
        this.properties = properties;
        this.mapper = mapper;
        this.semanticTagService = semanticTagService;
        AppProperties.NewsResilience resilience = properties.getNewsResilience();
        this.restClient = RestClientFactory.create(
                Duration.ofMillis(Math.max(100, resilience.getConnectTimeoutMillis())),
                Duration.ofMillis(Math.max(100, resilience.getReadTimeoutMillis())));
    }

    @Override
    public List<NewsItemDto> search(String keyword, int limit) {
        return search(keyword, limit, 1, false);
    }

    @Override
    public List<NewsItemDto> search(String keyword, int limit, int page, boolean randomize) {
        if (!properties.getNews().isConfigured()) {
            throw new NewsProviderException("天行新闻服务未配置", false);
        }
        try {
            UriComponentsBuilder request = UriComponentsBuilder.fromUriString(properties.getNews().getUrl())
                    .queryParam("key", properties.getNews().getApiKey())
                    .queryParam("num", Math.max(1, Math.min(limit, 20)))
                    .queryParam("form", 1)
                    .queryParam("page", Math.max(1, page));
            if (randomize) request.queryParam("rand", 1);
            String normalizedKeyword = keyword == null ? "" : keyword.trim();
            if (!normalizedKeyword.isBlank() && !"全部".equals(normalizedKeyword)
                    && !"热点".equals(normalizedKeyword)) {
                request.queryParam("word", normalizedKeyword);
            }
            String uri = request.build().encode().toUriString();
            String response = restClient.get().uri(uri).retrieve().body(String.class);
            JsonNode root = mapper.readTree(response == null ? "{}" : response);
            int providerCode = root.path("code").asInt();
            if (providerCode != 200) {
                throw new NewsProviderException("新闻 API 返回异常，code=" + providerCode,
                        providerCode == 429 || providerCode >= 500);
            }
            List<NewsItemDto> items = new ArrayList<>();
            JsonNode result = root.path("result");
            JsonNode newsList = result.path("list");
            if (!newsList.isArray()) newsList = result.path("newslist");
            for (JsonNode node : newsList) {
                String title = node.path("title").asText("");
                String description = node.path("description").asText(title);
                String category = semanticTagService.resolveBroadCategory(keyword, title, description);
                String semanticTag = semanticTagService.resolveSemanticTag(
                        title, description, "", category, "");
                items.add(new NewsItemDto(title, description, "", category,
                        semanticTag,
                        node.path("url").asText(""), node.path("source").asText("天行新闻"),
                        LocalDateTime.now(), "REMOTE_DESCRIPTION"));
            }
            return items;
        } catch (NewsProviderException failure) {
            throw failure;
        } catch (ResourceAccessException failure) {
            throw new NewsProviderException("天行新闻网络连接失败", true, failure);
        } catch (RestClientResponseException failure) {
            int status = failure.getStatusCode().value();
            throw new NewsProviderException("天行新闻 HTTP 状态异常：" + status,
                    status == 429 || status >= 500, failure);
        } catch (Exception e) {
            throw new NewsProviderException("天行新闻响应解析失败", false, e);
        }
    }

}
