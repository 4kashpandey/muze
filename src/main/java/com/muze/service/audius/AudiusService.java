package com.muze.service.audius;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.domain.model.TrackMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Service integrating with the Audius decentralized audio network.
 * Provides live search, trending music discovery, and stream URL resolution.
 * Control plane traffic is cached in-memory to prevent rate-limiting.
 * Audio bytes stream directly from decentralized IPFS/CDN nodes to client browsers.
 */
@Service
public class AudiusService {

    private static final Logger log = LoggerFactory.getLogger(AudiusService.class);
    private static final String AUDIUS_API_BASE = "https://api.audius.co/v1";
    private static final String APP_NAME = "muze";
    private static final Duration CACHE_TTL = Duration.ofMinutes(15);
    private static final int MAX_QUERY_CACHE_SIZE = 500;
    private static final int MAX_TRACK_CACHE_SIZE = 1000;

    private static final String REDIS_QUERY_PREFIX = "muze:audius:query:";
    private static final String REDIS_TRACK_PREFIX = "muze:audius:track:";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;
    private final boolean redisEnabled;

    // Local fallback cache for query results and track lookups
    private final Map<String, CacheItem<List<TrackMetadata>>> queryCache = new ConcurrentHashMap<>();
    private final Map<String, CacheItem<TrackMetadata>> trackCache = new ConcurrentHashMap<>();

    private record CacheItem<T>(T data, Instant expiresAt) {
        boolean isExpired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    public AudiusService() {
        this(new ObjectMapper(), null, false);
    }

    public AudiusService(ObjectMapper objectMapper) {
        this(objectMapper, null, false);
    }

    @Autowired
    public AudiusService(
            ObjectMapper objectMapper,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Value("${muze.redis.enabled:false}") boolean redisEnabled
    ) {
        this.objectMapper = (objectMapper != null) ? objectMapper : new ObjectMapper();
        this.redisTemplate = redisTemplate;
        this.redisEnabled = redisEnabled && redisTemplate != null;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(4));
        requestFactory.setReadTimeout(Duration.ofSeconds(6));

        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .baseUrl(AUDIUS_API_BASE)
                .build();
    }
    

