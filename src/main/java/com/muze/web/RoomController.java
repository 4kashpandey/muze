package com.muze.web;

import com.muze.domain.model.Room;
import com.muze.domain.model.TrackMetadata;
import com.muze.service.ClockSyncService;
import com.muze.service.PlaylistService;
import com.muze.service.RoomService;
import com.muze.service.security.JwtAuthenticationFilter;
import com.muze.web.dto.ActiveRoomSummaryDto;
import com.muze.web.dto.CreateRoomRequest;
import com.muze.web.dto.RoomResponse;
import com.muze.websocket.dto.MuzeMessage;
import com.muze.websocket.pubsub.RoomEventPublisher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/rooms")
@CrossOrigin(origins = "*")
public class RoomController {

    private final RoomService roomService;
    private final PlaylistService playlistService;
    private final RoomEventPublisher roomEventPublisher;
    private final ClockSyncService clockSyncService;

    public RoomController(RoomService roomService) {
        this(roomService, null, null, null);
    }

    @Autowired
    public RoomController(
            RoomService roomService,
            PlaylistService playlistService,
            RoomEventPublisher roomEventPublisher,
            ClockSyncService clockSyncService
    ) {
        this.roomService = roomService;
        this.playlistService = playlistService;
        this.roomEventPublisher = roomEventPublisher;
        this.clockSyncService = clockSyncService;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> createRoom(
            @Valid @RequestBody CreateRoomRequest request,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        boolean isAuthenticated = authentication != null
                && authentication.isAuthenticated()
                && !"anonymousUser".equals(authentication.getPrincipal());

        if (!isAuthenticated) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "error", "Authentication is required to create a room."
            ));
        }

        String effectiveUsername = authentication.getName();

        Object signedUserIdAttr = httpRequest != null
                ? httpRequest.getAttribute(JwtAuthenticationFilter.ATTR_AUTHENTICATED_USER_ID)
                : null;

        String userId;
        if (signedUserIdAttr instanceof String signedUserId && !signedUserId.isBlank()) {
            userId = signedUserId.trim();
        } else if (request.userId() != null && !request.userId().isBlank()) {
            userId = request.userId().trim();
        } else {
            userId = "usr_" + UUID.randomUUID().toString().substring(0, 8);
        }

        boolean isPublic = (request.isPublic() == null) || request.isPublic();
        if (!isPublic && (request.passcode() == null || request.passcode().isBlank())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "Passcode is required when creating a private room."
            ));
        }

        Room room = roomService.createRoom(
                request.name(),
                userId,
                effectiveUsername,
                request.initialTrackId(),
                isPublic,
                request.passcode()
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                "roomId", room.getRoomId(),
                "name", room.getName(),
                "userId", userId,
                "username", effectiveUsername,
                "role", "HOST",
                "isPublic", room.isPublic(),
                "currentTrackId", room.getCurrentTrackId() != null ? room.getCurrentTrackId() : ""
        ));
    }

    @GetMapping("/active")
    public ResponseEntity<List<ActiveRoomSummaryDto>> listActiveRooms() {
        return ResponseEntity.ok(roomService.getActiveRooms());
    }

    @PostMapping("/{roomId}/verify")
    public ResponseEntity<Map<String, Object>> verifyPasscode(
            @PathVariable String roomId,
            @RequestBody Map<String, String> body
    ) {
        String code = body != null ? body.get("passcode") : "";
        boolean valid = roomService.verifyRoomAccess(roomId.trim().toUpperCase(), code);
        return ResponseEntity.ok(Map.of("valid", valid));
    }

    @GetMapping("/{roomId}")
    public ResponseEntity<RoomResponse> getRoom(@PathVariable String roomId) {
        return roomService.getRoom(roomId.trim().toUpperCase())
                .map(room -> ResponseEntity.ok(RoomResponse.fromDomain(room)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/{roomId}/queue-playlist/{playlistId}")
    public ResponseEntity<Map<String, Object>> queuePlaylistIntoRoom(
            @PathVariable String roomId,
            @PathVariable UUID playlistId,
            @RequestParam(defaultValue = "false") boolean autoplayFirst,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        boolean isAuthenticated = authentication != null
                && authentication.isAuthenticated()
                && !"anonymousUser".equals(authentication.getPrincipal());

        if (!isAuthenticated || httpRequest == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "error", "Authentication is required to queue a personal playlist."
            ));
        }

        Object signedUserIdAttr = httpRequest.getAttribute(JwtAuthenticationFilter.ATTR_AUTHENTICATED_USER_ID);
        if (!(signedUserIdAttr instanceof String rawUserId) || rawUserId.isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "error", "Valid signed user identity is required."
            ));
        }

        UUID userUuid;
        try {
            userUuid = UUID.fromString(rawUserId.trim());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "error", "Invalid user identity in token."
            ));
        }

        if (playlistService == null) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "error", "Playlist service is not available."
            ));
        }

        String normalizedRoomId = roomId.trim().toUpperCase();
        List<TrackMetadata> tracks = playlistService.getTracksForRoomQueue(userUuid, playlistId);
        RoomService.EnqueuePlaylistResult result = roomService.enqueuePlaylist(
                normalizedRoomId,
                userUuid.toString(),
                authentication.getName(),
                tracks,
                autoplayFirst
        );

        Room updatedRoom = roomService.getRoomOrThrow(normalizedRoomId);
        if (roomEventPublisher != null) {
            if (result.startedPlayback()) {
                long now = clockSyncService != null ? clockSyncService.getCurrentServerEpochMs() : System.currentTimeMillis();
                roomEventPublisher.publishToRoom(normalizedRoomId, MuzeMessage.syncStateFromRoom(updatedRoom, now));
            }
            roomEventPublisher.publishToRoom(normalizedRoomId, MuzeMessage.queueUpdatedFromRoom(updatedRoom));
        }

        return ResponseEntity.ok(Map.of(
                "addedCount", result.addedTracks().size(),
                "skippedCount", result.skippedCount(),
                "startedPlayback", result.startedPlayback(),
                "queueSize", updatedRoom.getQueueSize()
        ));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, String>> handleForbidden(SecurityException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(NoSuchElementException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, String>> handleBadRequest(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
    }
}