package com.muze.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.config.JacksonConfig;
import com.muze.domain.model.*;
import com.muze.domain.repository.ConcurrentRoomModificationException;
import com.muze.domain.repository.InMemoryRoomRepository;
import com.muze.domain.repository.RedisRoomRepository;
import com.muze.domain.repository.RoomRepository;
import com.muze.service.ClockSyncService;
import com.muze.service.RoomService;
import com.muze.service.StreamUrlValidator;
import com.muze.service.audius.AudiusService;
import com.muze.service.lock.LocalRoomLockManager;
import com.muze.service.lock.RedisRoomLockManager;
import com.muze.service.lock.RoomLockTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisStateAndLockTest {

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new JacksonConfig().objectMapper();
    }

    @Test
    @DisplayName("RoomSnapshot hashes passcodes, preserves sub-ms join order, and restores state")
    void testRoomSnapshotRoundTripWithHashedPasscodeAndNanoPrecision() throws Exception {
        Room room = new Room("VIP999", "Midnight Lounge", "host_1", "Akash", null, null,
                null, null, null, 0L, false, "secret42");

        Participant p1 = new Participant("usr_a", "Alice", ParticipantRole.LISTENER,
                Instant.ofEpochSecond(1700000000L, 100_000), System.currentTimeMillis(), false);
        Participant p2 = new Participant("usr_b", "Bob", ParticipantRole.LISTENER,
                Instant.ofEpochSecond(1700000000L, 200_000), System.currentTimeMillis(), false);

        RoomSnapshot base = room.toSnapshot();
        List<RoomSnapshot.ParticipantSnapshot> parts = new ArrayList<>(base.participants());
        parts.add(new RoomSnapshot.ParticipantSnapshot(p1.userId(), p1.username(), p1.role(),
                p1.joinedAt().getEpochSecond(), p1.joinedAt().getNano(), p1.lastHeartbeatMs(), p1.isGuest()));
        parts.add(new RoomSnapshot.ParticipantSnapshot(p2.userId(), p2.username(), p2.role(),
                p2.joinedAt().getEpochSecond(), p2.joinedAt().getNano(), p2.lastHeartbeatMs(), p2.isGuest()));

        RoomSnapshot populated = new RoomSnapshot(
                base.roomId(), base.name(), base.createdAtEpochMs(), base.isPublic(),
                base.passcodeHash(), base.creatorUserId(), base.hostUserId(), 1L,
                base.currentTrackId(), base.currentTrackUrl(), base.currentTrackTitle(),
                base.currentTrackArtist(), base.currentTrackArtworkUrl(), base.currentTrackDurationMs(),
                base.timeline(), parts, base.queue()
        );

        String json = objectMapper.writeValueAsString(populated);
        assertFalse(json.contains("secret42"), "Plaintext passcode must never be serialized into Redis JSON");

        Room restored = Room.fromSnapshot(objectMapper.readValue(json, RoomSnapshot.class));
        assertTrue(restored.verifyPasscode("secret42"));
        assertFalse(restored.verifyPasscode("wrong"));
        assertTrue(restored.getParticipant("usr_a").orElseThrow().joinedAt()
                .isBefore(restored.getParticipant("usr_b").orElseThrow().joinedAt()));
    }

    @Test
    @DisplayName("RedisRoomRepository uses atomic CAS save, rejects stale versions, and prunes expired rooms")
    @SuppressWarnings("unchecked")
    void testRedisRoomRepositoryCasAndAtomicPrune() {
        Map<String, String> kvStore = new ConcurrentHashMap<>();
        Set<String> activeSet = ConcurrentHashMap.newKeySet();

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            String roomKey = keys.get(0);
            String verKey = keys.get(1);
            String activeKey = keys.get(2);
            String json = inv.getArgument(2);
            long expectedVer = Long.parseLong(inv.getArgument(3).toString());
            long nextVer = Long.parseLong(inv.getArgument(4).toString());
            String roomId = inv.getArgument(6).toString();

            boolean exists = kvStore.containsKey(roomKey);
            if (expectedVer == 0L) {
                if (exists) {
                    return -1L;
                }
            } else {
                String curVerStr = kvStore.get(verKey);
                if (!exists || curVerStr == null || Long.parseLong(curVerStr) != expectedVer) {
                    return -1L;
                }
            }
            kvStore.put(roomKey, json);
            kvStore.put(verKey, String.valueOf(nextVer));
            if ("muze:rooms:active".equals(activeKey)) {
                activeSet.add(roomId);
            }
            return nextVer;
        });

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            String roomKey = keys.get(0);
            String verKey = keys.get(1);
            String activeKey = keys.get(2);
            long expectedVer = Long.parseLong(inv.getArgument(2).toString());
            String roomId = inv.getArgument(3).toString();

            if (!kvStore.containsKey(roomKey)) {
                kvStore.remove(verKey);
                if ("muze:rooms:active".equals(activeKey)) {
                    activeSet.remove(roomId);
                }
                return 0L;
            }
            String curVerStr = kvStore.get(verKey);
            if (curVerStr == null || Long.parseLong(curVerStr) != expectedVer) {
                return -1L;
            }
            kvStore.remove(roomKey);
            kvStore.remove(verKey);
            if ("muze:rooms:active".equals(activeKey)) {
                activeSet.remove(roomId);
            }
            return 1L;
        });

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            String roomKey = keys.get(0);
            String roomId = inv.getArgument(2).toString();
            if (!kvStore.containsKey(roomKey)) {
                activeSet.remove(roomId);
                return 1L;
            }
            return 0L;
        });

        when(valueOps.multiGet(anyCollection())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            for (String k : keys) {
                out.add(kvStore.get(k));
            }
            return out;
        });
        when(setOps.members(anyString())).thenAnswer(inv -> new HashSet<>(activeSet));

        RedisRoomRepository repo = new RedisRoomRepository(redisTemplate, objectMapper, 24);
        Room room = new Room("ABC123", "Test Room", "host_1", "Akash", null);
        repo.save(room);
        assertEquals(1L, room.getVersion());

        Room staleCopy = Room.fromSnapshot(room.toSnapshot());
        staleCopy.setVersion(0L);
        assertThrows(ConcurrentRoomModificationException.class, () -> repo.save(staleCopy));
        assertEquals(0L, staleCopy.getVersion());

        // Stale delete with wrong version must fail without deleting room or active-set membership
        assertThrows(ConcurrentRoomModificationException.class, () -> repo.deleteById("ABC123", 0L));
        assertTrue(kvStore.containsKey("muze:room:ABC123"));
        assertTrue(activeSet.contains("ABC123"));

        // Matching version delete removes room, version key, and active-set entry atomically
        repo.deleteById("ABC123", 1L);
        assertFalse(kvStore.containsKey("muze:room:ABC123"));
        assertFalse(kvStore.containsKey("muze:room:ver:ABC123"));
        assertFalse(activeSet.contains("ABC123"));

        // Delayed update after room deletion (expectedVersion > 0 on absent key) must NOT recreate the room
        Room deletedUpdate = Room.fromSnapshot(room.toSnapshot());
        deletedUpdate.setVersion(1L);
        assertThrows(ConcurrentRoomModificationException.class, () -> repo.save(deletedUpdate));
        assertFalse(kvStore.containsKey("muze:room:ABC123"));
        assertFalse(activeSet.contains("ABC123"));

        activeSet.add("EXPIRED1");
        Collection<Room> rooms = repo.findAll();
        assertEquals(0, rooms.size());
        assertFalse(activeSet.contains("EXPIRED1"));
    }

    @Test
    @DisplayName("RedisRoomLockManager suppresses unlock errors after committed actions and throws 503-mapped timeout")
    @SuppressWarnings("unchecked")
    void testRedisRoomLockManagerSafeUnlockAndTimeout() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("Redis blip during unlock"));

        RedisRoomLockManager lockManager = new RedisRoomLockManager(redisTemplate);
        assertEquals("committed-value", lockManager.withRoomLock("ROOM1", () -> "committed-value"));

        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        assertThrows(RoomLockTimeoutException.class, () -> lockManager.withRoomLock("ROOM2", () -> "never"));
    }

    @Test
    @DisplayName("LocalRoomLockManager uses fixed lock striping and StreamUrlValidator rejects untrusted URLs")
    void testLocalLockStripingAndStreamUrlValidator() {
        LocalRoomLockManager lockManager = new LocalRoomLockManager();
        for (int i = 0; i < 500; i++) {
            assertEquals(1, lockManager.withRoomLock("FAKE_" + i, () -> 1));
        }

        assertTrue(StreamUrlValidator.isAllowedStreamUrl("https://api.audius.co/v1/tracks/123/stream?app_name=muze"));
        assertTrue(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/local_1/stream"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("http://api.audius.co/v1/tracks/123/stream"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("https://evil.example.com/phish.mp3"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("javascript:alert(1)"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/%2e%2e/%2e%2e/%2e%2e/actuator/health"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/%2E%2E/actuator/health"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/1%2f..%2factuator/health"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/..\\actuator/health"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/1%5c..%5cactuator/health"));
        assertFalse(StreamUrlValidator.isAllowedStreamUrl("/api/v1/tracks/1\t/stream"));

        assertEquals("/images/cover.png", StreamUrlValidator.sanitizeArtworkUrl("/images/cover.png"));
        assertEquals("https://creatornode.audius.co/art.jpg",
                StreamUrlValidator.sanitizeArtworkUrl("https://creatornode.audius.co/art.jpg"));
        assertNull(StreamUrlValidator.sanitizeArtworkUrl("//evil.example/x"));
        assertNull(StreamUrlValidator.sanitizeArtworkUrl("/\\evil.example/x"));
        assertNull(StreamUrlValidator.sanitizeArtworkUrl("/\tevil.example/x"));
        assertNull(StreamUrlValidator.sanitizeArtworkUrl("/\t/evil.example/x"));
        assertNull(StreamUrlValidator.sanitizeArtworkUrl("http://evil.example/x.jpg"));
        assertNull(StreamUrlValidator.sanitizeArtworkUrl("/../secret.png"));
    }

    @Test
    @DisplayName("RoomService persists mutated Room snapshots back to RoomRepository on every mutation")
    void testRoomServicePersistsEveryMutation() {
        RoomRepository spyRepo = spy(new InMemoryRoomRepository());
        RoomService roomService = new RoomService(
                spyRepo,
                mock(AudiusService.class),
                new ClockSyncService(new SimpleMeterRegistry()),
                new SimpleMeterRegistry()
        );

        Room room = roomService.createRoom("Persist Test", "host_1", "Akash", null, true, null);
        String roomId = room.getRoomId();
        reset(spyRepo);

        TrackMetadata track = new TrackMetadata("t1", "Track", "Artist", 120000L, null, "Pop", null, "https://api.audius.co/v1/tracks/t1/stream");
        roomService.joinRoom(roomId, "usr_2", "Sam", false);
        roomService.executeSelectTrack(roomId, "host_1", track, false);
        roomService.executePlay(roomId, "host_1");
        roomService.executeSeek(roomId, "host_1", 10000L);
        roomService.executePause(roomId, "host_1");
        roomService.enqueueTrack(roomId, "usr_2", track, "Sam");
        roomService.skipTrack(roomId, "host_1");
        roomService.leaveRoom(roomId, "usr_2");

        verify(spyRepo, times(8)).save(any(Room.class));
    }
}
