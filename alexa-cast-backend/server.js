/**
 * FrMusic4all - Alexa Custom Skill (AudioPlayer) & Remote Control Backend
 *
 * Implements:
 * 1. Login with Amazon (LWA) Account Linking verification
 * 2. Echo Device Registry per Amazon account (deviceId, capabilities, active status)
 * 3. REST API for Mobile App (/api/alexa/devices, /api/alexa/play, /api/alexa/control)
 * 4. Alexa Skill Messaging API client (out-of-band wakeup/sync notification to Skill)
 * 5. ASK SDK AudioPlayer Directive Builder (AudioPlayer.Play, Stop, ClearQueue)
 * 6. Bidirectional WebSocket Bridge (/ws/alexa) for real-time state & progress bar sync
 */

const express = require('express');
const http = require('http');
const WebSocket = require('ws');
const axios = require('axios');
const cors = require('cors');
const Alexa = require('ask-sdk-core');
const { ExpressAdapter } = require('ask-sdk-express-adapter');

const app = express();
const server = http.createServer(app);
const wss = new WebSocket.Server({ server, path: '/ws/alexa' });

// Environment configuration
const PORT = process.env.PORT || 3000;
const ALEXA_SKILL_CLIENT_ID = process.env.ALEXA_SKILL_CLIENT_ID || '';
const ALEXA_SKILL_CLIENT_SECRET = process.env.ALEXA_SKILL_CLIENT_SECRET || '';

/**
 * In-memory state store (replace with Redis in multi-instance production)
 * Structure per amazonProfileId:
 * {
 *   amazonProfileId: string,
 *   alexaUserId: string,        // amzn1.ask.account.XXX
 *   apiEndpoint: string,        // https://api.amazonalexa.com (or EU/FE regional endpoint)
 *   devices: Map<deviceId, { deviceId, name, isAudioPlayerSupported, lastSeen, isActive }>,
 *   playbackState: {
 *     state: 'IDLE' | 'PLAYING' | 'PAUSED' | 'BUFFERING' | 'STOPPED',
 *     streamUrl: string,
 *     token: string,
 *     title: string,
 *     artist: string,
 *     artworkUrl: string,
 *     offsetInMilliseconds: number,
 *     durationMs: number,
 *     lastUpdatedTimestamp: number,
 *     activeDeviceId: string
 *   },
 *   queue: Array<TrackItem>
 * }
 */
const userSessions = new Map();
const alexaUserToProfileMap = new Map();
const wsClientsByProfile = new Map();

// ============================================================================
// 1. LOGIN WITH AMAZON (LWA) ACCOUNT LINKING & SKILL MESSAGING OAUTH2
// ============================================================================

async function verifyLwaAccessToken(accessToken) {
    if (!accessToken) return null;
    try {
        const response = await axios.get('https://api.amazon.com/user/profile', {
            headers: { Authorization: `Bearer ${accessToken}` },
            timeout: 5000
        });
        // Returns { user_id: 'amzn1.account.XXXX', name: '...', email: '...' }
        return response.data;
    } catch (err) {
        console.error('[LWA Auth] Token validation failed:', err.response?.data || err.message);
        return null;
    }
}

let cachedSkillMessagingToken = null;
let skillMessagingTokenExpiresAt = 0;

async function getSkillMessagingToken() {
    if (cachedSkillMessagingToken && Date.now() < skillMessagingTokenExpiresAt) {
        return cachedSkillMessagingToken;
    }
    if (!ALEXA_SKILL_CLIENT_ID || !ALEXA_SKILL_CLIENT_SECRET) {
        return null;
    }
    try {
        const params = new URLSearchParams({
            grant_type: 'client_credentials',
            client_id: ALEXA_SKILL_CLIENT_ID,
            client_secret: ALEXA_SKILL_CLIENT_SECRET,
            scope: 'alexa:skill_messaging'
        });
        const res = await axios.post('https://api.amazon.com/auth/O2/token', params.toString(), {
            headers: { 'Content-Type': 'application/x-www-form-urlencoded' }
        });
        cachedSkillMessagingToken = res.data.access_token;
        skillMessagingTokenExpiresAt = Date.now() + (res.data.expires_in - 60) * 1000;
        return cachedSkillMessagingToken;
    } catch (err) {
        console.error('[SkillMessaging] Failed to obtain client_credentials token:', err.message);
        return null;
    }
}

