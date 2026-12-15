package com.muze.service;

import com.muze.domain.model.AnchorTimeline;
import com.muze.domain.model.Participant;
import com.muze.domain.model.ParticipantRole;
import com.muze.domain.model.PlaybackStatus;
import com.muze.domain.model.QueuedTrack;
import com.muze.domain.model.Room;
import com.muze.domain.model.TrackMetadata;
import com.muze.domain.repository.ConcurrentRoomModificationException;
import com.muze.domain.repository.InMemoryRoomRepository;
import com.muze.service.audius.AudiusService;
import com.muze.service.lock.RoomLockManager;
import com.muze.service.lock.RoomLockTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class RoomServiceTest {

    private InMemoryRoomRepository roomRepository;
    private RoomService roomService;
    private TrackMetadata sampleTrack;

    @BeforeEach
    void setUp() {
        roomRepository = new InMemoryRoomRepository();
        AudiusService audiusService = mock(AudiusService.class);
        ClockSyncService clockSyncService = new ClockSyncService(new SimpleMeterRegistry());
        roomService = new RoomService(roomRepository, audiusService, clockSyncService, new SimpleMeterRegistry());

        sampleTrack = new TrackMetadata(
                "trk_1", "Midnight City", "M83", 240000L, null, "Synthwave",
                "https://img.example/art.jpg", "https://stream.example/song.mp3"
        );
    }

    @Test
    @DisplayName("Creating a room generates a 6-char code and assigns creator as HOST")
    void testCreateRoomAndAssignHost() {
        Room room = roomService.createRoom("Chill Lounge", "usr_1", "Akash", null, true, null);

        assertNotNull(room.getRoomId());
        assertEquals(6, room.getRoomId().length());
        assertEquals("usr_1", room.getHostUserId());
        assertTrue(room.isPublic());
        assertTrue(roomService.getRoom(room.getRoomId()).isPresent());
    }

    @Test
    @DisplayName("Listeners cannot execute HOST-only playback commands")
    void testListenerPlaybackCommandThrowsSecurityException() {
        Room room = roomService.createRoom("Host Only", "host_1", "Akash", null, true, null);
        roomService.executeSelectTrack(room.getRoomId(), "host_1", sampleTrack, false);
        roomService.joinRoom(room.getRoomId(), "listener_1", "Sam", false);

        assertThrows(SecurityException.class, () -> roomService.executePlay(room.getRoomId(), "listener_1"));
        assertThrows(SecurityException.class, () -> roomService.executePause(room.getRoomId(), "listener_1"));
        assertThrows(SecurityException.class, () -> roomService.executeSeek(room.getRoomId(), "listener_1", 10000L));
        assertThrows(SecurityException.class, () -> roomService.skipTrack(room.getRoomId(), "listener_1"));
    }

    @Test
    @DisplayName("Host can select track, play, seek, and pause with monotonic epoch increments")
    void testHostPlaybackLifecycle() {
        Room room = roomService.createRoom("Session", "host_1", "Akash", null, true, null);
        String roomId = room.getRoomId();

        AnchorTimeline selected = roomService.executeSelectTrack(roomId, "host_1", sampleTrack, false);
        assertEquals(PlaybackStatus.PAUSED, selected.status());

        AnchorTimeline playing = roomService.executePlay(roomId, "host_1");
        assertEquals(PlaybackStatus.PLAYING, playing.status());
        assertTrue(playing.epochSequence() > selected.epochSequence());

        AnchorTimeline seeked = roomService.executeSeek(roomId, "host_1", 45000L);
        assertEquals(45000L, seeked.anchorPositionMs());
        assertEquals(PlaybackStatus.PLAYING, seeked.status());

        AnchorTimeline paused = roomService.executePause(roomId, "host_1");
        assertEquals(PlaybackStatus.PAUSED, paused.status());
    }

    @Test
    @DisplayName("Listeners can enqueue tracks while only HOST can skip or remove from queue")
    void testQueueOperationsAndAuthority() {
        Room room = roomService.createRoom("Queue Room", "host_1", "Akash", null, true, null);
        String roomId = room.getRoomId();
        roomService.joinRoom(roomId, "listener_1", "Sam", false);

        QueuedTrack queued = roomService.enqueueTrack(roomId, "listener_1", sampleTrack, "Sam");
        assertEquals(1, room.getQueueSize());
        assertEquals("Sam", queued.addedByUsername());

        assertThrows(SecurityException.class, () ->
                roomService.removeQueuedTrack(roomId, "listener_1", queued.queueId())
        );

        Optional<QueuedTrack> skipped = roomService.skipTrack(roomId, "host_1");
        assertTrue(skipped.isPresent());
        assertEquals("Midnight City", skipped.get().title());
        assertEquals(0, room.getQueueSize());
    }

    @Test
    @DisplayName("Leaving room promotes verified listener to HOST, or prunes room if only guests remain")
    void testLeaveRoomLeaderElectionAndGuestPruning() {
        Room publicRoom = roomService.createRoom("Relay Room", "host_1", "Akash", null, true, null);
        roomService.joinRoom(publicRoom.getRoomId(), "usr_verified", "Jordan", false);

        Optional<Participant> promoted = roomService.leaveRoom(publicRoom.getRoomId(), "host_1");
        assertTrue(promoted.isPresent());
        assertEquals("usr_verified", promoted.get().userId());
        assertEquals(ParticipantRole.HOST, promoted.get().role());

        // Now only guest remains after Jordan leaves -> room must be deleted
        roomService.joinRoom(publicRoom.getRoomId(), "usr_guest", "Guest-1234", true);
        Optional<Participant> afterLastVerifiedLeft = roomService.leaveRoom(publicRoom.getRoomId(), "usr_verified");
        assertTrue(afterLastVerifiedLeft.isEmpty());
        assertTrue(roomService.getRoom(publicRoom.getRoomId()).isEmpty());
    }

    @Test
    @DisplayName("Private room access verification checks passcode accurately")
    void testVerifyRoomAccess() {
        Room privateRoom = roomService.createRoom("VIP", "host_1", "Akash", null, false, "muze99");

        assertTrue(roomService.verifyRoomAccess(privateRoom.getRoomId(), "muze99"));
        assertFalse(roomService.verifyRoomAccess(privateRoom.getRoomId(), "wrong"));
    }

    @Test
    @DisplayName("Autoplaying a new track adds pre-roll lead time so intro is not skipped")
    void testSelectTrackAutoplayAppliesPrerollBuffer() {
        Room room = roomService.createRoom("Pre-roll Room", "host_1", "Akash", null, true, null);
        long before = System.currentTimeMillis();

        AnchorTimeline timeline = roomService.executeSelectTrack(room.getRoomId(), "host_1", sampleTrack, true);

        assertEquals(PlaybackStatus.PLAYING, timeline.status());
        assertEquals(0L, timeline.anchorPositionMs());
        assertTrue(timeline.anchorServerTimeMs() >= before + RoomService.TRACK_PREROLL_MS);
        assertEquals(0L, timeline.calculateCurrentPosition(before));
    }

    @Test
    @DisplayName("leaveRoomWithRetry retries transient lock timeouts and CAS conflicts before succeeding")
    void testLeaveRoomWithRetryRecoversAfterTransientConflicts() {
        AtomicInteger attempts = new AtomicInteger(0);
        RoomLockManager flakyLockManager = new RoomLockManager() {
            @Override
            public <T> T withRoomLock(String roomId, Supplier<T> action) {
                int attempt = attempts.incrementAndGet();
                if (attempt == 1) {
                    throw new RoomLockTimeoutException("Transient lock timeout");
                }
                if (attempt == 2) {
                    throw new ConcurrentRoomModificationException("Transient CAS conflict");
                }
                return action.get();
            }
        };

        RoomService flakyService = new RoomService(
                roomRepository,
                mock(AudiusService.class),
                new ClockSyncService(new SimpleMeterRegistry()),
                flakyLockManager,
                new SimpleMeterRegistry()
        );

        Room room = roomService.createRoom("Retry Room", "host_1", "Host", null, true, null);
        roomService.joinRoom(room.getRoomId(), "listener_1", "Listener", false);

        Optional<Participant> promoted = flakyService.leaveRoomWithRetry(room.getRoomId(), "host_1");

        assertEquals(3, attempts.get());
        assertTrue(promoted.isPresent());
        assertEquals("listener_1", promoted.get().userId());
        assertEquals(ParticipantRole.HOST, promoted.get().role());
        Room updated = roomRepository.findById(room.getRoomId()).orElseThrow();
        assertEquals("listener_1", updated.getHostUserId());
        assertFalse(updated.getParticipants().stream().anyMatch(p -> "host_1".equals(p.userId())));
    }

    @Test
    @DisplayName("leaveRoom passes observed version to repository delete and retries stale deletes")
    void testLeaveRoomChecksObservedVersionBeforeDeleting() {
        Room room = roomService.createRoom("Versioned Delete", "host_1", "Host", null, true, null);
        room.setVersion(7L);

        InMemoryRoomRepository guardedRepo = new InMemoryRoomRepository() {
            private final AtomicInteger deleteAttempts = new AtomicInteger(0);

            @Override
            public void deleteById(String roomId, long expectedVersion) {
                if (deleteAttempts.incrementAndGet() == 1) {
                    throw new ConcurrentRoomModificationException("Stale delete version " + expectedVersion);
                }
                super.deleteById(roomId, expectedVersion);
            }
        };
        guardedRepo.save(room);

        RoomService guardedService = new RoomService(
                guardedRepo,
                mock(AudiusService.class),
                new ClockSyncService(new SimpleMeterRegistry()),
                new SimpleMeterRegistry()
        );

        Optional<Participant> promoted = guardedService.leaveRoomWithRetry(room.getRoomId(), "host_1");
        assertTrue(promoted.isEmpty());
        assertTrue(guardedRepo.findById(room.getRoomId()).isEmpty());
    }
}