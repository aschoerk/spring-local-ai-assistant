package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.Map;

@Component
public class WebSearchTools {

    private final WebClient webClient;
    private final String tavilyKey;

    public WebSearchTools(AppProperties props) {
        this.tavilyKey = props.getTavilyApiKey();
        this.webClient = WebClient.builder().baseUrl("https://api.tavily.com").build();
    }

    @Tool(description = "Search the internet for current information. Use this when the question requires up-to-date facts, news, or data not in your training.")
    public String webSearch(String query) {
        if (tavilyKey == null || tavilyKey.isBlank()) {
            return "Web search is not configured (missing TAVILY_API_KEY). Answer based on your knowledge only.";
        }
        try {
            Map<String, Object> body = Map.of(
                "query", query,
                "max_results", 5,
                "include_answer", true
            );
            String result = webClient.post()
                .uri("/search")
                .header("Authorization", "Bearer " + tavilyKey)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(String.class)
                .block();
            return result != null ? result : "No results";
        } catch (Exception e) {
            return "Search failed: " + e.getMessage();
        }
    }
}