async function sendSkillMessageToUser(alexaUserId, apiEndpoint, payload) {
    const token = await getSkillMessagingToken();
    if (!token || !alexaUserId) return false;

    const endpoint = apiEndpoint || 'https://api.amazonalexa.com';
    const url = `${endpoint}/v1/skillmessages/users/${encodeURIComponent(alexaUserId)}`;
    try {
        await axios.post(
            url,
            {
                data: payload,
                expiresAfterSeconds: 300
            },
            {
                headers: {
                    Authorization: `Bearer ${token}`,
                    'Content-Type': 'application/json'
                }
            }
        );
        return true;
    } catch (err) {
        console.error('[SkillMessaging] Error sending message:', err.response?.data || err.message);
        return false;
    }
}

// ============================================================================
// 2. SESSION & WEBSOCKET REAL-TIME BROADCASTING
// ============================================================================

function getOrCreateSession(profileId) {
    if (!userSessions.has(profileId)) {
        userSessions.set(profileId, {
            amazonProfileId: profileId,
            alexaUserId: null,
            apiEndpoint: 'https://api.amazonalexa.com',
            devices: new Map(),
            playbackState: {
                state: 'IDLE',
                streamUrl: null,
                token: null,
                title: '',
                artist: '',
                artworkUrl: '',
                offsetInMilliseconds: 0,
                durationMs: 0,
                lastUpdatedTimestamp: Date.now(),
                activeDeviceId: null
            },
            queue: []
        });
    }
    return userSessions.get(profileId);
}

function broadcastStateToMobile(profileId, extraEvent = null) {
    const session = userSessions.get(profileId);
    const clients = wsClientsByProfile.get(profileId);
    if (!session || !clients) return;

    // Compute live interpolated offset if currently PLAYING
    const pb = session.playbackState;
    let currentOffset = pb.offsetInMilliseconds || 0;
    if (pb.state === 'PLAYING' && pb.lastUpdatedTimestamp) {
        currentOffset += Math.max(0, Date.now() - pb.lastUpdatedTimestamp);
    }

    const message = JSON.stringify({
        type: extraEvent || 'PLAYBACK_STATE_SYNC',
        playbackState: {
            ...pb,
            currentOffsetMs: currentOffset
        },
        devices: Array.from(session.devices.values())
    });

    for (const ws of clients) {
        if (ws.readyState === WebSocket.OPEN) {
            ws.send(message);
        }
    }
}

async function registerEchoFromHandlerInput(handlerInput) {
    const { context } = handlerInput.requestEnvelope;
    const system = context.System;
    const alexaUserId = system.user?.userId;
    const accessToken = system.user?.accessToken;
    const deviceId = system.device?.deviceId;
    const apiEndpoint = system.apiEndpoint || 'https://api.amazonalexa.com';
    const hasAudioPlayer = Boolean(system.device?.supportedInterfaces?.AudioPlayer);

    let profileId = alexaUserToProfileMap.get(alexaUserId);
    if (!profileId && accessToken) {
        const profile = await verifyLwaAccessToken(accessToken);
        if (profile && profile.user_id) {
            profileId = profile.user_id;
            alexaUserToProfileMap.set(alexaUserId, profileId);
        }
    }
    if (!profileId) {
        profileId = alexaUserId || 'default_user';
        if (alexaUserId) alexaUserToProfileMap.set(alexaUserId, profileId);
    }

    const session = getOrCreateSession(profileId);
    session.alexaUserId = alexaUserId;
    session.apiEndpoint = apiEndpoint;

    if (deviceId) {
        const existing = session.devices.get(deviceId);
        const index = session.devices.size + 1;
        session.devices.set(deviceId, {
            deviceId,
            name: existing?.name || `Amazon Echo #${index}`,
            isAudioPlayerSupported: hasAudioPlayer,
            lastSeen: Date.now(),
            isActive: true
        });
        session.playbackState.activeDeviceId = deviceId;
    }

    return { profileId, session, deviceId };
}