    /**
     * Searches Audius for tracks matching the query string.
     */
    public List<TrackMetadata> searchTracks(String query, int limit) {
        if (query == null || query.trim().length() < 2) {
            return Collections.emptyList();
        }

        String normalizedKey = query.trim().toLowerCase() + ":" + limit;
        List<TrackMetadata> cached = getCachedQuery(normalizedKey);
        if (cached != null) {
            return cached;
        }

        try {
            String response = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/tracks/search")
                            .queryParam("query", query.trim())
                            .queryParam("app_name", APP_NAME)
                            .queryParam("limit", Math.min(limit, 30))
                            .build())
                    .retrieve()
                    .body(String.class);

            List<TrackMetadata> results = parseTracksResponse(response);
            putCachedQuery(normalizedKey, results);

            return results;
        } catch (Exception e) {
            log.warn("Audius search failed for query [{}]: {}", query, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Fetches trending tracks from Audius for initial catalog view.
     */
    public List<TrackMetadata> getTrendingTracks(int limit) {
        String key = "trending:" + limit;
        List<TrackMetadata> cached = getCachedQuery(key);
        if (cached != null) {
            return cached;
        }

        try {
            String response = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/tracks/trending")
                            .queryParam("app_name", APP_NAME)
                            .queryParam("limit", Math.min(limit, 30))
                            .build())
                    .retrieve()
                    .body(String.class);

            List<TrackMetadata> results = parseTracksResponse(response);

            putCachedQuery(key, results);
            return results;
        } catch (Exception e) {
            log.warn("Audius trending fetch failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Resolves metadata for a specific track by its Audius ID.
     */
    public Optional<TrackMetadata> getTrackById(String trackId) {
        if (trackId == null || trackId.isBlank()) {
            return Optional.empty();
        }

        TrackMetadata cached = getCachedTrack(trackId);
        if (cached != null) {
            return Optional.of(cached);
        }

        try {
            String response = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/tracks/{id}")
                            .queryParam("app_name", APP_NAME)
                            .build(trackId))
                    .retrieve()
                    .body(String.class);

            JsonNode root = objectMapper.readTree(response);
            JsonNode data = root.path("data");
            if (data.isMissingNode() || data.isNull()) {
                return Optional.empty();
            }

            TrackMetadata track = parseSingleTrack(data);
            if (track != null) {
                putCachedTrack(trackId, track);
                return Optional.of(track);
            }
        } catch (Exception e) {
            log.warn("Failed to fetch Audius track [{}]: {}", trackId, e.getMessage());
        }

        return Optional.empty();
    }

    private List<TrackMetadata> getCachedQuery(String key) {
        if (redisEnabled) {
            try {
                String json = redisTemplate.opsForValue().get(REDIS_QUERY_PREFIX + key);
                if (json != null && !json.isBlank()) {
                    return objectMapper.readValue(json, new TypeReference<>() {});
                }
            } catch (Exception e) {
                log.debug("Redis query cache read fallback for [{}]: {}", key, e.getMessage());
            }
        }
        CacheItem<List<TrackMetadata>> cached = queryCache.get(key);
        return (cached != null && !cached.isExpired()) ? cached.data() : null;
    }

    private void putCachedQuery(String key, List<TrackMetadata> results) {
        if (redisEnabled) {
            try {
                String json = objectMapper.writeValueAsString(results);
                redisTemplate.opsForValue().set(REDIS_QUERY_PREFIX + key, json, CACHE_TTL);
                return;
            } catch (Exception e) {
                log.debug("Redis query cache write fallback for [{}]: {}", key, e.getMessage());
            }
        }
        if (queryCache.size() > MAX_QUERY_CACHE_SIZE) {
            queryCache.clear();
        }
        queryCache.put(key, new CacheItem<>(results, Instant.now().plus(CACHE_TTL)));
    }

    private TrackMetadata getCachedTrack(String trackId) {
        if (redisEnabled) {
            try {
                String json = redisTemplate.opsForValue().get(REDIS_TRACK_PREFIX + trackId);
                if (json != null && !json.isBlank()) {
                    return objectMapper.readValue(json, TrackMetadata.class);
                }
            } catch (Exception e) {
                log.debug("Redis track cache read fallback for [{}]: {}", trackId, e.getMessage());
            }
        }
        CacheItem<TrackMetadata> cached = trackCache.get(trackId);
        return (cached != null && !cached.isExpired()) ? cached.data() : null;
    }

    private void putCachedTrack(String trackId, TrackMetadata track) {
        if (redisEnabled) {
            try {
                String json = objectMapper.writeValueAsString(track);
                redisTemplate.opsForValue().set(REDIS_TRACK_PREFIX + trackId, json, CACHE_TTL);
                return;
            } catch (Exception e) {
                log.debug("Redis track cache write fallback for [{}]: {}", trackId, e.getMessage());
            }
        }
        if (trackCache.size() > MAX_TRACK_CACHE_SIZE) {
            trackCache.clear();
        }
        trackCache.put(trackId, new CacheItem<>(track, Instant.now().plus(CACHE_TTL)));
    }

    private List<TrackMetadata> parseTracksResponse(String jsonResponse) {
        if (jsonResponse == null || jsonResponse.isBlank()) {
            return Collections.emptyList();
        }

        try {
            JsonNode root = objectMapper.readTree(jsonResponse);
            JsonNode dataArray = root.path("data");
            if (!dataArray.isArray()) {
                return Collections.emptyList();
            }

            List<TrackMetadata> tracks = new ArrayList<>();
            for (JsonNode node : dataArray) {
                TrackMetadata track = parseSingleTrack(node);
                if (track != null) {
                    tracks.add(track);
                }
            }
            return tracks;
        } catch (Exception e) {
            log.error("Failed to parse Audius JSON response", e);
            return Collections.emptyList();
        }
    }

    private TrackMetadata parseSingleTrack(JsonNode node) {
        try {
            String id = node.path("id").asText();
            String title = node.path("title").asText("Untitled");
            String artist = node.path("user").path("name").asText("Unknown Artist");
            long durationSec = node.path("duration").asLong(180L);
            long durationMs = durationSec * 1000L;

            String artworkUrl = null;
            JsonNode artworkNode = node.path("artwork");
            if (artworkNode.isObject()) {
                if (artworkNode.has("480x480")) {
                    artworkUrl = artworkNode.path("480x480").asText();
                } else if (artworkNode.has("150x150")) {
                    artworkUrl = artworkNode.path("150x150").asText();
                }
            }

            String streamUrl = AUDIUS_API_BASE + "/tracks/" + id + "/stream?app_name=" + APP_NAME;

            return new TrackMetadata(
                    id,
                    title,
                    artist,
                    durationMs,
                    null,
                    "Audius",
                    artworkUrl,
                    streamUrl
            );
        } catch (Exception e) {
            log.debug("Skipping malformed track node: {}", e.getMessage());
            return null;
        }
    }
}