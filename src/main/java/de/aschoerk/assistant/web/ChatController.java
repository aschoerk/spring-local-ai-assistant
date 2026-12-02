package de.aschoerk.assistant.web;

import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class ChatController {

    private final ChatClient chatClient;

    public ChatController(ChatClient.Builder builder,
                          WebSearchTools webSearchTools,
                          SystemTools systemTools,
                          FileTools fileTools) {
        this.chatClient = builder
            .defaultTools(webSearchTools, systemTools, fileTools)
            .defaultSystem("You are a helpful local assistant running on the user's machine as a non-privileged user. " +
                "You can search the web when needed, inspect the system, and work with files under the allowed base directory. " +
                "Be concise and practical. When using tools, summarize the results clearly.")
            .build();
    }

    @PostMapping("/chat")
    public Map<String, String> chat(@RequestBody Map<String, String> body) {
        String message = body.getOrDefault("message", "");
        if (message.isBlank()) {
            return Map.of("reply", "Please send a message.");
        }
        String reply = chatClient.prompt()
            .user(message)
            .call()
            .content();
        return Map.of("reply", reply != null ? reply : "(empty)");
    }

    @GetMapping("/system")
    public Map<String, String> system() {
        // direct endpoint for the UI dashboard
        return Map.of("info", "Use the chat or call the tool via LLM");
    }
}