function buildAudioPlayerPlayDirective(responseBuilder, playbackState, playBehavior = 'REPLACE_ALL', previousToken = null) {
    const metadata = {
        title: playbackState.title || 'FrMusic4all',
        subtitle: playbackState.artist || 'Streaming en vivo'
    };
    if (playbackState.artworkUrl && playbackState.artworkUrl.startsWith('https://')) {
        metadata.art = {
            sources: [{ url: playbackState.artworkUrl }]
        };
    }

    return responseBuilder.addAudioPlayerPlayDirective(
        playBehavior,
        playbackState.streamUrl,
        playbackState.token || `track_${Date.now()}`,
        playbackState.offsetInMilliseconds || 0,
        previousToken,
        metadata
    );
}

// ============================================================================
// 3. ALEXA CUSTOM SKILL HANDLERS (AudioPlayer + PlaybackController)
// ============================================================================

const LaunchAndPlayHandler = {
    canHandle(handlerInput) {
        const type = Alexa.getRequestType(handlerInput.requestEnvelope);
        if (type === 'LaunchRequest') return true;
        if (type === 'IntentRequest') {
            const intentName = Alexa.getIntentName(handlerInput.requestEnvelope);
            return intentName === 'PlayStreamIntent' || intentName === 'AMAZON.ResumeIntent';
        }
        return false;
    },
    async handle(handlerInput) {
        const { profileId, session } = await registerEchoFromHandlerInput(handlerInput);
        const pb = session.playbackState;

        if (pb.streamUrl && pb.streamUrl.startsWith('https://')) {
            pb.state = 'PLAYING';
            pb.lastUpdatedTimestamp = Date.now();
            broadcastStateToMobile(profileId);

            return buildAudioPlayerPlayDirective(
                handlerInput.responseBuilder.speak(`Reproduciendo ${pb.title} en FrMusic4all`),
                pb,
                'REPLACE_ALL'
            )
                .withShouldEndSession(true)
                .getResponse();
        }

        broadcastStateToMobile(profileId, 'ECHO_READY');
        return handlerInput.responseBuilder
            .speak('FrMusic4all conectado. Selecciona una canción o radio en tu aplicación móvil para escucharla en este Echo.')
            .withShouldEndSession(true)
            .getResponse();
    }
};

const PauseAndStopHandler = {
    canHandle(handlerInput) {
        const type = Alexa.getRequestType(handlerInput.requestEnvelope);
        if (type === 'PlaybackController.PauseCommandIssued') return true;
        if (type === 'IntentRequest') {
            const name = Alexa.getIntentName(handlerInput.requestEnvelope);
            return (
                name === 'AMAZON.PauseIntent' ||
                name === 'AMAZON.StopIntent' ||
                name === 'AMAZON.CancelIntent'
            );
        }
        return false;
    },
    async handle(handlerInput) {
        const { profileId, session } = await registerEchoFromHandlerInput(handlerInput);
        session.playbackState.state = 'PAUSED';
        broadcastStateToMobile(profileId);

        return handlerInput.responseBuilder
            .addAudioPlayerStopDirective()
            .withShouldEndSession(true)
            .getResponse();
    }
};

const PlaybackControllerResumeHandler = {
    canHandle(handlerInput) {
        return Alexa.getRequestType(handlerInput.requestEnvelope) === 'PlaybackController.PlayCommandIssued';
    },
    async handle(handlerInput) {
        const { profileId, session } = await registerEchoFromHandlerInput(handlerInput);
        const pb = session.playbackState;
        if (pb.streamUrl && pb.streamUrl.startsWith('https://')) {
            pb.state = 'PLAYING';
            pb.lastUpdatedTimestamp = Date.now();
            broadcastStateToMobile(profileId);
            return buildAudioPlayerPlayDirective(handlerInput.responseBuilder, pb, 'REPLACE_ALL').getResponse();
        }
        return handlerInput.responseBuilder.getResponse();
    }
};

