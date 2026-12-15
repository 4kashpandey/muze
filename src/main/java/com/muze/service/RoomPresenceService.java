package com.muze.service;

import com.muze.domain.model.Participant;
import com.muze.domain.model.Room;
import com.muze.domain.repository.RedisRoomRepository;
import com.muze.websocket.SessionRegistry;
import com.muze.websocket.dto.MuzeMessage;
import com.muze.websocket.pubsub.RoomEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Shared Redis presence tracker & reconciliation loop for multi-node deployments.
 * Refreshes active room TTLs on heartbeats, recovers missed ROOM_CLOSED events for local
 * sockets, and evicts ghost participants whose hosting server terminated unexpectedly.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RoomPresenceService {

    private static final Logger log = LoggerFactory.getLogger(RoomPresenceService.class);
    static final String PRESENCE_PREFIX = "muze:presence:";
    static final Duration PRESENCE_TTL = Duration.ofSeconds(60);
    private static final long PRESENCE_GRACE_MS = 60_000L;

    private final StringRedisTemplate redisTemplate;
    private final RedisRoomRepository redisRoomRepository;
    private final RoomService roomService;
    private final SessionRegistry sessionRegistry;
    private final RoomEventPublisher roomEventPublisher;
    private final ClockSyncService clockSyncService;

    public RoomPresenceService(
            StringRedisTemplate redisTemplate,
            RedisRoomRepository redisRoomRepository,
            RoomService roomService,
            SessionRegistry sessionRegistry,
            RoomEventPublisher roomEventPublisher,
            ClockSyncService clockSyncService
    ) {
        this.redisTemplate = redisTemplate;
        this.redisRoomRepository = redisRoomRepository;
        this.roomService = roomService;
        this.sessionRegistry = sessionRegistry;
        this.roomEventPublisher = roomEventPublisher;
        this.clockSyncService = clockSyncService;
    }

    public void markPresent(String roomId, String userId) {
        if (roomId == null || userId == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(presenceKey(roomId, userId), "1", PRESENCE_TTL);
            redisRoomRepository.refreshRoomTtl(roomId);
        } catch (Exception e) {
            log.debug("Failed to refresh Redis presence for user [{}] in room [{}]: {}", userId, roomId, e.getMessage());
        }
    }

    public void clearPresence(String roomId, String userId) {
        if (roomId == null || userId == null) {
            return;
        }
        try {
            redisTemplate.delete(presenceKey(roomId, userId));
        } catch (Exception e) {
            log.debug("Failed to clear Redis presence for user [{}] in room [{}]: {}", userId, roomId, e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void reconcileRoomsAndPresence() {
        try {
            reconcileDeletedLocalRooms();
            reconcileExpiredParticipants();
        } catch (Exception e) {
            log.warn("Room presence reconciliation cycle encountered error: {}", e.getMessage());
        }
    }

    void reconcileDeletedLocalRooms() {
        for (String localRoomId : sessionRegistry.getActiveRoomIds()) {
            if (!redisRoomRepository.existsById(localRoomId)) {
                log.info("Reconciliation: room [{}] no longer exists in Redis; closing local sessions.", localRoomId);
                MuzeMessage closed = MuzeMessage.roomClosed("The lounge session has ended.");
                sessionRegistry.broadcastToRoom(localRoomId, closed);
                sessionRegistry.closeRoomSessions(localRoomId, "Room no longer active");
            }
        }
    }

    void reconcileExpiredParticipants() {
        long now = System.currentTimeMillis();
        for (Room room : redisRoomRepository.findAll()) {
            String roomId = room.getRoomId();
            boolean anyLocallyConnected = false;

            for (Participant p : room.getParticipants()) {
                if (sessionRegistry.hasLocalUserInRoom(roomId, p.userId())) {
                    markPresent(roomId, p.userId());
                    anyLocallyConnected = true;
                    continue;
                }

                Boolean present = redisTemplate.hasKey(presenceKey(roomId, p.userId()));
                boolean pastGrace = (now - p.lastHeartbeatMs()) > PRESENCE_GRACE_MS;
                if (!Boolean.TRUE.equals(present) && pastGrace) {
                    log.info("Reconciliation: pruning expired participant [{}] from room [{}]", p.userId(), roomId);
                    Optional<Participant> newHost = roomService.leaveRoomWithRetry(roomId, p.userId());
                    Optional<Room> remaining = roomService.getRoom(roomId);
                    if (remaining.isPresent()) {
                        Room updated = remaining.get();
                        List<MuzeMessage.ParticipantDto> dtos = updated.getParticipants().stream()
                                .map(part -> new MuzeMessage.ParticipantDto(part.userId(), part.username(), part.role().name()))
                                .toList();
                        roomEventPublisher.publishToRoom(roomId, MuzeMessage.participants(roomId, dtos));
                        if (newHost.isPresent()) {
                            roomEventPublisher.publishToRoom(roomId, MuzeMessage.syncStateFromRoom(updated, clockSyncService.getCurrentServerEpochMs()));
                        }
                    } else {
                        roomEventPublisher.publishRoomClosed(
                                roomId,
                                MuzeMessage.roomClosed("The host disconnected and no authorized members remain. Session ended."),
                                "Room closed: presence expired"
                        );
                        break;
                    }
                }
            }

            if (anyLocallyConnected) {
                redisRoomRepository.refreshRoomTtl(roomId);
            }
        }
    }

    static String presenceKey(String roomId, String userId) {
        return PRESENCE_PREFIX + roomId + ":" + userId;
    }
}
