package com.muze.web;

import com.muze.domain.model.PlaybackStatus;
import com.muze.domain.model.TrackMetadata;
import com.muze.domain.model.User;
import com.muze.domain.repository.PlaylistRepository;
import com.muze.domain.repository.UserRepository;
import com.muze.service.RoomService;
import com.muze.service.security.JwtService;
import com.muze.web.dto.playlist.PlaylistDetailDto;
import com.muze.web.dto.playlist.PlaylistSummaryDto;
import com.muze.web.dto.playlist.PlaylistTrackDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlaylistIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlaylistRepository playlistRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private RoomService roomService;

    private RestClient client;
    private User userA;
    private User userB;
    private String jwtA;
    private String jwtB;

    @BeforeEach
    void setUp() {
        playlistRepository.deleteAll();
        userRepository.deleteAll();

        userA = userRepository.save(new User("playlist_host", "host_pl@muze.io", "hashed"));
        userB = userRepository.save(new User("other_listener", "listener_pl@muze.io", "hashed"));
        jwtA = jwtService.generateToken(userA);
        jwtB = jwtService.generateToken(userB);

        client = RestClient.create("http://localhost:" + port);
    }

    @Test
    @DisplayName("Unauthenticated or tampered JWT requests to playlist APIs return 401 Unauthorized")
    void testUnauthenticatedAndInvalidTokenRejected() {
        assertThrows(HttpClientErrorException.Unauthorized.class, () ->
                client.get().uri("/api/v1/playlists").retrieve().toBodilessEntity()
        );

        assertThrows(HttpClientErrorException.Unauthorized.class, () ->
                client.post().uri("/api/v1/playlists")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer invalid.jwt.token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("name", "Hacked"))
                        .retrieve()
                        .toBodilessEntity()
        );
    }

    @Test
    @DisplayName("Users can manage tracks cleanly without position collisions while other users get 403 Forbidden")
    void testOwnershipIsolationOrderingAndXssGuard() {
        PlaylistSummaryDto created = client.post().uri("/api/v1/playlists")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "Night Drive"))
                .retrieve()
                .body(PlaylistSummaryDto.class);

        assertNotNull(created);
        UUID plId = created.id();

        PlaylistTrackDto t0 = addTrack(jwtA, plId, "trk_0", "Track Zero");
        PlaylistTrackDto t1 = addTrack(jwtA, plId, "trk_1", "Track One");
        PlaylistTrackDto t2 = addTrack(jwtA, plId, "trk_2", "Track Two");

        // Reject unsafe or non-allowlisted stream URL schemes & hosts
        assertThrows(HttpClientErrorException.BadRequest.class, () ->
                client.post().uri("/api/v1/playlists/{id}/tracks", plId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("trackId", "bad", "title", "Bad", "streamUrl", "javascript:alert(1)"))
                        .retrieve()
                        .toBodilessEntity()
        );
        assertThrows(HttpClientErrorException.BadRequest.class, () ->
                client.post().uri("/api/v1/playlists/{id}/tracks", plId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("trackId", "bad2", "title", "Bad Host", "streamUrl", "https://evil.example.com/phish.mp3"))
                        .retrieve()
                        .toBodilessEntity()
        );
        assertThrows(HttpClientErrorException.BadRequest.class, () ->
                client.post().uri("/api/v1/playlists/{id}/tracks", plId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("trackId", "bad3", "title", "HTTP Mixed", "streamUrl", "http://api.audius.co/v1/tracks/bad3/stream"))
                        .retrieve()
                        .toBodilessEntity()
        );

        // Delete middle track (t1) then add t3 -> position must advance without colliding with t2
        client.delete().uri("/api/v1/playlists/{pid}/tracks/{tid}", plId, t1.id())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                .retrieve()
                .toBodilessEntity();

        PlaylistTrackDto t3 = addTrack(jwtA, plId, "trk_3", "Track Three");
        assertTrue(t3.position() > t2.position());

        PlaylistDetailDto detail = client.get().uri("/api/v1/playlists/{id}", plId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                .retrieve()
                .body(PlaylistDetailDto.class);

        assertNotNull(detail);
        assertEquals(List.of("trk_0", "trk_2", "trk_3"), detail.tracks().stream().map(PlaylistTrackDto::trackId).toList());

        // User B cannot view, add to, or delete User A's playlist (IDOR blocked with 403)
        assertThrows(HttpClientErrorException.Forbidden.class, () ->
                client.get().uri("/api/v1/playlists/{id}", plId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtB)
                        .retrieve()
                        .toBodilessEntity()
        );

        assertThrows(HttpClientErrorException.Forbidden.class, () ->
                addTrack(jwtB, plId, "trk_x", "Hijack")
        );

        assertThrows(HttpClientErrorException.Forbidden.class, () ->
                client.delete().uri("/api/v1/playlists/{id}", plId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtB)
                        .retrieve()
                        .toBodilessEntity()
        );
    }

    @Test
    @DisplayName("Queuing & streaming playlist into a room enforces membership, host authority, pre-roll, and 50-track cap")
    void testRoomBatchQueueAuthorizationPrerollAndQueueCap() {
        PlaylistSummaryDto pl = client.post().uri("/api/v1/playlists")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("name", "Roadtrip"))
                .retrieve()
                .body(PlaylistSummaryDto.class);
        assertNotNull(pl);

        var room = roomService.createRoom("Playlist Room", userA.getId().toString(), userA.getUsername(), null, true, null);
        String roomId = room.getRoomId();

        try {
            // Empty playlist returns 400
            assertThrows(HttpClientErrorException.BadRequest.class, () ->
                    client.post().uri("/api/v1/rooms/{rid}/queue-playlist/{pid}", roomId, pl.id())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                            .retrieve()
                            .toBodilessEntity()
            );

            addTrack(jwtA, pl.id(), "s1", "First Song");
            addTrack(jwtA, pl.id(), "s2", "Second Song");
            addTrack(jwtA, pl.id(), "s3", "Third Song");

            // User B owns a playlist too, tries queuing before joining the room -> 403 Forbidden
            PlaylistSummaryDto plB = client.post().uri("/api/v1/playlists")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtB)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("name", "Listener Mix"))
                    .retrieve()
                    .body(PlaylistSummaryDto.class);
            assertNotNull(plB);
            addTrack(jwtB, plB.id(), "b1", "Listener Song");

            assertThrows(HttpClientErrorException.Forbidden.class, () ->
                    client.post().uri("/api/v1/rooms/{rid}/queue-playlist/{pid}", roomId, plB.id())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtB)
                            .retrieve()
                            .toBodilessEntity()
            );

            // Once User B joins as LISTENER, queuing without autoplayFirst succeeds, but autoplayFirst=true is 403
            roomService.joinRoom(roomId, userB.getId().toString(), userB.getUsername(), false);

            assertThrows(HttpClientErrorException.Forbidden.class, () ->
                    client.post().uri("/api/v1/rooms/{rid}/queue-playlist/{pid}?autoplayFirst=true", roomId, plB.id())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtB)
                            .retrieve()
                            .toBodilessEntity()
            );

            ResponseEntity<Map<String, Object>> listenerQueueResp = client.post()
                    .uri("/api/v1/rooms/{rid}/queue-playlist/{pid}", roomId, plB.id())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtB)
                    .retrieve()
                    .toEntity(new ParameterizedTypeReference<>() {});
            assertEquals(1, listenerQueueResp.getBody().get("addedCount"));

            // Host streams their playlist now (starts s1 with pre-roll, queues s2 & s3 after existing b1)
            ResponseEntity<Map<String, Object>> hostStreamResp = client.post()
                    .uri("/api/v1/rooms/{rid}/queue-playlist/{pid}?autoplayFirst=true", roomId, pl.id())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                    .retrieve()
                    .toEntity(new ParameterizedTypeReference<>() {});

            assertEquals(2, hostStreamResp.getBody().get("addedCount"));
            assertEquals(true, hostStreamResp.getBody().get("startedPlayback"));

            var updatedRoom = roomService.getRoomOrThrow(roomId);
            assertEquals("s1", updatedRoom.getCurrentTrackId());
            assertEquals(PlaybackStatus.PLAYING, updatedRoom.getTimeline().status());
            assertEquals(3, updatedRoom.getQueueSize());

            // Fill queue to 49/50, then batch-queue a 3-track playlist -> adds 1, skips 2
            TrackMetadata filler = new TrackMetadata("f", "Filler", "Artist", 120000L, null, "Pop", null, "https://cdn/f.mp3");
            while (roomService.getRoomOrThrow(roomId).getQueueSize() < 49) {
                roomService.enqueueTrack(roomId, userA.getId().toString(), filler, userA.getUsername());
            }

            ResponseEntity<Map<String, Object>> cappedResp = client.post()
                    .uri("/api/v1/rooms/{rid}/queue-playlist/{pid}", roomId, pl.id())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                    .retrieve()
                    .toEntity(new ParameterizedTypeReference<>() {});

            assertEquals(1, cappedResp.getBody().get("addedCount"));
            assertEquals(2, cappedResp.getBody().get("skippedCount"));
            assertEquals(50, cappedResp.getBody().get("queueSize"));

            // Autoplaying a multi-track playlist into a full 50-track queue must fail atomically without mutating playback
            long epochBeforeFullAutoplay = roomService.getRoomOrThrow(roomId).getTimeline().epochSequence();
            assertThrows(HttpClientErrorException.BadRequest.class, () ->
                    client.post().uri("/api/v1/rooms/{rid}/queue-playlist/{pid}?autoplayFirst=true", roomId, pl.id())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtA)
                            .retrieve()
                            .toBodilessEntity()
            );
            var afterRejectedAutoplay = roomService.getRoomOrThrow(roomId);
            assertEquals("s1", afterRejectedAutoplay.getCurrentTrackId());
            assertEquals(epochBeforeFullAutoplay, afterRejectedAutoplay.getTimeline().epochSequence());
        } finally {
            roomService.leaveRoom(roomId, userB.getId().toString());
            roomService.leaveRoom(roomId, userA.getId().toString());
        }
    }

    private PlaylistTrackDto addTrack(String jwt, UUID playlistId, String trackId, String title) {
        return client.post().uri("/api/v1/playlists/{id}/tracks", playlistId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "trackId", trackId,
                        "title", title,
                        "artist", "Muze Artist",
                        "durationMs", 180000L,
                        "streamUrl", "https://api.audius.co/v1/tracks/" + trackId + "/stream?app_name=muze"
                ))
                .retrieve()
                .body(PlaylistTrackDto.class);
    }
}