const NextAndPreviousHandler = {
    canHandle(handlerInput) {
        const type = Alexa.getRequestType(handlerInput.requestEnvelope);
        if (
            type === 'PlaybackController.NextCommandIssued' ||
            type === 'PlaybackController.PreviousCommandIssued'
        ) {
            return true;
        }
        if (type === 'IntentRequest') {
            const name = Alexa.getIntentName(handlerInput.requestEnvelope);
            return name === 'AMAZON.NextIntent' || name === 'AMAZON.PreviousIntent';
        }
        return false;
    },
    async handle(handlerInput) {
        const { profileId, session } = await registerEchoFromHandlerInput(handlerInput);
        const type = Alexa.getRequestType(handlerInput.requestEnvelope);
        const isNext =
            type === 'PlaybackController.NextCommandIssued' ||
            (type === 'IntentRequest' && Alexa.getIntentName(handlerInput.requestEnvelope) === 'AMAZON.NextIntent');

        if (isNext && session.queue.length > 0) {
            const nextTrack = session.queue.shift();
            session.playbackState = {
                ...session.playbackState,
                state: 'PLAYING',
                streamUrl: nextTrack.streamUrl,
                token: nextTrack.token || `track_${Date.now()}`,
                title: nextTrack.title,
                artist: nextTrack.artist,
                artworkUrl: nextTrack.artworkUrl || '',
                offsetInMilliseconds: 0,
                durationMs: nextTrack.durationMs || 0,
                lastUpdatedTimestamp: Date.now()
            };
            broadcastStateToMobile(profileId, 'TRACK_CHANGED');
            return buildAudioPlayerPlayDirective(
                handlerInput.responseBuilder,
                session.playbackState,
                'REPLACE_ALL'
            ).getResponse();
        }

        // Notify Android app over WebSocket so the app advances its queue and pushes the next URL
        broadcastStateToMobile(profileId, isNext ? 'REMOTE_NEXT_REQUESTED' : 'REMOTE_PREV_REQUESTED');
        return handlerInput.responseBuilder.getResponse();
    }
};

const AudioPlayerEventHandler = {
    canHandle(handlerInput) {
        return Alexa.getRequestType(handlerInput.requestEnvelope).startsWith('AudioPlayer.');
    },
    async handle(handlerInput) {
        const { profileId, session } = await registerEchoFromHandlerInput(handlerInput);
        const requestType = Alexa.getRequestType(handlerInput.requestEnvelope);
        const request = handlerInput.requestEnvelope.request;
        const pb = session.playbackState;

        switch (requestType) {
            case 'AudioPlayer.PlaybackStarted':
                pb.state = 'PLAYING';
                pb.token = request.token || pb.token;
                pb.offsetInMilliseconds = request.offsetInMilliseconds || 0;
                pb.lastUpdatedTimestamp = Date.now();
                broadcastStateToMobile(profileId);
                break;

            case 'AudioPlayer.PlaybackStopped':
                pb.state = 'PAUSED';
                pb.offsetInMilliseconds = request.offsetInMilliseconds || pb.offsetInMilliseconds;
                pb.lastUpdatedTimestamp = Date.now();
                broadcastStateToMobile(profileId);
                break;

            case 'AudioPlayer.PlaybackNearlyFinished':
                // Enqueue next track in queue seamlessly (gapless / queue handoff)
                if (session.queue.length > 0) {
                    const nextTrack = session.queue.shift();
                    const previousToken = pb.token;
                    const nextState = {
                        ...pb,
                        streamUrl: nextTrack.streamUrl,
                        token: nextTrack.token || `track_${Date.now()}`,
                        title: nextTrack.title,
                        artist: nextTrack.artist,
                        artworkUrl: nextTrack.artworkUrl || '',
                        offsetInMilliseconds: 0
                    };
                    return buildAudioPlayerPlayDirective(
                        handlerInput.responseBuilder,
                        nextState,
                        'ENQUEUE',
                        previousToken
                    ).getResponse();
                } else {
                    broadcastStateToMobile(profileId, 'PLAYBACK_NEARLY_FINISHED');
                }
                break;

            case 'AudioPlayer.PlaybackFinished':
                pb.state = 'IDLE';
                pb.offsetInMilliseconds = 0;
                pb.lastUpdatedTimestamp = Date.now();
                broadcastStateToMobile(profileId, 'PLAYBACK_FINISHED');
                break;

            case 'AudioPlayer.PlaybackFailed':
                console.error('[AudioPlayer.PlaybackFailed]', request.error);
                pb.state = 'STOPPED';
                broadcastStateToMobile(profileId, 'PLAYBACK_ERROR');
                break;
        }

        return handlerInput.responseBuilder.getResponse();
    }
};

