# muze. — Real-Time Synchronized Music Platform

[![Live Demo](https://img.shields.io/badge/Live%20Demo-muze--7qo0.onrender.com-brightgreen?logo=render&logoColor=white)](https://muze-7qo0.onrender.com)
[![Muze Continuous Integration](https://github.com/4kashpandey/muze/actions/workflows/ci.yml/badge.svg)](https://github.com/4kashpandey/muze/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21%20(Virtual%20Threads)-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.2-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Multi--Stage-2496ED?logo=docker&logoColor=white)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

> **Live App:** **[https://muze-7qo0.onrender.com](https://muze-7qo0.onrender.com)** *(Hosted on Render Free Tier + Neon PostgreSQL — first request after 15 mins of inactivity takes ~30–50s to wake up.)*

**muze.** is a real-time, multi-user synchronized music app built with **Java 21 (Virtual Threads)** and **Spring Boot**. Hosts can create public or private rooms, search and stream tracks via **Audius**, and keep all connected browsers/phones in sync using **Cristian's clock calibration**, an **anchor-based timeline**, and client-side drift correction.

---

## Table of Contents

- [UI Preview](#ui-preview)
- [Core Engineering Highlights](#core-engineering-highlights)
- [System Architecture](#system-architecture)
- [Synchronization Engine & Protocol](#synchronization-engine--protocol)
- [Concurrency, Backpressure & Fault Tolerance](#concurrency-backpressure--fault-tolerance)
- [Project Structure](#project-structure)
- [REST API & WebSocket Protocol](#rest-api--websocket-protocol)
- [Getting Started](#getting-started)
- [Testing & CI/CD](#testing--cicd)
- [Performance & Load Testing (k6)](#performance--load-testing-k6)
- [Known Limitations & Next Improvements](#known-limitations--next-improvements)

---

## UI Preview

### Synced Lounge Player & Live Telemetry (Desktop)
Real-time telemetry (`RTT Latency`, `Clock Skew Θ`, `Sync Drift Δ`, `Phase Lock`, and drift correction `Nudges`), shared queue, and Audius search running in a live room:

<p align="center">
  <img src="docs/images/player-telemetry-desktop.png" alt="Muze Desktop Lounge Player and Live Sync Telemetry" width="900">
</p>

### Entry & Live Lounges (Desktop & Mobile)

| Authentication & Guest Entry (Desktop) | Live Lounges Lobby (Mobile) |
| :---: | :---: |
| <img src="docs/images/auth-desktop.png" alt="Muze Sign Up and Guest Entry Screen" width="600"> | <img src="docs/images/lounges-mobile.jpeg" alt="Muze Live Lounges Mobile View" width="240"> |

---

## Core Engineering Highlights

- **Anchor-Based Timeline & Pre-Roll Buffer:** Instead of polling playback position every 100ms, the server stores an immutable `AnchorTimeline` snapshot and broadcasts only state transitions (`PLAY`, `PAUSE`, `SEEK`, `SELECT_TRACK`) with an `epochSequence` counter. Clients calculate the current track position locally. Track autoplays and queue skips schedule a **1.5s pre-roll buffer** (`TRACK_PREROLL_MS = 1500`) while clients hold cleanly at `0:00` so stream buffering does not clip track intros.
- **Cristian's Clock Calibration:** On connection (and every 30s), clients send 5 `CLOCK_SYNC_REQUEST` probes spaced 100ms apart, pick the lowest-RTT sample to filter network spikes, and compute the server clock offset $\theta$.
- **Client Drift Correction:** Every 300ms, listeners compare local `<audio>.currentTime` against the expected server position (`< 50ms` no change, `50–200ms` nudged at `1.03x`/`0.97x`, `200–400ms` nudged at `1.05x`/`0.95x`, `> 400ms` hard seek with a 3s cooldown).
- **WebSocket Backpressure Protection:** `SessionRegistry` wraps registered `WebSocketSession` instances in Spring's `ConcurrentWebSocketSessionDecorator` (**256 KB** send buffer cap, **5,000 ms** send timeout) and routes both `broadcastToRoom` and registered `sendToSession` calls through it so slow clients cannot crash the server or collide on concurrent sends.
- **Direct Cloud Streaming via Audius:** `AudiusService` handles search, trending tracks, and metadata lookups (with a 15-minute in-memory TTL cache) while audio streams directly from Audius CDN nodes to client browsers without passing audio bytes through this server.
- **Automatic Host Failover & Room Cleanup:** If a host leaves, `Room.removeParticipant()` promotes the earliest-joined participant flagged `!isGuest` to `HOST` (never guests) and prevents duplicate usernames from evicting active hosts. Rooms with zero `!isGuest` participants remaining are automatically removed and broadcast `ROOM_CLOSED`.
- **Stateless JWT Auth & WebSocket Access Control:** HMAC-SHA256 JWTs (`jjwt`) and BCrypt password hashing (cost 10, tuned for responsive logins alongside button loading feedback and descriptive validation error responses), backed by local H2 file storage for dev and PostgreSQL in production (`prod` on Render + Neon). `RoomController` binds authenticated room creators to their signed JWT `userId` (and rejects blank private-room passcodes), while `MuzeHandshakeInterceptor` enforces private-room passcodes (`403 Forbidden`), room existence (`404 Not Found`), and JWT signature checks during the `/ws` upgrade (`isGuest` cannot be spoofed by clients).

---

## System Architecture

```mermaid
flowchart LR
    subgraph Clients["Client Browsers (Host & Listeners)"]
        UI["Single-Page UI\n(index.html + app.js)"]
        CS["ClockSyncManager\n(Cristian's Algorithm)"]
        DE["AudioDriftEngine\n(Closed-Loop 300ms)"]
        WSC["MuzeWebSocketClient\n(10s Heartbeat + Reconnect)"]
        UI --> WSC
        CS --> WSC
        DE --> CS
    end

    subgraph Backend["Muze Backend (Spring Boot 4.1.2 · Java 21 Virtual Threads)"]
        SEC["SecurityFilterChain\n+ JwtAuthenticationFilter"]
        REST["REST Controllers\nAuthController · RoomController · AudiusController"]
        WSH["MuzeHandshakeInterceptor\n+ MuzeWebSocketHandler"]
        SR["SessionRegistry\n(ConcurrentWebSocketSessionDecorator)"]
        SVC["Services\nRoomService · ClockSyncService · AuthService · AudiusService"]
        DOM["Domain Aggregate & Repos\nRoom (AtomicReference) · InMemoryRoomRepository · UserRepository"]
        ACT["Actuator + Micrometer\n(/actuator/health, /prometheus)"]

        SEC --> REST
        REST --> SVC
        WSH --> SR
        WSH --> SVC
        SVC --> DOM
        SVC --> ACT
    end

    subgraph External["External Persistence & Media"]
        DB[("PostgreSQL 16 (Prod)\nH2 File DB (Dev)")]
        AUD["Audius Network\n(api.audius.co/v1 + IPFS/CDN)"]
    end

    WSC <-->|"WebSocket (/ws)"| WSH
    UI -->|"HTTPS REST (/api/v1/*)"| SEC
    SVC -->|"Spring Data JPA (User)"| DB
    SVC -->|"RestClient (15m TTL Cache)"| AUD
    UI -.->|"Direct Audio Stream (Zero Server Egress)"| AUD
```

---

## Synchronization Engine & Protocol

### 1. Dead-Reckoning Timeline Equation

Rather than streaming continuous position ticks, `AnchorTimeline` stores an immutable snapshot $(P_0, t_0, r, \text{status}, \text{epoch})$ and calculates position at any server timestamp $t_{\text{server}}$ as:

$$P(t) = \begin{cases} P_0 + \max(0, t_{\text{server}} - t_0) \times r & \text{if status} = \text{PLAYING} \\ P_0 & \text{if status} = \text{PAUSED} \end{cases}$$

*(During a track switch or queue skip, $t_0$ includes a `1,500 ms` pre-roll lead time so $\max(0, t_{\text{server}} - t_0)$ holds position cleanly at `0:00` while browsers buffer the stream.)*

Every room timeline update executes lock-free via `AtomicReference<AnchorTimeline>.updateAndGet(...)`.

### 2. Calibration & Playback Sequence

```mermaid
sequenceDiagram
    autonumber
    actor Host as Host Browser
    actor Listener as Listener Browser
    participant WS as MuzeWebSocketHandler
    participant RS as RoomService / Room
    participant SR as SessionRegistry

    Listener->>WS: HTTP Upgrade /ws?roomId=ABC123&token=...&passcode=...
    Note over WS: Validates room (404), private passcode (403), and JWT signature
    WS->>RS: joinRoom() -> register in ConcurrentHashMap
    WS->>SR: sendToSession(SYNC_STATE) + broadcast(ROOM_PARTICIPANTS, ROOM_QUEUE_UPDATED)

    loop Burst of 5 Probes (every 100ms, repeated every 30s)
        Listener->>WS: CLOCK_SYNC_REQUEST (t0)
        WS-->>Listener: CLOCK_SYNC_RESPONSE (t0, tServer)
        Note over Listener: Picks min-RTT sample: theta = (tServer + RTT/2) - t1
    end

    Host->>WS: COMMAND_PLAY
    WS->>RS: validateAuthority(HOST/CO_HOST) -> timeline.updateAndGet(PLAY)
    WS->>SR: broadcastToRoom(SYNC_STATE with anchorPositionMs, anchorServerTimeMs, epochSequence)
    SR-->>Host: SYNC_STATE
    SR-->>Listener: SYNC_STATE

    loop Every 300ms (AudioDriftEngine)
        Note over Listener: Computes delta = actualMs - targetMs<br/><50ms: IN_SYNC (1.0x)<br/>50-200ms: SOFT_NUDGE (1.03x / 0.97x)<br/>200-400ms: SOFT_NUDGE (1.05x / 0.95x)<br/>>400ms: HARD_SNAP (3s cooldown)
    end
```

---

## Concurrency, Backpressure & Fault Tolerance

| Engineering Challenge | Solution in `muze` | Implementation |
| :--- | :--- | :--- |
| **Timeline Updates** | Atomic state swaps (`AtomicReference.updateAndGet`) with monotonic `epochSequence` | [Room.java](src/main/java/com/muze/domain/model/Room.java), [AnchorTimeline.java](src/main/java/com/muze/domain/model/AnchorTimeline.java) |
| **Slow Consumer OOM & Frame Collision** | Bounded session decorator (**256 KB** buffer limit, **5,000 ms** send timeout) | [SessionRegistry.java](src/main/java/com/muze/websocket/SessionRegistry.java) |
| **Concurrent Broadcasts & Queue** | `ConcurrentHashMap` for rooms/participants + `CopyOnWriteArraySet` / `CopyOnWriteArrayList` for sessions and queue | [SessionRegistry.java](src/main/java/com/muze/websocket/SessionRegistry.java), [Room.java](src/main/java/com/muze/domain/model/Room.java) |
| **Host Disconnect / Orphaned Rooms** | Synchronized failover promoting earliest-joined non-guest participant; guest-only rooms auto-close with `ROOM_CLOSED` | [Room.java](src/main/java/com/muze/domain/model/Room.java), [MuzeWebSocketHandler.java](src/main/java/com/muze/websocket/MuzeWebSocketHandler.java) |
| **Concurrency & Container RAM** | Java 21 Virtual Threads (`spring.threads.virtual.enabled=true`) + G1GC (`-XX:MaxRAMPercentage=65.0`) tuned for 512 MB containers | [application.yml](src/main/resources/application.yml), [Dockerfile](Dockerfile) |
| **External API Rate Limiting** | In-memory 15-minute TTL cache on search queries (`500` entries) and tracks (`1000` entries) with 4s/6s HTTP timeouts | [AudiusService.java](src/main/java/com/muze/service/audius/AudiusService.java) |
| **Password, Token & `/ws` Security** | Salted BCrypt (`strength=10`), field-level validation feedback, HMAC-SHA256 JWT (`24h` expiry) via `OncePerRequestFilter`, signed creator IDs, and handshake JWT/passcode enforcement | [AuthService.java](src/main/java/com/muze/service/security/AuthService.java), [JwtService.java](src/main/java/com/muze/service/security/JwtService.java), [MuzeHandshakeInterceptor.java](src/main/java/com/muze/websocket/MuzeHandshakeInterceptor.java) |

---

## Project Structure

```text
muze/
├── .github/workflows/
│   └── ci.yml                               # GitHub Actions CI (JUnit 5 tests + Docker buildx verification)
├── src/main/java/com/muze/
│   ├── MuzeApplication.java                 # Spring Boot entry point
│   ├── config/
│   │   ├── JacksonConfig.java               # Primary ObjectMapper (FAIL_ON_UNKNOWN_PROPERTIES=false)
│   │   ├── SecurityConfig.java              # Stateless SecurityFilterChain, CORS, BCryptPasswordEncoder(10)
│   │   └── WebSocketConfig.java             # Registers /ws handler & handshake interceptor
│   ├── domain/
│   │   ├── model/                           # AnchorTimeline, Room, Participant, ParticipantRole,
│   │   │                                    # PlaybackStatus, TrackMetadata, QueuedTrack, User (@Entity)
│   │   └── repository/                      # RoomRepository, InMemoryRoomRepository, UserRepository (JPA)
│   ├── service/
│   │   ├── ClockSyncService.java            # Authoritative epoch clock + Micrometer probe counter
│   │   ├── RoomService.java                 # Room lifecycle, authority checks, playback & FIFO queue
│   │   ├── audius/AudiusService.java        # RestClient integration + 15m TTL caches
│   │   └── security/                        # AuthService, JwtService, JwtAuthenticationFilter
│   ├── web/
│   │   ├── AuthController.java              # /api/v1/auth (register, login, me)
│   │   ├── RoomController.java              # /api/v1/rooms (create, active, verify, get)
│   │   ├── AudiusController.java            # /api/v1/audius (search, trending, track details)
│   │   └── dto/                             # ActiveRoomSummaryDto, CreateRoomRequest, RoomResponse, auth/*
│   └── websocket/
│       ├── MuzeHandshakeInterceptor.java    # Validates room, private passcode, & JWT claims on HTTP upgrade
│       ├── MuzeWebSocketHandler.java        # Dispatches commands and broadcasts room state
│       ├── SessionRegistry.java             # Thread-safe room/session map with bounded decorators
│       └── dto/                             # MessageType, MuzeMessage
├── src/main/resources/
│   ├── application.yml                      # Default (H2 file DB) & 'prod' (PostgreSQL) profiles + sync tuning
│   └── static/                              # index.html, css/app.css, js/{app,ws-client,clock-sync,audio-drift-engine}.js
├── src/test/java/com/muze/                  # 48 JUnit 5 unit & WebSocket integration tests
├── docs/images/                             # Desktop & mobile UI screenshots rendered in README
├── load-tests/
│   └── ws-load-test.js                      # k6 WebSocket stress test (100 concurrent VUs)
├── Dockerfile                               # Multi-stage build (Maven 3.9.9 -> Temurin 21 JRE, non-root user)
├── docker-compose.yml                       # PostgreSQL 16 + muze-app stack with healthchecks
├── .env.example                             # Environment variable template for Docker Compose
├── LICENSE                                  # MIT License
└── pom.xml                                  # Maven build descriptor (Java 21, Spring Boot 4.1.2)
```

---

## REST API & WebSocket Protocol

### HTTP Endpoints

| Endpoint | Method | Access | Description |
| :--- | :---: | :---: | :--- |
| `/api/v1/auth/register` | `POST` | Public | Registers a verified user (`ROLE_USER`), hashes password with BCrypt, returns JWT (or descriptive `400` field error) |
| `/api/v1/auth/login` | `POST` | Public | Authenticates via username or email, returns JWT |
| `/api/v1/auth/me` | `GET` | Bearer JWT | Validates current JWT and returns username/authorities |
| `/api/v1/rooms` | `POST` | Bearer JWT | Creates a public or private room (`401` if unauthenticated, `400` if private passcode is blank; binds signed JWT `userId`) |
| `/api/v1/rooms/active` | `GET` | Public | Lists active room summaries (`ActiveRoomSummaryDto`) |
| `/api/v1/rooms/{roomId}` | `GET` | Public | Returns canonical room snapshot (`RoomResponse`, including `isPublic`) |
| `/api/v1/rooms/{roomId}/verify` | `POST` | Public | Verifies a private room's passcode before joining (passcode is also enforced on `/ws` upgrade) |
| `/api/v1/audius/search?q=&limit=15` | `GET` | Public | Searches Audius catalog (queries `< 2` chars short-circuit to empty) |
| `/api/v1/audius/trending?limit=15` | `GET` | Public | Returns trending tracks from Audius |
| `/api/v1/audius/tracks/{trackId}` | `GET` | Public | Resolves track metadata and stream URL for a track ID |
| `/actuator/health`, `/actuator/prometheus` | `GET` | Public | Container liveness probe and Prometheus metrics (`muze.rooms.created`, `muze.commands.processed`, `muze.clock.sync.probes`) |

### WebSocket Protocol (`/ws`)

- **Handshake:** `/ws?roomId={ROOM_ID}&username={USERNAME}&token={JWT}&passcode={PASSCODE}` *(Server verifies `token` for verified members, assigns a fresh `g_<uuid>` ID to guests ignoring client `userId`, and rejects invalid private-room passcodes with `403`.)*
- **Client $\rightarrow$ Server:** `CLOCK_SYNC_REQUEST`, `COMMAND_PLAY`, `COMMAND_PAUSE`, `COMMAND_SEEK`, `COMMAND_SELECT_TRACK`, `COMMAND_ENQUEUE_TRACK`, `COMMAND_SKIP_TRACK`, `COMMAND_REMOVE_QUEUED_TRACK`, `HEARTBEAT`
- **Server $\rightarrow$ Client:** `CLOCK_SYNC_RESPONSE`, `SYNC_STATE`, `ROOM_PARTICIPANTS`, `ROOM_QUEUE_UPDATED`, `ROOM_CLOSED`, `ERROR`

---

## Getting Started

### Prerequisites

- **Option A (Docker):** Docker Desktop / Docker Engine + Docker Compose
- **Option B (Local Dev):** JDK 21+

### Option A: Run Full Stack with Docker Compose (PostgreSQL 16 + Muze)

1. Clone the repository and create your local environment file from the template:
   ```bash
   git clone https://github.com/4kashpandey/muze.git
   cd muze
   cp .env.example .env
   ```
2. Edit `.env` with your chosen database password and a 32+ character `JWT_SECRET`.
3. Build and start the stack:
   ```bash
   docker compose up -d --build
   ```
   Docker waits for `muze-postgres` (`pg_isready`) to become healthy before starting `muze-server` under the `prod` Spring profile (`h2.console.enabled=false`).
4. Open **`http://localhost:8080`** in your browser.
5. Useful operational commands:
   ```bash
   docker compose ps
   docker compose logs -f muze-app
   docker compose down
   ```

### Option B: Run Locally with Maven Wrapper (Embedded H2 DB)

```bash
# Windows PowerShell
.\mvnw spring-boot:run

# Linux / macOS
./mvnw spring-boot:run
```

- Application UI: **`http://localhost:8080`**
- H2 Web Console (local dev profile only): **`http://localhost:8080/h2-console`** (JDBC URL: `jdbc:h2:file:./data/muzedb`, user: `sa`, blank password)

---

## Testing & CI/CD

### Run the Test Suite Locally

```bash
# Windows PowerShell
.\mvnw clean test --batch-mode

# Linux / macOS
./mvnw clean test --batch-mode
```

The suite contains **48 JUnit 5 unit and integration tests**:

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
| `RoomControllerTest` | 4 | Auth enforcement (`401`), signed creator ID, blank passcode rejection, room visibility |
| `RoomServiceTest` | 7 | Playback authority, `1.5s` autoplay pre-roll buffer, queue commands, leader election, guest-only room pruning |
| `MuzeHandshakeInterceptorTest` | 6 | JWT enforcement, guest `userId` anti-spoofing, private passcodes, 404 check |
| `MuzeWebSocketIntegrationTest` | 3 | Live `/ws` sync, clock probe, multi-client `COMMAND_PLAY` broadcast, `403` rejection |
| `MuzeApplicationTests` | 1 | Full Spring Boot application context startup |

### Automated CI Pipeline

Every push or pull request to `main` runs [`.github/workflows/ci.yml`](.github/workflows/ci.yml):
1. **`test`:** Checks out source, configures Eclipse Temurin Java 21 with Maven caching, and runs `./mvnw clean test --batch-mode`.
2. **`docker-verify`:** Runs after `test` succeeds and verifies the multi-stage `Dockerfile` builds cleanly with Buildx & GitHub Actions layer caching (`push: false`).

---

## Performance & Load Testing (k6)

A reproducible [k6 WebSocket load test](load-tests/ws-load-test.js) ramps up to **100 concurrent listeners** in a single room, sending Cristian clock-sync probes (`CLOCK_SYNC_REQUEST`) and heartbeats over 50 seconds.

```bash
# 1. Start the app locally
./mvnw spring-boot:run

# 2. Run the k6 WebSocket benchmark
k6 run load-tests/ws-load-test.js
```

**Observed Local Benchmark Results** *(100 max VUs, 3s session churn against `localhost:8080`)*:

| Metric | Result | Notes |
| :--- | :---: | :--- |
| **WebSocket Sessions Completed** | **1,145** | `0` interrupted sessions across 52.9s |
| **Check Success Rate** | **100.00%** | `3,436 / 3,436` checks passed (`101` upgrade, `SYNC_STATE`, `CLOCK_SYNC_RESPONSE`) |
| **Message Throughput** | **4,308 msg/s** | `227,760` frames delivered (`887 MB` received, `0` errors) |
| **WS Handshake Latency (`ws_connecting`)** | **7.51 ms** med · **99.78 ms** p95 | Fast connection upgrade under concurrent ramp-up |
| **Clock Probe RTT (`clock_sync_rtt_ms`)** | **29 ms** med · **442.39 ms** p95 | Tail reflects queuing behind full-roster broadcasts during ~21 joins/leaves per second; `ClockSyncManager` rejects tail spikes via min-RTT filtering |

---

## Known Limitations & Next Improvements

- **Single-Instance Room State:** Active rooms and WebSocket sessions are kept in memory on a single server instance (`InMemoryRoomRepository` + `SessionRegistry`). Active rooms reset on server restart (registered `User` accounts remain persisted in PostgreSQL/Neon), and scaling across multiple backend instances would require adding an external broker such as **Redis Pub/Sub**.
- **External Stream Buffering:** Because tracks stream directly from decentralized Audius nodes, initial buffering latency can vary across devices before the client drift loop pulls playback back into sync.
- **Next Improvements:**
  - Optional **Redis Pub/Sub** adapter for multi-instance horizontal scaling
  - Optional **JaCoCo** test-coverage reporting in GitHub Actions CI
