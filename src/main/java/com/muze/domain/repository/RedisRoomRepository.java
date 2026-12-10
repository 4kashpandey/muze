package com.muze.domain.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.domain.model.Room;
import com.muze.domain.model.RoomSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.*;

/**
 * Distributed Redis-backed implementation of {@link RoomRepository}.
 * Stores room snapshots as JSON under {@code muze:room:{roomId}} with sliding expiration,
 * enabling stateless multi-node scaling across Spring Boot instances.
 */
@Repository
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisRoomRepository implements RoomRepository {

    private static final Logger log = LoggerFactory.getLogger(RedisRoomRepository.class);
    static final String ROOM_KEY_PREFIX = "muze:room:";
    static final String ACTIVE_ROOMS_KEY = "muze:rooms:active";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Duration roomTtl;

    public RedisRoomRepository(
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            @Value("${muze.redis.room-ttl-hours:24}") long roomTtlHours
    ) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.roomTtl = Duration.ofHours(Math.max(1, roomTtlHours));
    }

    @Override
    public Room save(Room room) {
        try {
            String json = objectMapper.writeValueAsString(room.toSnapshot());
            redisTemplate.opsForValue().set(roomKey(room.getRoomId()), json, roomTtl);
            redisTemplate.opsForSet().add(ACTIVE_ROOMS_KEY, room.getRoomId());
            return room;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize room snapshot for room " + room.getRoomId(), e);
        }
    }

    @Override
    public Optional<Room> findById(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return Optional.empty();
        }
        String json = redisTemplate.opsForValue().get(roomKey(roomId));
        if (json == null || json.isBlank()) {
            redisTemplate.opsForSet().remove(ACTIVE_ROOMS_KEY, roomId);
            return Optional.empty();
        }
        return Optional.ofNullable(deserializeRoom(roomId, json));
    }

    @Override
    public Collection<Room> findAll() {
        Set<String> activeIds = redisTemplate.opsForSet().members(ACTIVE_ROOMS_KEY);
        if (activeIds == null || activeIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<String> idList = new ArrayList<>(activeIds);
        List<String> keys = idList.stream().map(RedisRoomRepository::roomKey).toList();
        List<String> values = redisTemplate.opsForValue().multiGet(keys);

        if (values == null) {
            return Collections.emptyList();
        }

        List<Room> rooms = new ArrayList<>();
        List<String> expiredIds = new ArrayList<>();

        for (int i = 0; i < idList.size() && i < values.size(); i++) {
            String roomId = idList.get(i);
            String json = values.get(i);
            if (json == null || json.isBlank()) {
                expiredIds.add(roomId);
                continue;
            }
            Room restored = deserializeRoom(roomId, json);
            if (restored != null) {
                rooms.add(restored);
            }
        }

        if (!expiredIds.isEmpty()) {
            redisTemplate.opsForSet().remove(ACTIVE_ROOMS_KEY, expiredIds.toArray());
        }

        return Collections.unmodifiableCollection(rooms);
    }

    @Override
    public void deleteById(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return;
        }
        redisTemplate.delete(roomKey(roomId));
        redisTemplate.opsForSet().remove(ACTIVE_ROOMS_KEY, roomId);
    }

    @Override
    public boolean existsById(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(redisTemplate.hasKey(roomKey(roomId)));
    }

    private Room deserializeRoom(String roomId, String json) {
        try {
            RoomSnapshot snapshot = objectMapper.readValue(json, RoomSnapshot.class);
            return Room.fromSnapshot(snapshot);
        } catch (Exception e) {
            log.error("Failed to deserialize room snapshot for [{}]: {}", roomId, e.getMessage());
            return null;
        }
    }

    private static String roomKey(String roomId) {
        return ROOM_KEY_PREFIX + roomId;
    }
}
