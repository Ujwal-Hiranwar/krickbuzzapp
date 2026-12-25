package live.krikbuzz;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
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

    @Bean
    WebSocketConfigurer sockets(Hub hub) {
        return r -> r.addHandler(hub, "/ws").setAllowedOriginPatterns("http://localhost:*");
    }
}