const SkillMessagingHandler = {
    canHandle(handlerInput) {
        return Alexa.getRequestType(handlerInput.requestEnvelope) === 'Messaging.MessageReceived';
    },
    async handle(handlerInput) {
        const { profileId, session } = await registerEchoFromHandlerInput(handlerInput);
        const message = handlerInput.requestEnvelope.request.message;
        console.log('[Messaging.MessageReceived] for profile:', profileId, message);
        broadcastStateToMobile(profileId, 'SKILL_MESSAGE_ACK');
        return handlerInput.responseBuilder.getResponse();
    }
};

const skillBuilder = Alexa.SkillBuilders.custom()
    .addRequestHandlers(
        LaunchAndPlayHandler,
        PauseAndStopHandler,
        PlaybackControllerResumeHandler,
        NextAndPreviousHandler,
        AudioPlayerEventHandler,
        SkillMessagingHandler
    );

const skill = skillBuilder.create();
const adapter = new ExpressAdapter(skill, false, false);

// Register Alexa Webhook route BEFORE express.json() middleware
app.post('/alexa/webhook', adapter.getRequestHandlers());

// ============================================================================
// 4. REST API FOR ANDROID MOBILE APP
// ============================================================================

app.use(cors());
app.use(express.json());

async function requireAuth(req, res, next) {
    const authHeader = req.headers.authorization || '';
    const token = authHeader.replace(/^Bearer\s+/i, '').trim();
    const fallbackProfileId = req.headers['x-amazon-profile-id'] || 'default_user';

    if (token) {
        const profile = await verifyLwaAccessToken(token);
        if (profile && profile.user_id) {
            req.profileId = profile.user_id;
            return next();
        }
    }
    req.profileId = fallbackProfileId;
    next();
}

/**
 * GET /api/alexa/devices
 * Returns the Echo devices registered to the user's Amazon account.
 */
app.get('/api/alexa/devices', requireAuth, (req, res) => {
    const session = getOrCreateSession(req.profileId);
    res.json({
        profileId: req.profileId,
        activeDeviceId: session.playbackState.activeDeviceId,
        devices: Array.from(session.devices.values()),
        playbackState: session.playbackState
    });
});

/**
 * POST /api/alexa/play
 * Receives track stream command from the Android app and queues/dispatches it to the Echo.
 * Body: {
 *   deviceId?: string,
 *   streamUrl: string,        // MUST be valid HTTPS audio stream
 *   title: string,
 *   artist: string,
 *   artworkUrl?: string,
 *   offsetInMilliseconds?: number,
 *   durationMs?: number,
 *   enqueue?: boolean
 * }
 */
