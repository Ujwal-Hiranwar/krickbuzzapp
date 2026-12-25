package live.krikbuzz;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.socket.config.annotation.*;

@SpringBootApplication
@EnableScheduling
@EnableWebSocket
public class App {
    public static void main(String[] args) { SpringApplication.run(App.class, args); }

    @Bean
    @ConditionalOnProperty(name = "redis.enabled", havingValue = "true")
    RedisMessageListenerContainer redisEvents(RedisConnectionFactory factory, Hub hub, ObjectMapper json) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener((message, pattern) -> {
            try { hub.deliver(json.readValue(message.getBody(), new TypeReference<Map<String, Object>>() {})); }
            catch (Exception ignored) { /* malformed event */ }
        }, new ChannelTopic(Hub.CHANNEL));
        return container;
    }

    private static String[] parseOrigins(String raw) {
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    @Bean
    WebMvcConfigurer cors(@Value("${app.allowed-origins}") String allowedOrigins) {
        String[] origins = parseOrigins(allowedOrigins);
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/api/**")
                    .allowedOriginPatterns(origins)
                    .allowedMethods("GET", "POST", "OPTIONS")
                    .allowedHeaders("Authorization", "Content-Type")
                    .maxAge(3600);
            }
        };
    }

    @Bean
    WebSocketConfigurer sockets(Hub hub, @Value("${app.allowed-origins}") String allowedOrigins) {
        String[] origins = parseOrigins(allowedOrigins);
        return r -> r.addHandler(hub, "/ws").setAllowedOriginPatterns(origins);
    }
}
