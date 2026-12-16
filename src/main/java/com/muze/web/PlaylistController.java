package com.muze.web;

import com.muze.service.PlaylistService;
import com.muze.service.security.JwtAuthenticationFilter;
import com.muze.web.dto.playlist.AddPlaylistTrackRequest;
import com.muze.web.dto.playlist.CreatePlaylistRequest;
import com.muze.web.dto.playlist.PlaylistDetailDto;
import com.muze.web.dto.playlist.PlaylistSummaryDto;
import com.muze.web.dto.playlist.PlaylistTrackDto;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/playlists")
@CrossOrigin(origins = "*")
public class PlaylistController {

    private final PlaylistService playlistService;

    public PlaylistController(PlaylistService playlistService) {
        this.playlistService = playlistService;
    }

    @GetMapping
    public ResponseEntity<List<PlaylistSummaryDto>> listMyPlaylists(
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        UUID userId = requireAuthenticatedUserId(authentication, httpRequest);
        return ResponseEntity.ok(playlistService.getUserPlaylists(userId));
    }

    @PostMapping
    public ResponseEntity<PlaylistSummaryDto> createPlaylist(
            @Valid @RequestBody CreatePlaylistRequest request,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        UUID userId = requireAuthenticatedUserId(authentication, httpRequest);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(playlistService.createPlaylist(userId, request.name()));
    }

    @GetMapping("/{playlistId}")
    public ResponseEntity<PlaylistDetailDto> getPlaylist(
            @PathVariable UUID playlistId,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        UUID userId = requireAuthenticatedUserId(authentication, httpRequest);
        return ResponseEntity.ok(playlistService.getPlaylistDetail(userId, playlistId));
    }

    @PostMapping("/{playlistId}/tracks")
    public ResponseEntity<PlaylistTrackDto> addTrack(
            @PathVariable UUID playlistId,
            @Valid @RequestBody AddPlaylistTrackRequest request,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        UUID userId = requireAuthenticatedUserId(authentication, httpRequest);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(playlistService.addTrackToPlaylist(userId, playlistId, request));
    }

    @DeleteMapping("/{playlistId}/tracks/{trackEntryId}")
    public ResponseEntity<Void> removeTrack(
            @PathVariable UUID playlistId,
            @PathVariable UUID trackEntryId,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        UUID userId = requireAuthenticatedUserId(authentication, httpRequest);
        playlistService.removeTrackFromPlaylist(userId, playlistId, trackEntryId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{playlistId}")
    public ResponseEntity<Void> deletePlaylist(
            @PathVariable UUID playlistId,
            Authentication authentication,
            HttpServletRequest httpRequest
    ) {
        UUID userId = requireAuthenticatedUserId(authentication, httpRequest);
        playlistService.deletePlaylist(userId, playlistId);
        return ResponseEntity.noContent().build();
    }

    private static UUID requireAuthenticatedUserId(Authentication authentication, HttpServletRequest httpRequest) {
        boolean isAuthenticated = authentication != null
                && authentication.isAuthenticated()
                && !"anonymousUser".equals(authentication.getPrincipal());

        if (!isAuthenticated || httpRequest == null) {
            throw new UnauthorizedException("Authentication is required to manage playlists.");
        }

        Object attr = httpRequest.getAttribute(JwtAuthenticationFilter.ATTR_AUTHENTICATED_USER_ID);
        if (!(attr instanceof String rawId) || rawId.isBlank()) {
            throw new UnauthorizedException("Valid user identity token is required.");
        }

        try {
            return UUID.fromString(rawId.trim());
        } catch (IllegalArgumentException e) {
            throw new UnauthorizedException("Invalid user identity in token.");
        }
    }

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<Map<String, String>> handleUnauthorized(UnauthorizedException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(errorBody(e.getMessage(), "Authentication required"));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, String>> handleForbidden(SecurityException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorBody(e.getMessage(), "Access denied"));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(NoSuchElementException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage(), "Playlist not found"));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Map<String, String>> handleBadRequest(Exception e) {
        String message = (e instanceof MethodArgumentTypeMismatchException) ? "Invalid identifier format" : e.getMessage();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorBody(message, "Invalid request"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidationErrors(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getDefaultMessage())
                .filter(msg -> msg != null && !msg.isBlank())
                .findFirst()
                .orElse("Invalid input");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorBody(message, "Invalid input"));
    }

    private static Map<String, String> errorBody(String message, String fallback) {
        return Map.of("error", (message != null && !message.isBlank()) ? message : fallback);
    }

    private static class UnauthorizedException extends RuntimeException {
        UnauthorizedException(String message) {
            super(message);
        }
    }
}
