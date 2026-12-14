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
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.*;

/**
 * Distributed Redis-backed implementation of {@link RoomRepository}.
 * Enforces monotonic version CAS writes in Lua (preventing post-lease stale overwrites)
 * and atomic key-existence checks before pruning IDs from the active room set.
 */
@Repository
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisRoomRepository implements RoomRepository {

    private static final Logger log = LoggerFactory.getLogger(RedisRoomRepository.class);
    static final String ROOM_KEY_PREFIX = "muze:room:";
    static final String ROOM_VER_PREFIX = "muze:room:ver:";
    static final String ACTIVE_ROOMS_KEY = "muze:rooms:active";

    // KEYS[1]=roomKey, KEYS[2]=verKey, KEYS[3]=activeSet
    // ARGV[1]=jsonSnapshot, ARGV[2]=expectedVersion, ARGV[3]=nextVersion, ARGV[4]=ttlSeconds, ARGV[5]=roomId
    private static final DefaultRedisScript<Long> SAVE_CAS_SCRIPT = new DefaultRedisScript<>(
            "local exists = redis.call('exists', KEYS[1])\n" +
            "local expected = tonumber(ARGV[2])\n" +
            "if expected == 0 then\n" +
            "  if exists == 1 then\n" +
            "    return -1\n" +
            "  end\n" +
            "else\n" +
            "  local curVer = redis.call('get', KEYS[2])\n" +
            "  if exists == 0 or not curVer or tonumber(curVer) ~= expected then\n" +
            "    return -1\n" +
            "  end\n" +
            "end\n" +
            "redis.call('set', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[4]))\n" +
            "redis.call('set', KEYS[2], ARGV[3], 'EX', tonumber(ARGV[4]))\n" +
            "redis.call('sadd', KEYS[3], ARGV[5])\n" +
            "return tonumber(ARGV[3])",
            Long.class
    );

    // KEYS[1]=roomKey, KEYS[2]=verKey, KEYS[3]=activeSet
    // ARGV[1]=expectedVersion, ARGV[2]=roomId
    private static final DefaultRedisScript<Long> DELETE_CAS_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('exists', KEYS[1]) == 0 then\n" +
            "  redis.call('del', KEYS[2])\n" +
            "  redis.call('srem', KEYS[3], ARGV[2])\n" +
            "  return 0\n" +
            "end\n" +
            "local curVer = redis.call('get', KEYS[2])\n" +
            "if not curVer or tonumber(curVer) ~= tonumber(ARGV[1]) then\n" +
            "  return -1\n" +
            "end\n" +
            "redis.call('del', KEYS[1], KEYS[2])\n" +
            "redis.call('srem', KEYS[3], ARGV[2])\n" +
            "return 1",
            Long.class
    );

    // KEYS[1]=roomKey, KEYS[2]=verKey, KEYS[3]=activeSet; ARGV[1]=roomId
    private static final DefaultRedisScript<Long> DELETE_UNCONDITIONAL_SCRIPT = new DefaultRedisScript<>(
            "redis.call('del', KEYS[1], KEYS[2])\n" +
            "redis.call('srem', KEYS[3], ARGV[1])\n" +
            "return 1",
            Long.class
    );

    // KEYS[1]=roomKey, KEYS[2]=activeSet; ARGV[1]=roomId
    private static final DefaultRedisScript<Long> PRUNE_IF_ABSENT_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('exists', KEYS[1]) == 0 then return redis.call('srem', KEYS[2], ARGV[1]) else return 0 end",
            Long.class
    );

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
        long expectedVersion = room.getVersion();
        long nextVersion = expectedVersion + 1;
        room.setVersion(nextVersion);

        try {
            String json = objectMapper.writeValueAsString(room.toSnapshot());
            Long result = redisTemplate.execute(
                    SAVE_CAS_SCRIPT,
                    List.of(roomKey(room.getRoomId()), versionKey(room.getRoomId()), ACTIVE_ROOMS_KEY),
                    json,
                    String.valueOf(expectedVersion),
                    String.valueOf(nextVersion),
                    String.valueOf(roomTtl.toSeconds()),
                    room.getRoomId()
            );
            if (result != null && result < 0) {
                room.setVersion(expectedVersion);
                throw new ConcurrentRoomModificationException(
                        "Concurrent modification detected for room [" + room.getRoomId() + "] at version " + expectedVersion
                );
            }
            return room;
        } catch (JsonProcessingException e) {
            room.setVersion(expectedVersion);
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
            pruneIfAbsent(roomId);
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
        for (int i = 0; i < idList.size() && i < values.size(); i++) {
            String roomId = idList.get(i);
            String json = values.get(i);
            if (json == null || json.isBlank()) {
                pruneIfAbsent(roomId);
                continue;
            }
            Room restored = deserializeRoom(roomId, json);
            if (restored != null) {
                rooms.add(restored);
            }
        }

        return Collections.unmodifiableCollection(rooms);
    }

    @Override
    public void deleteById(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return;
        }
        redisTemplate.execute(
                DELETE_UNCONDITIONAL_SCRIPT,
                List.of(roomKey(roomId), versionKey(roomId), ACTIVE_ROOMS_KEY),
                roomId
        );
    }

    @Override
    public void deleteById(String roomId, long expectedVersion) {
        if (roomId == null || roomId.isBlank()) {
            return;
        }
        Long result = redisTemplate.execute(
                DELETE_CAS_SCRIPT,
                List.of(roomKey(roomId), versionKey(roomId), ACTIVE_ROOMS_KEY),
                String.valueOf(expectedVersion),
                roomId
        );
        if (result != null && result < 0) {
            throw new ConcurrentRoomModificationException(
                    "Concurrent modification detected while deleting room [" + roomId + "] at version " + expectedVersion
            );
        }
    }

    @Override
    public boolean existsById(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(redisTemplate.hasKey(roomKey(roomId)));
    }

    public void refreshRoomTtl(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return;
        }
        redisTemplate.expire(roomKey(roomId), roomTtl);
        redisTemplate.expire(versionKey(roomId), roomTtl);
    }

    private void pruneIfAbsent(String roomId) {
        redisTemplate.execute(
                PRUNE_IF_ABSENT_SCRIPT,
                List.of(roomKey(roomId), ACTIVE_ROOMS_KEY),
                roomId
        );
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

    static String roomKey(String roomId) {
        return ROOM_KEY_PREFIX + roomId;
    }

    static String versionKey(String roomId) {
        return ROOM_VER_PREFIX + roomId;
    }
}
