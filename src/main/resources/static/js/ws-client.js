/**
 * InSync - Robust WebSocket Transport Client
 * Manages full-duplex session, heartbeat, auto-reconnect, and message routing.
 */
class MuzeWebSocketClient {
    constructor(roomId, userId, username, isGuest = false, token = null, passcode = null) {
        this.roomId = roomId;
        this.userId = userId;
        this.username = username;
        this.isGuest = isGuest;
        this.token = token;
        this.passcode = passcode;
        this.socket = null;
        this.heartbeatTimer = null;
        this.reconnectTimer = null;
        this.handlers = {
            onOpen: [],
            onClose: [],
            onSyncState: [],
            onClockResponse: [],
            onParticipants: [],
            onQueueUpdated: [],
            onRoomClosed: [],
            onError: []
        };
        this.shouldReconnect = true;
    }

    on(event, callback) {
        if (this.handlers[event]) {
            this.handlers[event].push(callback);
        }
    }

    connect() {
        const protocol = (window.location.protocol === 'https:') ? 'wss:' : 'ws:';
        const host = window.location.host;
        const params = new URLSearchParams({
            roomId: this.roomId,
            userId: this.userId,
            username: this.username,
            isGuest: String(this.isGuest)
        });
        if (this.token) params.set('token', this.token);
        if (this.passcode) params.set('passcode', this.passcode);

        const url = `${protocol}//${host}/ws?${params.toString()}`;
        const safeLogUrl = `${protocol}//${host}/ws?roomId=${encodeURIComponent(this.roomId)}`;
        const currentSocket = new WebSocket(url);
        this.socket = currentSocket;

        currentSocket.onopen = () => {
            if (this.socket !== currentSocket) return;
            console.log('Muze WebSocket connected:', safeLogUrl);
            this.startHeartbeat();
            this.emit('onOpen');
        };

        currentSocket.onmessage = (event) => {
            if (this.socket !== currentSocket) return;
            try {
                const msg = JSON.parse(event.data);
                this.routeMessage(msg);
            } catch (err) {
                console.error('Failed to parse WebSocket frame:', err, event.data);
            }
        };

        currentSocket.onclose = async (event) => {
            if (this.socket !== currentSocket) return;
            console.warn('Muze WebSocket disconnected:', event.code, event.reason);
            this.stopHeartbeat();
            this.emit('onClose', event);

            if (!this.shouldReconnect) {
                return;
            }

            try {
                const res = await fetch(`/api/v1/rooms/${encodeURIComponent(this.roomId)}`);
                if (!this.shouldReconnect) return;
                if (res.status === 404) {
                    this.shouldReconnect = false;
                    this.emit('onRoomClosed', 'This room no longer exists or has ended.');
                    return;
                }
            } catch (e) {
                // Transient network outage; fall through to scheduled retry
            }

            if (this.shouldReconnect) {
                clearTimeout(this.reconnectTimer);
                this.reconnectTimer = setTimeout(() => {
                    if (this.shouldReconnect) {
                        console.log('Attempting WebSocket reconnect...');
                        this.connect();
                    }
                }, 2000);
            }
        };

        currentSocket.onerror = (error) => {
            if (this.socket !== currentSocket) return;
            console.error('Muze WebSocket error:', error);
            this.emit('onError', error);
        };
    }

    routeMessage(msg) {
        switch (msg.type) {
            case 'CLOCK_SYNC_RESPONSE':
                this.emit('onClockResponse', msg);
                break;
            case 'SYNC_STATE':
                this.emit('onSyncState', msg);
                break;
            case 'ROOM_PARTICIPANTS':
                this.emit('onParticipants', msg.participants);
                break;
            case 'ROOM_QUEUE_UPDATED':
                this.emit('onQueueUpdated', msg.queue || [], msg.revision ?? null);
                break;
            case 'ROOM_CLOSED':
                this.shouldReconnect = false;
                this.emit('onRoomClosed', msg.errorMessage || 'Room session ended.');
                break;
            case 'ERROR':
                this.emit('onError', msg.errorMessage || 'Server error');
                break;
            default:
                console.log('Unhandled message frame:', msg);
        }
    }

    enqueueTrack(trackId, title, artist, artworkUrl, trackUrl, durationMs) {
        this.send({
            type: 'COMMAND_ENQUEUE_TRACK',
            trackId: trackId,
            trackTitle: title,
            trackArtist: artist,
            trackArtworkUrl: artworkUrl,
            trackUrl: trackUrl,
            durationMs: durationMs
        });
    }

    skipTrack() {
        this.send({
            type: 'COMMAND_SKIP_TRACK'
        });
    }

    removeQueuedTrack(queueId) {
        this.send({
            type: 'COMMAND_REMOVE_QUEUED_TRACK',
            queueId: queueId
        });
    }

    send(payload) {
        if (this.isOpen()) {
            this.socket.send(JSON.stringify(payload));
        } else {
            console.warn('Cannot send, socket is not open:', payload);
        }
    }

    isOpen() {
        return this.socket && this.socket.readyState === WebSocket.OPEN;
    }

    startHeartbeat() {
        this.stopHeartbeat();
        this.heartbeatTimer = setInterval(() => {
            if (this.isOpen()) {
                this.send({ type: 'HEARTBEAT' });
            }
        }, 10000);
    }

    stopHeartbeat() {
        if (this.heartbeatTimer) {
            clearInterval(this.heartbeatTimer);
            this.heartbeatTimer = null;
        }
    }

    disconnect() {
        this.shouldReconnect = false;
        clearTimeout(this.reconnectTimer);
        this.reconnectTimer = null;
        this.stopHeartbeat();
        if (this.socket) {
            this.socket.close(1000, 'Client disconnected intentionally');
        }
    }

    emit(event, data) {
        if (this.handlers[event]) {
            this.handlers[event].forEach(fn => {
                try { fn(data); } catch (e) { console.error(e); }
            });
        }
    }
}

window.MuzeWebSocketClient = MuzeWebSocketClient;
window.InSyncWebSocketClient = MuzeWebSocketClient; // backwards compatibility alias

