# muze. — Real-Time Synchronized Music Lounge Platform

[![Muze Continuous Integration](https://github.com/4kashpandey/muze/actions/workflows/ci.yml/badge.svg)](https://github.com/4kashpandey/muze/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-21%20(Virtual%20Threads)-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.2-6DB33F?logo=springboot&logoColor=white)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)
![Docker](https://img.shields.io/badge/Docker-Multi--Stage-2496ED?logo=docker&logoColor=white)

**muze.** is a real-time, multi-user synchronized audio listening platform built with **Java 21 (Project Loom Virtual Threads)** and **Spring Boot**. Hosts create public or private listening lounges, discover and stream music via the decentralized **Audius** network, and synchronize playback across heterogeneous client devices using **Cristian's Clock Calibration**, **Dead-Reckoning Anchor Timelines**, and a **Closed-Loop Proportional Drift Engine**.

---

## Table of Contents

- [Core Engineering Highlights](#core-engineering-highlights)
- [System Architecture](#system-architecture)
- [Synchronization Engine & Protocol](#synchronization-engine--protocol)
- [Concurrency, Backpressure & Fault Tolerance](#concurrency-backpressure--fault-tolerance)
- [Project Structure](#project-structure)
- [REST API & WebSocket Protocol](#rest-api--websocket-protocol)
- [Getting Started](#getting-started)
- [Testing & CI/CD](#testing--cicd)
- [Known Trade-offs & Future Roadmap](#known-trade-offs--future-roadmap)

---

## Core Engineering Highlights

- **Authoritative Anchor Timeline (Dead-Reckoning):** Instead of polling playback position every 100ms, the server maintains an immutable `AnchorTimeline` record and broadcasts discrete state transitions (`PLAY`, `PAUSE`, `SEEK`, `SELECT_TRACK`) with an `epochSequence` counter. Clients extrapolate exact position locally.
- **Cristian's Clock Calibration with Jitter Rejection:** On connection (and every 30s), clients send a burst of 5 `CLOCK_SYNC_REQUEST` probes spaced 100ms apart, select the minimum-RTT sample to filter asymmetric network spikes, and compute clock offset $\theta$.
- **Closed-Loop Proportional Drift Correction:** Every 300ms, listeners evaluate $|\Delta|$ between local `<audio>.currentTime` and virtual server target time, applying psychoacoustic thresholds (`< 50ms` in-sync, `50–200ms` at `1.03x`/`0.97x`, `200–400ms` at `1.05x`/`0.95x`, `> 400ms` hard snap with a 3s cooldown).
- **Slow-Consumer Backpressure Protection:** `SessionRegistry` wraps registered `WebSocketSession` instances in Spring's `ConcurrentWebSocketSessionDecorator` capped at a **256 KB** send buffer and **5,000 ms** send timeout, routing both `broadcastToRoom` and registered `sendToSession` calls through the decorator to prevent stalled clients from exhausting heap or colliding on concurrent sends.
- **Zero-Egress Cloud Audio Streaming:** `AudiusService` proxies search, trending discovery, and single-track lookups (with a 15-minute in-memory TTL cache) while audio bytes stream directly from decentralized Audius IPFS/CDN nodes to client browsers.
- **Automatic Leader Election & Room Hygiene:** If a host disconnects, `Room.removeParticipant()` promotes the earliest-joined participant flagged `!isGuest` to `HOST` (never guests) and prevents duplicate usernames from evicting active hosts. Rooms with zero `!isGuest` participants remaining are automatically pruned and broadcast `ROOM_CLOSED`.
- **Stateless JWT Security & Dual-Profile Persistence:** HMAC-SHA256 JWTs (`jjwt`), BCrypt password hashing (cost factor 12), persistent local H2 file storage (`MODE=PostgreSQL`), and production PostgreSQL 16 orchestration.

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

$$P(t) = \begin{cases} P_0 + (t_{\text{server}} - t_0) \times r & \text{if status} = \text{PLAYING} \\ P_0 & \text{if status} = \text{PAUSED} \end{cases}$$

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

    Listener->>WS: HTTP Upgrade /ws?roomId=ABC123&userId=...&isGuest=...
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
| **Timeline Race Conditions** | Lock-free Compare-And-Swap (`AtomicReference.updateAndGet`) with monotonic `epochSequence` | [Room.java](src/main/java/com/muze/domain/model/Room.java), [AnchorTimeline.java](src/main/java/com/muze/domain/model/AnchorTimeline.java) |
| **Slow Consumer OOM & Frame Collision** | Bounded session decorator (**256 KB** buffer limit, **5,000 ms** send timeout) | [SessionRegistry.java](src/main/java/com/muze/websocket/SessionRegistry.java) |
| **Concurrent Broadcast Iteration** | `ConcurrentHashMap` for rooms/participants + `CopyOnWriteArraySet` / `CopyOnWriteArrayList` for session sets and FIFO queue | [SessionRegistry.java](src/main/java/com/muze/websocket/SessionRegistry.java), [Room.java](src/main/java/com/muze/domain/model/Room.java) |
| **Host Disconnect / Orphaned Rooms** | Synchronized leader election promoting earliest-joined non-guest participant; guest-only rooms auto-prune and send `ROOM_CLOSED` | [Room.java](src/main/java/com/muze/domain/model/Room.java), [MuzeWebSocketHandler.java](src/main/java/com/muze/websocket/MuzeWebSocketHandler.java) |
| **High-Concurrency I/O Scaling** | Java 21 Virtual Threads (`spring.threads.virtual.enabled=true`) + Generational ZGC in container runtime | [application.yml](src/main/resources/application.yml), [Dockerfile](Dockerfile) |
| **External API Rate Limiting** | In-memory 15-minute TTL cache on search queries (`500` entries) and tracks (`1000` entries) with 4s/6s HTTP timeouts | [AudiusService.java](src/main/java/com/muze/service/audius/AudiusService.java) |
| **Password & Token Security** | Salted BCrypt (`strength=12`) + stateless HMAC-SHA256 JWT (`24h` expiry) validated via `OncePerRequestFilter` | [AuthService.java](src/main/java/com/muze/service/security/AuthService.java), [JwtService.java](src/main/java/com/muze/service/security/JwtService.java) |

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
│   │   ├── SecurityConfig.java              # Stateless SecurityFilterChain, CORS, BCryptPasswordEncoder(12)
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
│       ├── MuzeHandshakeInterceptor.java    # Extracts roomId, userId, username, isGuest on HTTP upgrade
│       ├── MuzeWebSocketHandler.java        # Dispatches commands and broadcasts room state
│       ├── SessionRegistry.java             # Thread-safe room/session map with bounded decorators
│       └── dto/                             # MessageType, MuzeMessage
├── src/main/resources/
│   ├── application.yml                      # Default (H2 file DB) & 'prod' (PostgreSQL) profiles + sync tuning
│   └── static/                              # index.html, css/app.css, js/{app,ws-client,clock-sync,audio-drift-engine}.js
├── src/test/java/com/muze/                  # 26 JUnit 5 unit & context tests
├── Dockerfile                               # Multi-stage build (Maven 3.9.9 -> Temurin 21 JRE, non-root user)
├── docker-compose.yml                       # PostgreSQL 16 + muze-app stack with healthchecks
├── .env.example                             # Environment variable template for Docker Compose
└── pom.xml                                  # Maven build descriptor (Java 21, Spring Boot 4.1.2)
```

---

## REST API & WebSocket Protocol

### HTTP Endpoints

| Endpoint | Method | Access | Description |
| :--- | :---: | :---: | :--- |
| `/api/v1/auth/register` | `POST` | Public | Registers a verified user (`ROLE_USER`), hashes password with BCrypt, returns JWT |
| `/api/v1/auth/login` | `POST` | Public | Authenticates via username or email, returns JWT |
| `/api/v1/auth/me` | `GET` | Bearer JWT | Validates current JWT and returns username/authorities |
| `/api/v1/rooms` | `POST` | Public / JWT | Creates a public or private room with a 6-character code (`HOST` assigned) |
| `/api/v1/rooms/active` | `GET` | Public | Lists active room summaries (`ActiveRoomSummaryDto`) |
| `/api/v1/rooms/{roomId}` | `GET` | Public | Returns canonical room snapshot (`RoomResponse`) |
| `/api/v1/rooms/{roomId}/verify` | `POST` | Public | Checks a private room's passcode for client-side join gating (not yet enforced on `/ws` upgrade) |
| `/api/v1/audius/search?q=&limit=15` | `GET` | Public | Searches Audius catalog (queries `< 2` chars short-circuit to empty) |
| `/api/v1/audius/trending?limit=15` | `GET` | Public | Returns trending tracks from Audius |
| `/api/v1/audius/tracks/{trackId}` | `GET` | Public | Resolves track metadata and stream URL for a track ID |
| `/actuator/health`, `/actuator/prometheus` | `GET` | Public | Container liveness probe and Prometheus metrics (`muze.rooms.created`, `muze.commands.processed`, `muze.clock.sync.probes`) |

### WebSocket Protocol (`/ws`)

- **Handshake:** `/ws?roomId={ROOM_ID}&userId={USER_ID}&username={USERNAME}&isGuest={true|false}`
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

The suite contains **26 JUnit 5 unit and Spring context tests**:

| Test Class | Tests | Coverage |
| :--- | :---: | :--- |
| `AnchorTimelineTest` | 4 | Dead-reckoning math, idempotent transitions, seek & track switch |
| `RoomTest` | 8 | Leader election, host non-eviction, guest isolation, single-host invariant, FIFO queue |
| `UserTest` | 3 | Entity defaults, role assignment, equality semantics |
| `AuthServiceTest` | 4 | BCrypt registration, duplicate rejection, login verification |
| `JwtServiceTest` | 3 | Token generation, claims parsing, tampered-signature rejection |
| `AudiusServiceTest` | 2 | Short-query guard, null/blank ID validation |
| `AudiusControllerTest` | 1 | Search & trending endpoint delegation |
| `MuzeApplicationTests` | 1 | Full Spring Boot application context startup |

### Automated CI Pipeline

Every push or pull request to `main` runs [`.github/workflows/ci.yml`](.github/workflows/ci.yml):
1. **`test`:** Checks out source, configures Eclipse Temurin Java 21 with Maven caching, and runs `./mvnw clean test --batch-mode`.
2. **`docker-verify`:** Runs after `test` succeeds and verifies the multi-stage `Dockerfile` builds cleanly with Buildx & GitHub Actions layer caching (`push: false`).

---

## Known Trade-offs & Future Roadmap

- **Single-Node Room State:** Active rooms and WebSocket sessions currently reside in-memory (`InMemoryRoomRepository` + `SessionRegistry`). Scaling horizontally across multiple backend instances behind a load balancer requires replacing/augmenting this with **Redis Pub/Sub** for cross-node WebSocket fan-out and externalized room state.
- **WebSocket Identity & Private Room Enforcement:** `MuzeHandshakeInterceptor` currently accepts `roomId`, `userId`, `username`, and `isGuest` query parameters without verifying a JWT or enforcing `/verify` passcodes at WebSocket upgrade time. Registered-member identity (`!isGuest`) and private-room access control are therefore UI-enforced today and will be moved to server-side handshake enforcement via signed JWT / join tokens.
- **Discrete-Jump Audio Buffering:** Because audio streams directly from decentralized Audius CDN nodes, initial chunk buffering (`ReadyState < 3`) can differ across client devices before the closed-loop drift engine converges playback.
- **Planned Enhancements:**
  - Server-side JWT verification and private-room join-token enforcement on `/ws` handshake
  - Redis Pub/Sub adapter for multi-instance horizontal scaling
  - Dedicated `RoomServiceTest` and `RoomControllerTest` integration coverage
  - Cloud deployment with managed PostgreSQL and TLS WebSocket (`wss://`) termination
