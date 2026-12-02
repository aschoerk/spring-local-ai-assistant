package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.AiClientService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class ChatController {

    private final AiClientService ai;

    public ChatController(AiClientService ai) {
        this.ai = ai;
    }

    @PostMapping("/chat")
    public Map<String, String> chat(@RequestBody Map<String, String> body) {
        String message = body.getOrDefault("message", "");
        if (message.isBlank()) {
            return Map.of("reply", "Please send a message.");
        }
        try {
            return Map.of("reply", ai.chat(message));
        } catch (Exception e) {
            return Map.of("reply", "Error calling model (" + ai.describeCurrent() + "): " + e.getMessage());
        }
    }

    @GetMapping("/system")
    public Map<String, String> system() {
        // direct endpoint for the UI dashboard
        return Map.of("info", "Use the chat or call the tool via LLM");
    }
}
