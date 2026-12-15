package com.muze.config;

import com.muze.websocket.pubsub.RedisRoomEventPublisher;
import com.muze.websocket.pubsub.RedisRoomEventSubscriber;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Configures ordered Redis Pub/Sub dispatch and scheduled presence reconciliation
 * when {@code muze.redis.enabled=true}.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisConfig {

    @Bean(destroyMethod = "shutdown")
    public ExecutorService redisPubSubOrderedExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "muze-redis-pubsub-dispatch");
            t.setDaemon(true);
            return t;
        });
    }

    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            RedisRoomEventSubscriber subscriber,
            ExecutorService redisPubSubOrderedExecutor
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        // Single-threaded dispatch preserves exact Redis Pub/Sub frame ordering across sequential mutations
        container.setTaskExecutor(redisPubSubOrderedExecutor);
        container.addMessageListener(subscriber, new ChannelTopic(RedisRoomEventPublisher.ROOM_EVENTS_CHANNEL));
        return container;
    }
}
