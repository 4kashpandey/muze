package com.muze.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.config.JacksonConfig;
import com.muze.domain.model.*;
import com.muze.domain.repository.RedisRoomRepository;
import com.muze.domain.repository.RoomRepository;
import com.muze.service.ClockSyncService;
import com.muze.service.RoomService;
import com.muze.service.audius.AudiusService;
import com.muze.websocket.SessionRegistry;
import com.muze.websocket.dto.MessageType;
import com.muze.websocket.dto.MuzeMessage;
import com.muze.websocket.pubsub.RedisRoomEventPublisher;
import com.muze.websocket.pubsub.RedisRoomEventSubscriber;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedisPhaseBTest {

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new JacksonConfig().objectMapper();
    }

    @Test
    @DisplayName("RoomSnapshot serializes with bare ObjectMapper and restores passcode, timeline, participants, and FIFO queue")
    void testRoomSnapshotRoundTripWithJacksonConfigMapper() throws Exception {
        Room room = new Room("VIP999", "Midnight Lounge", "host_1", "Akash", null, null,
                null, null, null, 0L, false, "secret42");
        room.addParticipant("guest_1", "Guest-1001", true);
        TrackMetadata track1 = new TrackMetadata("t1", "Song 1", "Artist 1", 200000L, null, "Electronic", null, "https://cdn/1.mp3");
        TrackMetadata track2 = new TrackMetadata("t2", "Song 2", "Artist 2", 180000L, null, "Pop", null, "https://cdn/2.mp3");
        room.selectTrack(track1, 1700000000000L, true);
        room.enqueueTrack(track2, "Akash");

        String json = objectMapper.writeValueAsString(room.toSnapshot());
        RoomSnapshot restoredSnapshot = objectMapper.readValue(json, RoomSnapshot.class);
        Room restored = Room.fromSnapshot(restoredSnapshot);

        assertEquals("VIP999", restored.getRoomId());
        assertFalse(restored.isPublic());
        assertTrue(restored.verifyPasscode("secret42"));
        assertFalse(restored.verifyPasscode("wrong"));
        assertEquals(PlaybackStatus.PLAYING, restored.getTimeline().status());
        assertEquals(1700000000000L, restored.getTimeline().anchorServerTimeMs());
        assertEquals(2, restored.getParticipants().size());
        assertTrue(restored.getParticipant("guest_1").orElseThrow().isGuest());
        assertEquals(1, restored.getQueueSize());
        assertEquals("t2", restored.getQueue().get(0).trackId());
    }

    @Test
    @DisplayName("RedisRoomRepository saves JSON with TTL, restores on findAll, and prunes expired room IDs")
    @SuppressWarnings("unchecked")
    void testRedisRoomRepositorySaveFindAndPruneExpired() {
        Map<String, String> kvStore = new ConcurrentHashMap<>();
        Set<String> activeSet = ConcurrentHashMap.newKeySet();

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);

        doAnswer(inv -> {
            kvStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        when(valueOps.get(anyString())).thenAnswer(inv -> kvStore.get(inv.<String>getArgument(0)));
        when(valueOps.multiGet(anyCollection())).thenAnswer(inv -> {
            Collection<String> keys = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            for (String k : keys) {
                out.add(kvStore.get(k));
            }
            return out;
        });

        when(setOps.add(anyString(), any())).thenAnswer(inv -> {
            activeSet.add(inv.getArgument(1).toString());
            return 1L;
        });
        when(setOps.members(anyString())).thenAnswer(inv -> new HashSet<>(activeSet));
        when(setOps.remove(anyString(), any())).thenAnswer(inv -> {
            Object[] vals = Arrays.copyOfRange(inv.getArguments(), 1, inv.getArguments().length);
            for (Object v : vals) {
                if (v instanceof Object[] arr) {
                    for (Object item : arr) activeSet.remove(item.toString());
                } else {
                    activeSet.remove(v.toString());
                }
            }
            return 1L;
        });

        RedisRoomRepository repo = new RedisRoomRepository(redisTemplate, objectMapper, 24);
        Room room = new Room("ABC123", "Test Room", "host_1", "Akash", null);
        repo.save(room);

        // Simulate one expired ghost room ID lingering in the active set
        activeSet.add("EXPIRED1");

        Collection<Room> rooms = repo.findAll();
        assertEquals(1, rooms.size());
        assertEquals("ABC123", rooms.iterator().next().getRoomId());
        assertFalse(activeSet.contains("EXPIRED1"), "Expired room ID should be lazily pruned from active set");
    }

    @Test
    @DisplayName("Redis Pub/Sub delivers SYNC_STATE and closes local sessions on ROOM_CLOSED")
    void testRedisPubSubRoutesRoomEventsAndCloseSignals() {
        List<String> sentPayloads = new ArrayList<>();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        doAnswer(inv -> {
            sentPayloads.add(inv.getArgument(1));
            return null;
        }).when(redisTemplate).convertAndSend(eq(RedisRoomEventPublisher.ROOM_EVENTS_CHANNEL), anyString());

        SessionRegistry sessionRegistry = mock(SessionRegistry.class);
        RedisRoomEventPublisher publisher = new RedisRoomEventPublisher(redisTemplate, objectMapper);
        RedisRoomEventSubscriber subscriber = new RedisRoomEventSubscriber(sessionRegistry, objectMapper);

        MuzeMessage sync = MuzeMessage.syncState("ROOM77", "t1", "https://cdn/t1.mp3", "PLAYING", 0L, 123456L, 1.0, 2L, 123456L);
        publisher.publishToRoom("ROOM77", sync);
        publisher.publishRoomClosed("ROOM77", MuzeMessage.roomClosed("Host left"), "Room closed");

        assertEquals(2, sentPayloads.size());
        byte[] channelBytes = RedisRoomEventPublisher.ROOM_EVENTS_CHANNEL.getBytes(StandardCharsets.UTF_8);

        subscriber.onMessage(new DefaultMessage(channelBytes, sentPayloads.get(0).getBytes(StandardCharsets.UTF_8)), null);
        subscriber.onMessage(new DefaultMessage(channelBytes, sentPayloads.get(1).getBytes(StandardCharsets.UTF_8)), null);

        verify(sessionRegistry).broadcastToRoom(eq("ROOM77"), argThat(m -> m.type() == MessageType.SYNC_STATE));
        verify(sessionRegistry).broadcastToRoom(eq("ROOM77"), argThat(m -> m.type() == MessageType.ROOM_CLOSED));
        verify(sessionRegistry).closeRoomSessions("ROOM77", "Room closed");
    }

    @Test
    @DisplayName("RoomService persists mutated Room snapshots back to RoomRepository on every mutation")
    void testRoomServicePersistsEveryMutation() {
        RoomRepository spyRepo = spy(new com.muze.domain.repository.InMemoryRoomRepository());
        RoomService roomService = new RoomService(
                spyRepo,
                mock(AudiusService.class),
                new ClockSyncService(new SimpleMeterRegistry()),
                new SimpleMeterRegistry()
        );

        Room room = roomService.createRoom("Persist Test", "host_1", "Akash", null, true, null);
        String roomId = room.getRoomId();
        reset(spyRepo);

        // Return real room from spy without double-counting
        TrackMetadata track = new TrackMetadata("t1", "Track", "Artist", 120000L, null, "Pop", null, "https://cdn/t1.mp3");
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
