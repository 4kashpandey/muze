package com.muze.config;

import com.muze.websocket.pubsub.RedisRoomEventPublisher;
import com.muze.websocket.pubsub.RedisRoomEventSubscriber;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Configures Redis Pub/Sub listener infrastructure when {@code muze.redis.enabled=true}.
 */
@Configuration
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisConfig {

    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            RedisRoomEventSubscriber subscriber
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(subscriber, new ChannelTopic(RedisRoomEventPublisher.ROOM_EVENTS_CHANNEL));
        return container;
    }
}