app.post('/api/alexa/play', requireAuth, async (req, res) => {
    const {
        deviceId,
        streamUrl,
        title,
        artist,
        artworkUrl,
        offsetInMilliseconds = 0,
        durationMs = 0,
        enqueue = false
    } = req.body;

    if (!streamUrl || !streamUrl.startsWith('https://')) {
        return res.status(400).json({
            error: 'Alexa AudioPlayer requires a valid HTTPS stream URL (https://...)'
        });
    }

    const session = getOrCreateSession(req.profileId);
    const token = `frmusic_${Date.now()}`;

    if (enqueue) {
        session.queue.push({
            streamUrl,
            token,
            title: title || 'FrMusic4all',
            artist: artist || '',
            artworkUrl: artworkUrl || '',
            durationMs
        });
    } else {
        session.playbackState = {
            state: 'PLAYING',
            streamUrl,
            token,
            title: title || 'FrMusic4all',
            artist: artist || '',
            artworkUrl: artworkUrl || '',
            offsetInMilliseconds,
            durationMs,
            lastUpdatedTimestamp: Date.now(),
            activeDeviceId: deviceId || session.playbackState.activeDeviceId
        };
    }

    // Notify Skill via Alexa Skill Messaging API
    const messageDispatched = await sendSkillMessageToUser(
        session.alexaUserId,
        session.apiEndpoint,
        {
            action: 'PLAY_STREAM',
            deviceId: session.playbackState.activeDeviceId,
            streamUrl,
            title,
            artist,
            offsetInMilliseconds,
            token
        }
    );

    broadcastStateToMobile(req.profileId, 'PLAY_COMMAND_QUEUED');

    res.json({
        ok: true,
        skillMessageSent: messageDispatched,
        playbackState: session.playbackState
    });
});

/**
 * POST /api/alexa/control
 * Handles remote Play, Pause, Next, Previous, and Seek from the Android app.
 * Body: { action: 'PLAY' | 'PAUSE' | 'NEXT' | 'PREVIOUS' | 'SEEK', positionMs?: number }
 */
app.post('/api/alexa/control', requireAuth, async (req, res) => {
    const { action, positionMs } = req.body;
    const session = getOrCreateSession(req.profileId);
    const pb = session.playbackState;

    switch (action) {
        case 'PAUSE':
            if (pb.state === 'PLAYING' && pb.lastUpdatedTimestamp) {
                pb.offsetInMilliseconds += Math.max(0, Date.now() - pb.lastUpdatedTimestamp);
            }
            pb.state = 'PAUSED';
            pb.lastUpdatedTimestamp = Date.now();
            break;

        case 'PLAY':
            pb.state = 'PLAYING';
            pb.lastUpdatedTimestamp = Date.now();
            break;

        case 'SEEK':
            if (typeof positionMs === 'number') {
                pb.offsetInMilliseconds = Math.max(0, positionMs);
                pb.lastUpdatedTimestamp = Date.now();
            }
            break;

        case 'NEXT':
        case 'PREVIOUS':
            break;
    }

    await sendSkillMessageToUser(session.alexaUserId, session.apiEndpoint, {
        action,
        positionMs: pb.offsetInMilliseconds
    });

    broadcastStateToMobile(req.profileId);
    res.json({ ok: true, playbackState: pb });
});

// ============================================================================
// 5. WEBSOCKET SERVER (/ws/alexa)
// ============================================================================

wss.on('connection', (ws, req) => {
    const url = new URL(req.url, `http://${req.headers.host}`);
    const profileId = url.searchParams.get('profileId') || 'default_user';

    if (!wsClientsByProfile.has(profileId)) {
        wsClientsByProfile.set(profileId, new Set());
    }
    wsClientsByProfile.get(profileId).add(ws);

    // Send initial state snapshot immediately on connect
    broadcastStateToMobile(profileId, 'INITIAL_SYNC');

    ws.on('message', (raw) => {
        try {
            const msg = JSON.parse(raw.toString());
            const session = getOrCreateSession(profileId);
            if (msg.type === 'SEEK' && typeof msg.positionMs === 'number') {
                session.playbackState.offsetInMilliseconds = msg.positionMs;
                session.playbackState.lastUpdatedTimestamp = Date.now();
                broadcastStateToMobile(profileId);
            }
        } catch (err) {
            console.error('[WS] Invalid message:', err.message);
        }
    });

    ws.on('close', () => {
        const set = wsClientsByProfile.get(profileId);
        if (set) {
            set.delete(ws);
            if (set.size === 0) wsClientsByProfile.delete(profileId);
        }
    });
});

server.listen(PORT, () => {
    console.log(`FrMusic4all Alexa Cast Backend listening on port ${PORT}`);
});
