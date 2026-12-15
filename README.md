# muze. — Distributed Real-Time Synchronized Audio Platform

[![Live Demo](https://img.shields.io/badge/Live%20Demo-muze--7qo0.onrender.com-brightgreen?logo=render&logoColor=white)](https://muze-7qo0.onrender.com)
[![Muze Continuous Integration](https://github.com/4kashpandey/muze/actions/workflows/ci.yml/badge.svg)](https://github.com/4kashpandey/muze/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21%20(Virtual%20Threads)-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.2-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7%20(CAS%20%2B%20Pub%2FSub)-DC382D?logo=redis&logoColor=white)
![Flyway](https://img.shields.io/badge/Flyway-Migrations-CC0200?logo=flyway&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Multi--Stage-2496ED?logo=docker&logoColor=white)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

> **Live Deployment:** **[https://muze-7qo0.onrender.com](https://muze-7qo0.onrender.com)** *(Hosted on Render Free Tier + Neon PostgreSQL — cold starts after 15 minutes of inactivity take ~30–50s.)*

**muze.** is a real-time, multi-user synchronized audio playback platform built with **Java 21 (Virtual Threads)** and **Spring Boot 4**. It supports both single-node in-memory execution and multi-instance horizontal scaling backed by **Redis 7** (atomic Lua Compare-And-Swap state persistence, distributed per-room locks, ordered Pub/Sub fan-out, and TTL-based presence reconciliation) alongside **Flyway**-versioned **PostgreSQL 16** persistence. Clients maintain sub-50 ms playback alignment via **Cristian's clock calibration**, an immutable **anchor timeline**, and closed-loop drift correction.

---

## Table of Contents

- [UI Preview](#ui-preview)
- [Core Engineering Highlights](#core-engineering-highlights)
- [System Architecture](#system-architecture)
- [Synchronization Engine & Protocol](#synchronization-engine--protocol)
- [Concurrency, Backpressure & Fault Tolerance](#concurrency-backpressure--fault-tolerance)
- [Project Structure](#project-structure)
- [REST API & WebSocket Protocol](#rest-api--websocket-protocol)
- [Getting Started & Multi-Node Verification](#getting-started--multi-node-verification)
- [Testing & CI/CD](#testing--cicd)
- [Performance & Load Testing (k6)](#performance--load-testing-k6)
- [Operational Notes & Roadmap](#operational-notes--roadmap)

---

## UI Preview

### Synchronized Player & Live Telemetry (Desktop)
Real-time telemetry (`RTT Latency`, `Clock Skew Θ`, `Sync Drift Δ`, `Phase Lock`, and drift correction `Nudges`), shared FIFO queue, and catalog search inside an active room:

<p align="center">
  <img src="docs/images/player-telemetry-desktop.png" alt="Muze Desktop Synchronized Player and Live Telemetry" width="900">
</p>

### Authentication & Room Discovery (Desktop & Mobile)

| Authentication & Guest Entry (Desktop) | Active Rooms Directory (Mobile) |
| :---: | :---: |
| <img src="docs/images/auth-desktop.png" alt="Muze Authentication and Guest Entry Screen" width="600"> | <img src="docs/images/lounges-mobile.jpeg" alt="Muze Active Rooms Mobile View" width="240"> |

---

## Core Engineering Highlights

- **Anchor-Based Timeline & Pre-Roll Buffer:** Instead of continuous server polling, `Room` maintains an immutable `AnchorTimeline` snapshot (`anchorPositionMs`, `anchorServerTimeMs`, `playbackRate`, `status`, `epochSequence`). Servers broadcast state transitions only (`PLAY`, `PAUSE`, `SEEK`, `SELECT_TRACK`), while clients extrapolate exact track position locally. Track switches and queue advances inject a **1.5s pre-roll buffer** (`TRACK_PREROLL_MS = 1500`) so initial buffering does not clip track intros.
- **Cristian's Clock Calibration:** On WebSocket connect (and every 30s), `ClockSyncManager` dispatches 5 `CLOCK_SYNC_REQUEST` probes spaced 100ms apart and selects the lowest-RTT sample to filter jitter and estimate clock offset $\theta$.
- **Closed-Loop Drift Correction:** Every 300ms, `AudioDriftEngine` compares `<audio>.currentTime` against expected server position (`< 50ms`: no adjustment; `50–200ms`: tempo nudge `1.03x`/`0.97x`; `200–400ms`: `1.05x`/`0.95x`; `> 400ms`: hard seek with a 3s cooldown).
- **Dual-Mode Room Persistence & Atomic Lua CAS:** Feature-flagged via `muze.redis.enabled`. Defaults to lock-free `InMemoryRoomRepository` for single-node dev; when `true`, `RedisRoomRepository` persists `RoomSnapshot` JSON (with SHA-256 salted private passcodes and nanosecond participant join ordering) using Redis **Lua Compare-And-Swap (`SAVE_CAS_SCRIPT`, `DELETE_CAS_SCRIPT`)** to reject stale writes after lease expiry and prevent deleted rooms from being recreated.
- **Distributed Per-Room Locking & Ordered Pub/Sub:** `RedisRoomLockManager` coordinates cross-node mutations using `SET NX EX` (3s lease, 2s wait timeout, Lua token-checked unlock) and maps lock contention to HTTP `503` / CAS conflicts to HTTP `409`. State transitions publish to `muze:room:events` (`RedisRoomEventPublisher` with transient retry) and are dispatched sequentially on a dedicated single-thread executor (`RedisConfig`).
- **Presence Reconciliation & Disconnect Fencing:** `RoomPresenceService` tracks active connections via `muze:presence:{roomId}:{userId}` (60s TTL refreshed by heartbeats and active room TTL extension), recovers missed `ROOM_CLOSED` events, and promotes surviving verified listeners if a host node crashes. `MuzeWebSocketHandler` serializes per-participant reconnect/disconnect transitions under 256 lock stripes and fences deferred cleanups with monotonic generation tokens (`PendingDisconnectKey`).
- **Flyway Schema Governance & Security Hardening:** Database schema evolution is managed via Flyway (`V1__create_users_table.sql`) with `spring.jpa.hibernate.ddl-auto: validate` across H2 (PostgreSQL compatibility mode) and PostgreSQL 16. JWT signing enforces a 32+ byte secret in `prod`, `MuzeHandshakeInterceptor` prevents client `userId` / `isGuest` spoofing and enforces private-room passcodes (`403`), and `StreamUrlValidator` blocks HTTP downgrades, protocol-relative/backslash URLs, control characters, and encoded path traversal (`%2e`, `%2f`, `%5c`, `%25`).

---

## System Architecture

```mermaid
flowchart LR
    subgraph Clients["Client Browsers"]
        UI["SPA Client (index.html + app.js)\nEpoch & Queue Revision Guards"]
        CS["ClockSyncManager\n(Cristian's Algorithm)"]
        DE["AudioDriftEngine\n(Closed-Loop 300ms)"]
        WSC["MuzeWebSocketClient\n(10s Heartbeat + Reconnect)"]
        UI --> WSC
        CS --> WSC
        DE --> CS
    end

    subgraph Cluster["Stateless App Nodes (Java 21 Virtual Threads · Spring Boot 4.1.2)"]
        SEC["SecurityFilterChain + JwtAuthenticationFilter"]
        REST["REST Controllers\nAuthController · RoomController · AudiusController"]
        WSH["MuzeHandshakeInterceptor + MuzeWebSocketHandler\n(Participant Lock Stripes + Generation Fencing)"]
        SR["SessionRegistry\n(ConcurrentWebSocketSessionDecorator 256 KB)"]
        SVC["Services\nRoomService · RoomPresenceService · ClockSyncService\nAuthService · AudiusService · StreamUrlValidator"]
        ADAPT["State & Event Adapters\nLocal (InMemory / LocalLock / LocalEvent)\nOR Redis (Lua CAS / RedisLock / PubSub)"]
        ACT["Actuator + Micrometer\n(/actuator/health, /prometheus)"]

        SEC --> REST
        REST --> SVC
        WSH --> SR
        WSH --> SVC
        SVC --> ADAPT
        SVC --> ACT
    end

    subgraph Infra["Distributed State, Persistence & Media"]
        REDIS[("Redis 7 (Optional Cluster Mode)\nLua CAS Snapshots · SET NX Locks\nOrdered Pub/Sub · Presence TTL")]
        DB[("PostgreSQL 16 (Flyway V1)\nH2 File DB in Local Dev")]
        AUD["Audius Network\n(api.audius.co/v1 + CDN)"]
    end

    WSC <-->|"WebSocket (/ws)"| WSH
    UI -->|"HTTPS REST (/api/v1/*)"| SEC
    ADAPT -->|"muze.redis.enabled=true"| REDIS
    SVC -->|"Spring Data JPA + Flyway validate"| DB
    SVC -->|"RestClient (15m TTL Cache)"| AUD
    UI -.->|"Direct Audio Stream (Zero Server Egress)"| AUD
```

---

## Synchronization Engine & Protocol

### 1. Dead-Reckoning Timeline Equation

Rather than streaming continuous position ticks, `AnchorTimeline` stores an immutable snapshot $(P_0, t_0, r, \text{status}, \text{epoch})$ and evaluates track position at server timestamp $t_{\text{server}}$ as:

$$P(t) = \begin{cases} P_0 + \max(0, t_{\text{server}} - t_0) \times r & \text{if status} = \text{PLAYING} \\ P_0 & \text{if status} = \text{PAUSED} \end{cases}$$

*(On track switch or queue skip, $t_0$ includes a `1,500 ms` pre-roll lead time so $\max(0, t_{\text{server}} - t_0)$ remains at `0:00` during initial browser buffering.)*

### 2. Multi-Node Playback & Pub/Sub Flow

```mermaid
sequenceDiagram
    autonumber
    actor Host as Host Browser (Node A)
    actor Listener as Listener Browser (Node B)
    participant WSA as MuzeWebSocketHandler (Node A)
    participant RS as RoomService + Redis (Lock + Lua CAS)
    participant PS as Redis Pub/Sub (Ordered Dispatch)
    participant WSB as RedisRoomEventSubscriber (Node B)

    Listener->>WSB: HTTP Upgrade /ws?roomId=ABC123&token=...&passcode=...
    Note over WSB: Validates room (404), passcode (403), JWT signature & presence key

    loop Burst of 5 Probes (every 100ms, repeated every 30s)
        Listener->>WSB: CLOCK_SYNC_REQUEST (t0)
        WSB-->>Listener: CLOCK_SYNC_RESPONSE (t0, tServer)
        Note over Listener: Selects min-RTT sample -> theta = (tServer + RTT/2) - t1
    end

    Host->>WSA: COMMAND_PLAY
    WSA->>RS: Acquire RoomLock -> authority check -> timeline(PLAY) -> Lua CAS save (ver+1)
    WSA->>PS: publishToRoom(SYNC_STATE with anchorPositionMs, anchorServerTimeMs, epochSequence)
    PS-->>WSA: Local SessionRegistry fan-out
    PS-->>WSB: Remote SessionRegistry fan-out
    WSA-->>Host: SYNC_STATE
    WSB-->>Listener: SYNC_STATE (client ignores stale epochSequence < lastSyncEpoch)

    loop Every 300ms (AudioDriftEngine)
        Note over Listener: delta = actualMs - targetMs | <50ms: IN_SYNC | 50-400ms: tempo nudge | >400ms: hard seek
    end
```

---

## Concurrency, Backpressure & Fault Tolerance

| Engineering Challenge | Mechanism | Implementation |
| :--- | :--- | :--- |
| **Multi-Node State Races** | Optimistic Lua CAS save & delete (`SAVE_CAS_SCRIPT`, `DELETE_CAS_SCRIPT`) rejecting stale versions (`409 Conflict`) and absent-key resurrection | [RedisRoomRepository.java](src/main/java/com/muze/domain/repository/RedisRoomRepository.java) |
| **Distributed Mutual Exclusion** | `SET NX EX` per-room lock (3s lease, 2s wait) with Lua token-checked unlock and isolated unlock failure logging; maps lock waits to `503` | [RedisRoomLockManager.java](src/main/java/com/muze/service/lock/RedisRoomLockManager.java), [LocalRoomLockManager.java](src/main/java/com/muze/service/lock/LocalRoomLockManager.java) |
| **Event Ordering Across Nodes** | Single-thread `RedisMessageListenerContainer` executor + client `epochSequence` and snapshot `revision` guards | [RedisConfig.java](src/main/java/com/muze/config/RedisConfig.java), [MuzeMessage.java](src/main/java/com/muze/websocket/dto/MuzeMessage.java), [app.js](src/main/resources/static/js/app.js) |
| **Disconnect Retry & Reconnect Fencing** | Bounded `pendingDisconnects` queue retried on lock/CAS conflicts, per-`(roomId, userId)` 256-stripe lifecycle lock, and generation tokens | [MuzeWebSocketHandler.java](src/main/java/com/muze/websocket/MuzeWebSocketHandler.java), [RoomService.java](src/main/java/com/muze/service/RoomService.java) |
| **Crashed-Node Ghost Hosts** | 60s Redis presence TTL refreshed by heartbeats + 15s reconciler closing orphaned local rooms and promoting surviving hosts | [RoomPresenceService.java](src/main/java/com/muze/service/RoomPresenceService.java) |
| **Slow Consumer OOM & Frame Collision** | `ConcurrentWebSocketSessionDecorator` (**256 KB** buffer cap, **5,000 ms** timeout) on all outgoing session frames | [SessionRegistry.java](src/main/java/com/muze/websocket/SessionRegistry.java) |
| **Stream, Artwork & Auth Security** | BCrypt(`10`), 32+ byte `JWT_SECRET` in `prod`, signed `/ws` JWT checks, private-room salted passcodes, strict URL traversal/authority sanitization | [JwtService.java](src/main/java/com/muze/service/security/JwtService.java), [MuzeHandshakeInterceptor.java](src/main/java/com/muze/websocket/MuzeHandshakeInterceptor.java), [StreamUrlValidator.java](src/main/java/com/muze/service/StreamUrlValidator.java) |
| **Container & Runtime Efficiency** | Java 21 Virtual Threads (`spring.threads.virtual.enabled=true`) + G1GC (`-XX:MaxRAMPercentage=65.0`) + Flyway schema validation | [application.yml](src/main/resources/application.yml), [Dockerfile](Dockerfile), [V1__create_users_table.sql](src/main/resources/db/migration/V1__create_users_table.sql) |

---

## Project Structure

```text
muze/
├── .github/workflows/
│   └── ci.yml                               # GitHub Actions CI (JUnit 5 suite + Docker Buildx check)
├── src/main/java/com/muze/
│   ├── MuzeApplication.java                 # Spring Boot entry point
│   ├── config/
│   │   ├── JacksonConfig.java               # Primary ObjectMapper configuration
│   │   ├── RedisConfig.java                 # Single-threaded Pub/Sub dispatch & @EnableScheduling (redis.enabled=true)
│   │   ├── SecurityConfig.java              # Stateless SecurityFilterChain, CORS, BCryptPasswordEncoder(10)
│   │   └── WebSocketConfig.java             # Registers /ws endpoint and handshake interceptor
│   ├── domain/
│   │   ├── model/                           # AnchorTimeline, Room, RoomSnapshot, Participant, ParticipantRole,
│   │   │                                    # PlaybackStatus, TrackMetadata, QueuedTrack, User (@Entity)
│   │   └── repository/                      # RoomRepository, InMemoryRoomRepository, RedisRoomRepository (Lua CAS),
│   │                                        # ConcurrentRoomModificationException, UserRepository (JPA)
│   ├── service/
│   │   ├── ClockSyncService.java            # Authoritative epoch clock + Micrometer probe counter
│   │   ├── RoomPresenceService.java         # Shared Redis presence TTL tracker & crashed-node reconciler
│   │   ├── RoomService.java                 # Locked room lifecycle, authority checks, FIFO queue, disconnect retries
│   │   ├── StreamUrlValidator.java          # Stream host allowlist, traversal/control-char/authority sanitization
│   │   ├── audius/AudiusService.java        # RestClient integration + 15m TTL caches
│   │   ├── lock/                            # RoomLockManager, LocalRoomLockManager, RedisRoomLockManager, RoomLockTimeoutException
│   │   └── security/                        # AuthService, JwtService, JwtAuthenticationFilter
│   ├── web/
│   │   ├── AuthController.java              # /api/v1/auth (register, login, me)
│   │   ├── RoomController.java              # /api/v1/rooms (create, active, verify, get; 409/503 error mapping)
│   │   ├── AudiusController.java            # /api/v1/audius (search, trending, track details)
│   │   └── dto/                             # ActiveRoomSummaryDto, CreateRoomRequest, RoomResponse, auth/*
│   └── websocket/
│       ├── MuzeHandshakeInterceptor.java    # Validates room, private passcode, & JWT claims on /ws upgrade
│       ├── MuzeWebSocketHandler.java        # Command dispatch, ObjectProvider presence wiring, fenced disconnect retry
│       ├── SessionRegistry.java             # Thread-safe room/session map with bounded decorators
│       ├── dto/                             # MessageType, MuzeMessage (incl. revision & snapshot helpers)
│       └── pubsub/                          # RoomEventPublisher, LocalRoomEventPublisher, RedisRoomEventPublisher/Subscriber
├── src/main/resources/
│   ├── application.yml                      # Default (H2 + in-memory) & 'prod' (PostgreSQL + optional Redis) profiles
│   ├── db/migration/
│   │   └── V1__create_users_table.sql       # Initial Flyway baseline schema for users
│   └── static/                              # index.html, css/app.css, js/{app,ws-client,clock-sync,audio-drift-engine}.js
├── src/test/java/com/muze/                  # 62 JUnit 5 unit & integration tests across 15 test suites
├── docs/images/                             # UI preview assets
├── load-tests/
│   └── ws-load-test.js                      # k6 WebSocket stress test (100 concurrent VUs)
├── Dockerfile                               # Multi-stage build (Maven 3.9.9 -> Temurin 21 JRE, non-root user)
├── docker-compose.yml                       # PostgreSQL 16 + authenticated Redis 7 + muze-app stack
├── .env.example                             # Environment variable template for Docker Compose
├── LICENSE                                  # MIT License
└── pom.xml                                  # Maven build descriptor (Java 21, Spring Boot 4.1.2)
```

---

## REST API & WebSocket Protocol

### HTTP Endpoints

| Endpoint | Method | Access | Description |
| :--- | :---: | :---: | :--- |
| `/api/v1/auth/register` | `POST` | Public | Registers a verified user (`ROLE_USER`), hashes password with BCrypt, returns JWT (or field-level `400`) |
| `/api/v1/auth/login` | `POST` | Public | Authenticates via username or email and returns JWT |
| `/api/v1/auth/me` | `GET` | Bearer JWT | Validates current JWT and returns username/authorities |
| `/api/v1/rooms` | `POST` | Bearer JWT | Creates public or private room (`401` unauthenticated, `400` blank private passcode; uses signed JWT `userId`) |
| `/api/v1/rooms/active` | `GET` | Public | Lists active room summaries (`ActiveRoomSummaryDto`) |
| `/api/v1/rooms/{roomId}` | `GET` | Public | Returns room state (`RoomResponse`); concurrent writes/locks map to `409` / `503` |
| `/api/v1/rooms/{roomId}/verify` | `POST` | Public | Verifies a private room's passcode prior to WebSocket upgrade |
| `/api/v1/audius/search?q=&limit=15` | `GET` | Public | Searches Audius catalog (queries `< 2` chars short-circuit to empty) |
| `/api/v1/audius/trending?limit=15` | `GET` | Public | Fetches trending tracks from Audius |
| `/api/v1/audius/tracks/{trackId}` | `GET` | Public | Resolves track metadata and stream URL for a track ID |
| `/actuator/health`, `/actuator/prometheus` | `GET` | Public | Liveness probe and Prometheus metrics (`muze.rooms.created`, `muze.commands.processed`, `muze.clock.sync.probes`) |

### WebSocket Protocol (`/ws`)

- **Handshake:** `/ws?roomId={ROOM_ID}&username={USERNAME}&token={JWT}&passcode={PASSCODE}` *(Enforces room existence `404`, private-room passcode `403`, valid JWT for verified users, and server-generated `g_<uuid>` IDs for guests.)*
- **Client $\rightarrow$ Server:** `CLOCK_SYNC_REQUEST`, `COMMAND_PLAY`, `COMMAND_PAUSE`, `COMMAND_SEEK`, `COMMAND_SELECT_TRACK`, `COMMAND_ENQUEUE_TRACK`, `COMMAND_SKIP_TRACK`, `COMMAND_REMOVE_QUEUED_TRACK`, `HEARTBEAT`
- **Server $\rightarrow$ Client:** `CLOCK_SYNC_RESPONSE`, `SYNC_STATE` (monotone `epochSequence`), `ROOM_PARTICIPANTS`, `ROOM_QUEUE_UPDATED` (with snapshot `revision`), `ROOM_CLOSED`, `ERROR`

---

## Getting Started & Multi-Node Verification

### Prerequisites

- **Option A (Full Distributed Stack via Docker):** Docker Desktop / Docker Engine + Docker Compose
- **Option B (Local Single-Node Dev):** JDK 21+

### Option A: Run PostgreSQL + Redis + Muze with Docker Compose

1. Clone the repository and create your local environment file:
   ```bash
   git clone https://github.com/4kashpandey/muze.git
   cd muze
   cp .env.example .env
   ```
2. Update `.env` with strong values for `POSTGRES_PASSWORD`, `REDIS_PASSWORD`, and a 32+ character `JWT_SECRET`.
3. Build and start the stack:
   ```bash
   docker compose up -d --build
   ```
   Compose waits for both `muze-postgres` (`pg_isready`) and authenticated `muze-redis` (`redis-cli ping`, bound to `127.0.0.1:6379`) to become healthy before starting `muze-server` with `SPRING_PROFILES_ACTIVE=prod` and `MUZE_REDIS_ENABLED=true`.
4. Open **`http://localhost:8080`**.

#### Verifying Redis State, Locks, Pub/Sub & Presence Live

With `docker compose up` running, you can inspect Redis directly from your terminal:

```bash
# Inspect live room snapshots, version counters, active set, and presence TTL keys
docker exec -it muze-redis redis-cli -a "<YOUR_REDIS_PASSWORD>" KEYS "muze:*"

# Watch real-time cross-node Pub/Sub frames while pressing Play / Pause / Skip in the UI
docker exec -it muze-redis redis-cli -a "<YOUR_REDIS_PASSWORD>" SUBSCRIBE "muze:room:events"
```

### Option B: Run Locally with Maven Wrapper (Embedded H2 + In-Memory Mode)

With `MUZE_REDIS_ENABLED` unset (`false` by default), the application boots standalone without Redis using `InMemoryRoomRepository`, `LocalRoomLockManager`, and `LocalRoomEventPublisher`:

```bash
# Windows PowerShell
.\mvnw spring-boot:run

# Linux / macOS
./mvnw spring-boot:run
```

- Application UI: **`http://localhost:8080`**
- H2 Web Console (default profile only): **`http://localhost:8080/h2-console`** (`jdbc:h2:file:./data/muzedb`, user `sa`, blank password)

### Enabling Redis in Cloud Deployments (Render / Managed Redis)

Single-instance deployments work with default `MUZE_REDIS_ENABLED=false`. To run multiple horizontal instances behind a load balancer, attach a managed Redis instance (e.g., Upstash / Redis Cloud / Render Key Value) and configure:

```text
MUZE_REDIS_ENABLED=true
REDIS_HOST=<redis-host>
REDIS_PORT=<redis-port>
REDIS_PASSWORD=<redis-password>
REDIS_SSL=true   # if TLS is required by provider
```

---

## Testing & CI/CD

### Run the Test Suite Locally

```bash
# Windows PowerShell
.\mvnw clean test --batch-mode

# Linux / macOS
./mvnw clean test --batch-mode
```

The suite contains **62 JUnit 5 unit and integration tests** across **15 test classes**:

| Test Class | Tests | Coverage |
| :--- | :---: | :--- |
| `AnchorTimelineTest` | 4 | Dead-reckoning math, idempotent transitions, seek & track switch |
| `RoomTest` | 8 | Leader election, host non-eviction, guest isolation, single-host invariant, FIFO queue |
| `UserTest` | 3 | Entity defaults, role assignment, equality semantics |
| `AuthServiceTest` | 4 | BCrypt registration, duplicate rejection, login verification |
| `JwtServiceTest` | 4 | Token generation, claims parsing, tampered-signature & short-secret rejection |
| `AudiusServiceTest` | 2 | Short-query guard, null/blank ID validation |
| `AuthControllerTest` | 1 | Descriptive validation error messages on invalid registration input |
| `AudiusControllerTest` | 1 | Search & trending endpoint delegation |
| `RoomControllerTest` | 5 | Auth enforcement (`401`), signed creator ID, blank passcode rejection, visibility, `503`/`409` handling |
| `RoomServiceTest` | 9 | Authority enforcement, `1.5s` pre-roll buffer, queue limits, leader election, retry recovery & versioned delete |
| `MuzeHandshakeInterceptorTest` | 6 | JWT enforcement, guest `userId` anti-spoofing, private passcodes, 404 check |
| `MuzeWebSocketHandlerDisconnectTest` | 4 | Deferred disconnect retention on lock/CAS errors, reconnect guard, concurrent lifecycle fencing |
| `MuzeWebSocketIntegrationTest` | 3 | Live `/ws` sync, clock probe, multi-client `COMMAND_PLAY` broadcast, `403` rejection |
| `RedisStateAndLockTest` | 7 | Hashed snapshot round-trip, nanosecond join order, Lua CAS save/delete & absent-key rejection, lock unlock/timeout, Pub/Sub retry/dispatch, presence reconciliation, URL sanitization |
| `MuzeApplicationTests` | 1 | Full Spring Boot application context startup with Flyway & optional Redis disabled |

### Automated CI Pipeline

Every push or pull request to `main` triggers [`.github/workflows/ci.yml`](.github/workflows/ci.yml):
1. **`test`:** Configures Temurin Java 21 with Maven cache and executes `./mvnw clean test --batch-mode`.
2. **`docker-verify`:** Verifies multi-stage `Dockerfile` build with Docker Buildx & GitHub Actions cache (`push: false`).

---

## Performance & Load Testing (k6)

A reproducible [k6 WebSocket load test](load-tests/ws-load-test.js) ramps up to **100 concurrent listeners** in a room, issuing Cristian clock-sync probes (`CLOCK_SYNC_REQUEST`) and heartbeats over 50 seconds.

```bash
# 1. Start the app locally
./mvnw spring-boot:run

# 2. Run the k6 WebSocket benchmark
k6 run load-tests/ws-load-test.js
```

**Observed Local Benchmark Results** *(100 max VUs, 3s session churn against `localhost:8080`, single-node in-memory mode)*:

| Metric | Result | Notes |
| :--- | :---: | :--- |
| **WebSocket Sessions Completed** | **1,145** | `0` interrupted sessions across 52.9s |
| **Check Success Rate** | **100.00%** | `3,436 / 3,436` checks passed (`101` upgrade, `SYNC_STATE`, `CLOCK_SYNC_RESPONSE`) |
| **Message Throughput** | **4,308 msg/s** | `227,760` frames delivered (`887 MB` received, `0` errors) |
| **WS Handshake Latency (`ws_connecting`)** | **7.51 ms** med · **99.78 ms** p95 | Fast connection upgrade under concurrent ramp-up |
| **Clock Probe RTT (`clock_sync_rtt_ms`)** | **29 ms** med · **442.39 ms** p95 | Tail reflects queuing behind full-roster broadcasts during ~21 joins/leaves per second; `ClockSyncManager` rejects tail spikes via min-RTT filtering |

---

## Operational Notes & Roadmap

- **Clock Synchronization Assumption Across Nodes:** In multi-instance deployments, `ClockSyncService` reads `System.currentTimeMillis()` from the local node, assuming host OS clocks across cluster instances are synchronized via NTP/chrony (within standard millisecond bounds).
- **External Stream Buffering:** Because audio streams directly from decentralized Audius nodes, initial buffering latency varies across networks before `AudioDriftEngine` converges playback position.
- **Next Milestones:**
  - User-owned persistent playlists (`Flyway V2/V3` schema + single-action queue-into-room playback)
  - Testcontainers integration tests executing `RedisRoomRepository` Lua scripts and `Flyway` migrations against real Redis 7 & PostgreSQL 16 containers in CI
  - Optional JaCoCo test-coverage reporting in GitHub Actions
