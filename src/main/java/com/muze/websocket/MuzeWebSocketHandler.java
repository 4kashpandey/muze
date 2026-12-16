package com.muze.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.domain.model.AnchorTimeline;
import com.muze.domain.model.Participant;
import com.muze.domain.model.QueuedTrack;
import com.muze.domain.model.Room;
import com.muze.domain.model.TrackMetadata;
import com.muze.service.ClockSyncService;
import com.muze.service.RoomPresenceService;
import com.muze.service.RoomService;
import com.muze.service.StreamUrlValidator;
import com.muze.websocket.dto.MuzeMessage;
import com.muze.websocket.dto.MessageType;
import com.muze.websocket.pubsub.LocalRoomEventPublisher;
import com.muze.websocket.pubsub.RoomEventPublisher;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class MuzeWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(MuzeWebSocketHandler.class);
    private static final int MAX_PENDING_CLEANUPS = 1000;
    private static final int PARTICIPANT_LOCK_STRIPES = 256;
    static final long DEFAULT_DISCONNECT_GRACE_MS = 12_000L;

    private record PendingDisconnectKey(String roomId, String userId) {}
    private record PendingDisconnect(long generation, long executeAfterMs) {}

    private final ObjectMapper objectMapper;
    private final RoomService roomService;
    private final ClockSyncService clockSyncService;
    private final SessionRegistry sessionRegistry;
    private final RoomEventPublisher roomEventPublisher;
    private final RoomPresenceService roomPresenceService;
    private final long disconnectGraceMs;
    private final Object[] participantLocks = new Object[PARTICIPANT_LOCK_STRIPES];
    private final Map<PendingDisconnectKey, PendingDisconnect> pendingDisconnects = new ConcurrentHashMap<>();
    private final AtomicLong disconnectGeneration = new AtomicLong(0);
    private final ScheduledExecutorService disconnectRetryExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "muze-disconnect-reconciler");
        t.setDaemon(true);
        return t;
    });

    public MuzeWebSocketHandler(
            ObjectMapper objectMapper,
            RoomService roomService,
            ClockSyncService clockSyncService,
            SessionRegistry sessionRegistry
    ) {
        this(objectMapper, roomService, clockSyncService, sessionRegistry,
                new LocalRoomEventPublisher(sessionRegistry), null, true);
    }

    MuzeWebSocketHandler(
            ObjectMapper objectMapper,
            RoomService roomService,
            ClockSyncService clockSyncService,
            SessionRegistry sessionRegistry,
            boolean startReconcileScheduler
    ) {
        this(objectMapper, roomService, clockSyncService, sessionRegistry,
                new LocalRoomEventPublisher(sessionRegistry), null, startReconcileScheduler);
    }

    @Autowired
    public MuzeWebSocketHandler(
            ObjectMapper objectMapper,
            RoomService roomService,
            ClockSyncService clockSyncService,
            SessionRegistry sessionRegistry,
            RoomEventPublisher roomEventPublisher,
            ObjectProvider<RoomPresenceService> roomPresenceServiceProvider
    ) {
        this(objectMapper, roomService, clockSyncService, sessionRegistry,
                roomEventPublisher, roomPresenceServiceProvider.getIfAvailable(), true);
    }

    MuzeWebSocketHandler(
            ObjectMapper objectMapper,
            RoomService roomService,
            ClockSyncService clockSyncService,
            SessionRegistry sessionRegistry,
            RoomEventPublisher roomEventPublisher,
            RoomPresenceService roomPresenceService,
            boolean startReconcileScheduler
    ) {
        this(objectMapper, roomService, clockSyncService, sessionRegistry,
                roomEventPublisher, roomPresenceService, startReconcileScheduler, DEFAULT_DISCONNECT_GRACE_MS);
    }

    MuzeWebSocketHandler(
            ObjectMapper objectMapper,
            RoomService roomService,
            ClockSyncService clockSyncService,
            SessionRegistry sessionRegistry,
            boolean startReconcileScheduler,
            long disconnectGraceMs
    ) {
        this(objectMapper, roomService, clockSyncService, sessionRegistry,
                new LocalRoomEventPublisher(sessionRegistry), null, startReconcileScheduler, disconnectGraceMs);
    }

    MuzeWebSocketHandler(
            ObjectMapper objectMapper,
            RoomService roomService,
            ClockSyncService clockSyncService,
            SessionRegistry sessionRegistry,
            RoomEventPublisher roomEventPublisher,
            RoomPresenceService roomPresenceService,
            boolean startReconcileScheduler,
            long disconnectGraceMs
    ) {
        this.objectMapper = objectMapper;
        this.roomService = roomService;
        this.clockSyncService = clockSyncService;
        this.sessionRegistry = sessionRegistry;
        this.roomEventPublisher = roomEventPublisher;
        this.roomPresenceService = roomPresenceService;
        this.disconnectGraceMs = Math.max(0L, disconnectGraceMs);
        for (int i = 0; i < participantLocks.length; i++) {
            participantLocks[i] = new Object();
        }
        if (startReconcileScheduler) {
            this.disconnectRetryExecutor.scheduleWithFixedDelay(this::reconcilePendingDisconnects, 2, 2, TimeUnit.SECONDS);
        }
    }

    private Object participantLock(String roomId, String userId) {
        int idx = Math.floorMod(Objects.hash(roomId, userId), participantLocks.length);
        return participantLocks[idx];
    }

    @PreDestroy
    public void shutdown() {
        disconnectRetryExecutor.shutdownNow();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String roomId = (String) session.getAttributes().get(MuzeHandshakeInterceptor.ATTR_ROOM_ID);
        String userId = (String) session.getAttributes().get(MuzeHandshakeInterceptor.ATTR_USER_ID);
        String username = (String) session.getAttributes().get(MuzeHandshakeInterceptor.ATTR_USERNAME);
        boolean isGuest = Boolean.TRUE.equals(session.getAttributes().get(MuzeHandshakeInterceptor.ATTR_IS_GUEST));

        try {
            Room room;
            synchronized (participantLock(roomId, userId)) {
                roomService.joinRoom(roomId, userId, username, isGuest);
                sessionRegistry.register(session, roomId, userId, username);
                pendingDisconnects.remove(new PendingDisconnectKey(roomId, userId));
                if (roomPresenceService != null) {
                    roomPresenceService.markPresent(roomId, userId);
                }
                room = roomService.getRoomOrThrow(roomId);
            }
            AnchorTimeline timeline = room.getTimeline();
            long now = clockSyncService.getCurrentServerEpochMs();

            // Send immediate canonical sync state (including server-assigned userId) to the new client
            MuzeMessage initialSync = MuzeMessage.syncStateForUser(
                    roomId,
                    userId,
                    room.getCurrentTrackId(),
                    room.getCurrentTrackUrl(),
                    room.getCurrentTrackTitle(),
                    room.getCurrentTrackArtist(),
                    room.getCurrentTrackArtworkUrl(),
                    room.getCurrentTrackDurationMs(),
                    timeline.status().name(),
                    timeline.anchorPositionMs(),
                    timeline.anchorServerTimeMs(),
                    timeline.playbackRate(),
                    timeline.epochSequence(),
                    now
            );
            sessionRegistry.sendToSession(session, initialSync);

            // Broadcast updated participant roster to everyone in the room
            broadcastRoster(roomId, room);
            // Broadcast active song queue
            broadcastQueue(roomId, room);

        } catch (Exception e) {
            log.error("Failed to establish session for user [{}] in room [{}]: {}", userId, roomId, e.getMessage());
            sessionRegistry.sendToSession(session, MuzeMessage.error("Join room failed: " + e.getMessage()));
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String payload = message.getPayload();
        try {
            MuzeMessage msg = objectMapper.readValue(payload, MuzeMessage.class);
            if (msg.type() == null) {
                return;
            }

            SessionRegistry.SessionInfo info = sessionRegistry.getSessionInfo(session.getId()).orElse(null);
            if (info == null) {
                return;
            }

            String roomId = info.roomId();
            String userId = info.userId();

            switch (msg.type()) {
                case CLOCK_SYNC_REQUEST -> handleClockSync(session, msg);
                case COMMAND_PLAY -> handlePlay(roomId, userId);
                case COMMAND_PAUSE -> handlePause(roomId, userId);
                case COMMAND_SEEK -> handleSeek(roomId, userId, msg.seekPositionMs());
                case COMMAND_SELECT_TRACK -> handleSelectTrack(roomId, userId, msg);
                case COMMAND_ENQUEUE_TRACK -> handleEnqueueTrack(roomId, userId, info.username(), msg);
                case COMMAND_SKIP_TRACK -> handleSkipTrack(roomId, userId);
                case COMMAND_REMOVE_QUEUED_TRACK -> handleRemoveQueuedTrack(roomId, userId, msg.queueId());
                case HEARTBEAT -> {
                    if (roomPresenceService != null) {
                        roomPresenceService.markPresent(roomId, userId);
                    } else {
                        roomService.getRoom(roomId).ifPresent(r -> r.recordHeartbeat(userId));
                    }
                }
                default -> log.warn("Unhandled message type: {}", msg.type());
            }

        } catch (SecurityException e) {
            log.warn("Unauthorized command attempt from session {}: {}", session.getId(), e.getMessage());
            sessionRegistry.sendToSession(session, MuzeMessage.error(e.getMessage()));
        } catch (Exception e) {
            log.error("Error processing WebSocket message from session {}: {}", session.getId(), e.getMessage(), e);
            sessionRegistry.sendToSession(session, MuzeMessage.error("Command error: " + e.getMessage()));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Optional<SessionRegistry.SessionInfo> infoOpt = sessionRegistry.unregister(session.getId());
        if (infoOpt.isPresent()) {
            SessionRegistry.SessionInfo info = infoOpt.get();
            synchronized (participantLock(info.roomId(), info.userId())) {
                if (!sessionRegistry.hasLocalUserInRoom(info.roomId(), info.userId())) {
                    long gen = disconnectGeneration.incrementAndGet();
                    boolean isIntentionalClose = (status != null && status.getCode() == CloseStatus.NORMAL.getCode());
                    if (isIntentionalClose || disconnectGraceMs == 0L) {
                        if (roomPresenceService != null) {
                            roomPresenceService.clearPresence(info.roomId(), info.userId());
                        }
                        cleanupDisconnectedParticipant(info.roomId(), info.userId(), new PendingDisconnect(gen, 0L), true);
                    } else {
                        PendingDisconnectKey key = new PendingDisconnectKey(info.roomId(), info.userId());
                        if (pendingDisconnects.containsKey(key) || pendingDisconnects.size() < MAX_PENDING_CLEANUPS) {
                            pendingDisconnects.put(key, new PendingDisconnect(gen, System.currentTimeMillis() + disconnectGraceMs));
                        }
                        log.info("Unexpected disconnect (status={}) for user [{}] in room [{}]; retaining membership for {}ms grace period",
                                status != null ? status.getCode() : "null", info.userId(), info.roomId(), disconnectGraceMs);
                    }
                }
            }
        }
    }

    void reconcilePendingDisconnects() {
        if (pendingDisconnects.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<PendingDisconnectKey, PendingDisconnect> entry : List.copyOf(pendingDisconnects.entrySet())) {
            PendingDisconnectKey key = entry.getKey();
            PendingDisconnect pending = entry.getValue();
            if (now < pending.executeAfterMs()) {
                continue;
            }
            synchronized (participantLock(key.roomId(), key.userId())) {
                PendingDisconnect current = pendingDisconnects.get(key);
                if (current == null || current.generation() != pending.generation()) {
                    continue;
                }
                if (sessionRegistry.hasLocalUserInRoom(key.roomId(), key.userId())) {
                    pendingDisconnects.remove(key, pending);
                    continue;
                }
                if (roomPresenceService != null) {
                    roomPresenceService.clearPresence(key.roomId(), key.userId());
                }
                if (cleanupDisconnectedParticipant(key.roomId(), key.userId(), pending, false)) {
                    pendingDisconnects.remove(key, pending);
                }
            }
        }
    }

    int getPendingDisconnectCount() {
        return pendingDisconnects.size();
    }

    private boolean cleanupDisconnectedParticipant(String roomId, String userId, PendingDisconnect pending, boolean queueOnFailure) {
        try {
            Optional<Participant> newHost = roomService.leaveRoomWithRetry(roomId, userId);

            Optional<Room> remainingRoom = roomService.getRoom(roomId);
            if (remainingRoom.isPresent()) {
                broadcastRoster(roomId, remainingRoom.get());
                if (newHost.isPresent()) {
                    broadcastSyncState(roomId, remainingRoom.get());
                }
            } else {
                log.info("Room [{}] ended with no authorized members remaining. Broadcasting ROOM_CLOSED.", roomId);
                roomEventPublisher.publishRoomClosed(
                        roomId,
                        MuzeMessage.roomClosed("The host has left the room and no authorized members remain. Session ended."),
                        "Room closed: no authorized members remain"
                );
            }
            return true;
        } catch (Exception e) {
            log.warn("Disconnect cleanup failed for user [{}] in room [{}]; retaining for retry: {}",
                    userId, roomId, e.getMessage());
            PendingDisconnectKey key = new PendingDisconnectKey(roomId, userId);
            if (queueOnFailure && (pendingDisconnects.containsKey(key) || pendingDisconnects.size() < MAX_PENDING_CLEANUPS)) {
                pendingDisconnects.put(key, pending);
            }
            return false;
        }
    }

    private void handleClockSync(WebSocketSession session, MuzeMessage request) {
        clockSyncService.recordProbe();
        long clientTime = request.clientTimestamp() != null ? request.clientTimestamp() : 0L;
        long serverTime = clockSyncService.getCurrentServerEpochMs();
        sessionRegistry.sendToSession(session, MuzeMessage.clockResponse(clientTime, serverTime));
    }

    private void handlePlay(String roomId, String userId) {
        roomService.executePlay(roomId, userId);
        Room room = roomService.getRoomOrThrow(roomId);
        broadcastSyncState(roomId, room);
    }

    private void handlePause(String roomId, String userId) {
        roomService.executePause(roomId, userId);
        Room room = roomService.getRoomOrThrow(roomId);
        broadcastSyncState(roomId, room);
    }

    private void handleSeek(String roomId, String userId, Long seekPositionMs) {
        long targetMs = seekPositionMs != null ? seekPositionMs : 0L;
        roomService.executeSeek(roomId, userId, targetMs);
        Room room = roomService.getRoomOrThrow(roomId);
        broadcastSyncState(roomId, room);
    }

    private void handleSelectTrack(String roomId, String userId, MuzeMessage msg) {
        if (msg.trackId() != null && !msg.trackId().isBlank()) {
            TrackMetadata track = resolveValidatedTrack(msg);
            if (track != null) {
                roomService.executeSelectTrack(roomId, userId, track, true);
                Room room = roomService.getRoomOrThrow(roomId);
                broadcastSyncState(roomId, room);
            }
        }
    }

    private void broadcastSyncState(String roomId, Room room) {
        long now = clockSyncService.getCurrentServerEpochMs();
        roomEventPublisher.publishToRoom(roomId, MuzeMessage.syncStateFromRoom(room, now));
    }

    private void broadcastRoster(String roomId, Room room) {
        List<MuzeMessage.ParticipantDto> dtos = room.getParticipants().stream()
                .map(p -> new MuzeMessage.ParticipantDto(p.userId(), p.username(), p.role().name()))
                .toList();

        roomEventPublisher.publishToRoom(roomId, MuzeMessage.participants(roomId, dtos));
    }

    private void handleEnqueueTrack(String roomId, String userId, String username, MuzeMessage msg) {
        TrackMetadata track = resolveValidatedTrack(msg);
        if (track != null) {
            roomService.enqueueTrack(roomId, userId, track, username);
            Room room = roomService.getRoomOrThrow(roomId);
            broadcastQueue(roomId, room);
        }
    }

    private TrackMetadata resolveValidatedTrack(MuzeMessage msg) {
        if (msg.trackId() != null && !msg.trackId().isBlank()) {
            TrackMetadata catalogTrack = roomService.resolveTrack(msg.trackId().trim());
            if (catalogTrack != null) {
                return catalogTrack;
            }
        }
        if (msg.trackUrl() != null && !msg.trackUrl().isBlank()) {
            String safeUrl = StreamUrlValidator.requireAllowedStreamUrl(msg.trackUrl());
            String safeArtwork = StreamUrlValidator.sanitizeArtworkUrl(msg.trackArtworkUrl());
            long duration = (msg.durationMs() != null && msg.durationMs() > 0) ? msg.durationMs() : 180000L;
            return new TrackMetadata(
                    msg.trackId() != null && !msg.trackId().isBlank() ? msg.trackId().trim() : "trk_" + System.currentTimeMillis(),
                    msg.trackTitle() != null ? msg.trackTitle() : "Streaming Track",
                    msg.trackArtist() != null ? msg.trackArtist() : "Audius Artist",
                    duration,
                    null,
                    "Music",
                    safeArtwork,
                    safeUrl
            );
        }
        return null;
    }

    private void handleSkipTrack(String roomId, String userId) {
        Optional<QueuedTrack> next = roomService.skipTrack(roomId, userId);
        Room room = roomService.getRoomOrThrow(roomId);
        if (next.isPresent()) {
            broadcastSyncState(roomId, room);
        }
        broadcastQueue(roomId, room);
    }

    private void handleRemoveQueuedTrack(String roomId, String userId, String queueId) {
        roomService.removeQueuedTrack(roomId, userId, queueId);
        Room room = roomService.getRoomOrThrow(roomId);
        broadcastQueue(roomId, room);
    }

    private void broadcastQueue(String roomId, Room room) {
        roomEventPublisher.publishToRoom(roomId, MuzeMessage.queueUpdatedFromRoom(room));
    }
}
