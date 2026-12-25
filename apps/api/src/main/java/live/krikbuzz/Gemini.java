package live.krikbuzz;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class Gemini {
    private static final Logger log = LoggerFactory.getLogger(Gemini.class);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final String key, model;

    Gemini(ObjectMapper json, @Value("${gemini.key}") String key, @Value("${gemini.model}") String model) {
        this.json = json; this.key = key; this.model = model;
    }

    /** Returns the model's text, or null when unavailable (no key, timeout, quota, bad response). */
    String generate(String system, String prompt, boolean asJson, int maxTokens) {
        if (key.isBlank()) return null;
        try {
            var config = new LinkedHashMap<String, Object>();
            config.put("maxOutputTokens", maxTokens);
            config.put("temperature", asJson ? 0 : 0.8);
            if (asJson) config.put("responseMimeType", "application/json");
            var body = Map.of(
                "systemInstruction", Map.of("parts", List.of(Map.of("text", system))),
                "contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", prompt)))),
                "generationConfig", config);
            var req = HttpRequest.newBuilder(URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent"))
                .timeout(Duration.ofSeconds(6)).header("Content-Type", "application/json").header("x-goog-api-key", key)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) { log.warn("Gemini returned HTTP {}", res.statusCode()); return null; }
            String text = json.readTree(res.body()).path("candidates").path(0).path("content").path("parts").path(0).path("text").asText(null);
            return text == null || text.isBlank() ? null : text.trim();
        } catch (Exception e) {
            log.warn("Gemini call failed: {}", e.getClass().getSimpleName());
            return null;
        }
    }
}
