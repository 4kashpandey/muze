import http from 'k6/http';
import ws from 'k6/ws';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const clockSyncRtt = new Trend('clock_sync_rtt_ms', true);

export const options = {
  stages: [
    { duration: '10s', target: 50 },   // Ramp up to 50 concurrent listeners
    { duration: '15s', target: 100 },  // Scale to 100 concurrent listeners
    { duration: '15s', target: 100 },  // Hold steady at 100 concurrent listeners
    { duration: '10s', target: 0 },    // Ramp down cleanly
  ],
  thresholds: {
    checks: ['rate>0.99'],
    ws_connecting: ['p(95)<200'],
    clock_sync_rtt_ms: ['p(95)<500'], // Allows tail queuing under 4,300+ msg/s roster churn
  },
};

const BASE_HTTP = 'http://localhost:8080';
const BASE_WS = 'ws://localhost:8080';

export function setup() {
  const uniqueSuffix = Date.now();
  const registerPayload = JSON.stringify({
    username: `k6_host_${uniqueSuffix}`,
    email: `k6_${uniqueSuffix}@muze.local`,
    password: 'k6BenchmarkPassword123!',
  });

  const authRes = http.post(`${BASE_HTTP}/api/v1/auth/register`, registerPayload, {
    headers: { 'Content-Type': 'application/json' },
  });

  check(authRes, {
    'setup user registered (201)': (r) => r.status === 201,
  });

  const token = authRes.json().token;
  const payload = JSON.stringify({
    name: 'k6 Benchmark Lounge',
    username: `k6_host_${uniqueSuffix}`,
    isPublic: true,
  });

  const res = http.post(`${BASE_HTTP}/api/v1/rooms`, payload, {
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${token}`,
    },
  });

  check(res, {
    'setup room created (201)': (r) => r.status === 201,
  });

  const body = res.json();
  return { roomId: body.roomId };
}

export default function (data) {
  const url = `${BASE_WS}/ws?roomId=${data.roomId}&userId=vu_${__VU}_${__ITER}&username=Listener_${__VU}`;
  let gotInitialSync = false;
  let gotClockResponse = false;

  const res = ws.connect(url, {}, function (socket) {
    socket.on('open', () => {
      socket.send(JSON.stringify({
        type: 'CLOCK_SYNC_REQUEST',
        clientTimestamp: Date.now(),
      }));

      socket.setTimeout(() => {
        socket.send(JSON.stringify({ type: 'HEARTBEAT' }));
      }, 1500);

      socket.setTimeout(() => {
        socket.close();
      }, 3000);
    });

    socket.on('message', (raw) => {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === 'SYNC_STATE') {
          gotInitialSync = true;
        } else if (msg.type === 'CLOCK_SYNC_RESPONSE' && msg.clientTimestamp) {
          gotClockResponse = true;
          clockSyncRtt.add(Date.now() - msg.clientTimestamp);
        }
      } catch (e) {
        // Ignore malformed non-JSON frames
      }
    });

    socket.on('error', (e) => {
      console.error(`VU ${__VU} WebSocket error:`, e.error());
    });
  });

  check(res, {
    'WebSocket handshake 101': (r) => r && r.status === 101,
    'Received initial SYNC_STATE': () => gotInitialSync,
    'Received CLOCK_SYNC_RESPONSE': () => gotClockResponse,
  });
}
