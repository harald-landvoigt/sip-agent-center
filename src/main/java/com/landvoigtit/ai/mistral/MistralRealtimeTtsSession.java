package com.landvoigtit.ai.mistral;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.landvoigtit.audio.PcmCodec.LittleEndianFloat32PcmStreamDecoder;
import com.landvoigtit.config.VoiceGatewayConfig;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import org.jboss.logging.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Persistent WebSocket client for Mistral Realtime TTS (/v1/audio/speech/realtime).
 * Streams LLM text deltas in, decodes pcm_f32le (response_format=pcm) audio chunks out
 * at 8kHz telephony rate, recovers from unexpected socket drops, and supports instant
 * barge-in reset by rotating the active generation and socket.
 */
public final class MistralRealtimeTtsSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MistralRealtimeTtsSession.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int TELEPHONY_SAMPLE_RATE = 8000;
    private static final int MAX_CONSECUTIVE_RECONNECTS = 3;
    private static final int POLICY_BLOCKED_CLOSE_CODE = 4403;

    private record CloseOutcome(
            boolean shouldHandle,
            int audioChunks,
            int inflightChars,
            boolean wasFlushed,
            boolean replayTurn,
            boolean notifySpeechDone,
            long reconnectGeneration) {

        static CloseOutcome ignored() {
            return new CloseOutcome(false, 0, 0, false, false, false, 0L);
        }
    }

    private final String callId;
    private final WebSocketClient webSocketClient;
    private final VoiceGatewayConfig.MistralConfig config;
    private final String apiKey;
    private final Consumer<short[]> onAudio8k;
    private final Runnable onSpeechDone;
    private final BiConsumer<String, String> onError;
    private final BiConsumer<String, String> onTurnInterrupted;
    private final LittleEndianFloat32PcmStreamDecoder pcmDecoder;

    private final Object stateLock = new Object();
    private final Deque<String> pendingCommands = new ArrayDeque<>();
    private final StringBuilder inflightTurnText = new StringBuilder();

    private long activeGeneration = 1L;
    private boolean sessionReady;
    private boolean connecting;
    private boolean closed;
    private boolean inflightTurnFlushed;
    private boolean turnReplayAttempted;
    private int turnAudioChunksReceived;
    private int consecutiveReconnects;
    private WebSocket webSocket;

    public MistralRealtimeTtsSession(
            final String callId,
            final WebSocketClient webSocketClient,
            final VoiceGatewayConfig.MistralConfig config,
            final String apiKey,
            final Consumer<short[]> onAudio8k,
            final Runnable onSpeechDone) {
        this(callId, webSocketClient, config, apiKey, onAudio8k, onSpeechDone, (stage, detail) -> {}, (stage, detail) -> {});
    }

    public MistralRealtimeTtsSession(
            final String callId,
            final WebSocketClient webSocketClient,
            final VoiceGatewayConfig.MistralConfig config,
            final String apiKey,
            final Consumer<short[]> onAudio8k,
            final Runnable onSpeechDone,
            final BiConsumer<String, String> onError) {
        this(callId, webSocketClient, config, apiKey, onAudio8k, onSpeechDone, onError, (stage, detail) -> {});
    }

    public MistralRealtimeTtsSession(
            final String callId,
            final WebSocketClient webSocketClient,
            final VoiceGatewayConfig.MistralConfig config,
            final String apiKey,
            final Consumer<short[]> onAudio8k,
            final Runnable onSpeechDone,
            final BiConsumer<String, String> onError,
            final BiConsumer<String, String> onTurnInterrupted) {
        this.callId = callId;
        this.webSocketClient = webSocketClient;
        this.config = config;
        this.apiKey = apiKey;
        this.onAudio8k = onAudio8k;
        this.onSpeechDone = onSpeechDone;
        this.onError = (onError != null) ? onError : (stage, detail) -> {};
        this.onTurnInterrupted = (onTurnInterrupted != null) ? onTurnInterrupted : (stage, detail) -> {};
        this.pcmDecoder = new LittleEndianFloat32PcmStreamDecoder(config.ttsSampleRate(), TELEPHONY_SAMPLE_RATE);
    }

    public void connect() {
        final long generation;
        synchronized (stateLock) {
            if (closed || webSocket != null || connecting) {
                return;
            }
            connecting = true;
            generation = activeGeneration;
        }
        openSocket(generation);
    }

    public void appendText(final String textDelta) {
        if (textDelta == null || textDelta.isEmpty()) {
            return;
        }
        final String serialized = serializeAppendText(textDelta);
        if (serialized == null) {
            return;
        }
        final long reconnectGeneration;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            inflightTurnText.append(textDelta);
            inflightTurnFlushed = false;
            reconnectGeneration = sendOrQueueLocked(serialized);
        }
        if (reconnectGeneration > 0L) {
            openSocket(reconnectGeneration);
        }
    }

    public void flushTurn() {
        final String serialized = serializeFlushTurn();
        if (serialized == null) {
            return;
        }
        final long reconnectGeneration;
        final boolean emptyTurn;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            if (!hasActiveTurnLocked()) {
                emptyTurn = true;
                reconnectGeneration = 0L;
            } else {
                emptyTurn = false;
                inflightTurnFlushed = true;
                reconnectGeneration = sendOrQueueLocked(serialized);
            }
        }
        if (emptyTurn) {
            onSpeechDone.run();
            return;
        }
        if (reconnectGeneration > 0L) {
            openSocket(reconnectGeneration);
        }
    }

    public boolean hasActiveTurn() {
        synchronized (stateLock) {
            return !closed && hasActiveTurnLocked();
        }
    }

    /**
     * Aborts an in-flight TTS turn without tearing down an idle healthy WebSocket.
     */
    public void abortInflightTurn() {
        final long nextGeneration;
        final WebSocket previousSocket;
        synchronized (stateLock) {
            if (closed || !hasActiveTurnLocked()) {
                return;
            }
            previousSocket = webSocket;
            nextGeneration = rotateSocketStateLocked();
        }
        closeSocketQuietly(previousSocket);
        openSocket(nextGeneration);
    }

    /**
     * Immediately drops queued text and stale server audio on barge-in,
     * rotating to a clean TTS WebSocket for the next turn.
     */
    public void resetForBargeIn() {
        final long nextGeneration;
        final WebSocket previousSocket;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            previousSocket = webSocket;
            nextGeneration = rotateSocketStateLocked();
        }
        closeSocketQuietly(previousSocket);
        openSocket(nextGeneration);
    }

    private long rotateSocketStateLocked() {
        final long nextGeneration = ++activeGeneration;
        sessionReady = false;
        connecting = true;
        consecutiveReconnects = 0;
        pendingCommands.clear();
        clearInflightTurnLocked();
        pcmDecoder.reset();
        webSocket = null;
        return nextGeneration;
    }

    private void openSocket(final long socketGeneration) {
        final WebSocketConnectOptions options = buildConnectOptions();
        webSocketClient.connect(options).onComplete(ar -> {
            if (ar.failed()) {
                handleConnectFailure(socketGeneration, ar.cause());
                return;
            }
            attachSocket(ar.result(), socketGeneration);
        });
    }

    private WebSocketConnectOptions buildConnectOptions() {
        final String encodedModel = URLEncoder.encode(config.ttsModel(), StandardCharsets.UTF_8);
        final MistralUriHelper.Endpoint endpoint = MistralUriHelper.resolve(
                config.wsBaseUrl(),
                "/v1/audio/speech/realtime?model=" + encodedModel
        );
        return new WebSocketConnectOptions()
                .setHost(endpoint.host())
                .setPort(endpoint.port())
                .setURI(endpoint.uri())
                .setSsl(endpoint.ssl())
                .addHeader("Authorization", "Bearer " + apiKey);
    }

    private void handleConnectFailure(final long socketGeneration, final Throwable cause) {
        final boolean notifySpeechDone;
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration) {
                return;
            }
            connecting = false;
            notifySpeechDone = hasActiveTurnLocked();
            pendingCommands.clear();
            clearInflightTurnLocked();
            pcmDecoder.reset();
        }
        LOG.warnf("[%s] Mistral TTS WebSocket connect failed (gen=%d): %s",
                callId, socketGeneration, cause.getMessage());
        if (notifySpeechDone) {
            onError.accept("tts_connect_failed", cause.getMessage());
            onSpeechDone.run();
        }
    }

    private void attachSocket(final WebSocket socket, final long socketGeneration) {
        final boolean staleSocket;
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration) {
                staleSocket = true;
            } else {
                staleSocket = false;
                connecting = false;
                webSocket = socket;
            }
        }
        if (staleSocket) {
            closeSocketQuietly(socket);
            return;
        }
        socket.textMessageHandler(text -> handleInboundMessage(text, socketGeneration));
        socket.closeHandler(v -> handleSocketClosed(socket, socketGeneration));
        socket.exceptionHandler(ex -> {
            if (isActiveGeneration(socketGeneration)) {
                LOG.warnf("[%s] Mistral TTS WebSocket error (gen=%d): %s", callId, socketGeneration, ex.getMessage());
            }
        });
    }

    private void handleSocketClosed(final WebSocket socket, final long socketGeneration) {
        final Short closeCode = socket.closeStatusCode();
        final String closeReason = socket.closeReason();
        final CloseOutcome outcome = transitionOnUnexpectedClose(socketGeneration, closeCode);
        if (!outcome.shouldHandle()) {
            return;
        }
        LOG.warnf(
                "[%s] Mistral TTS WebSocket closed unexpectedly (gen=%d, code=%s, reason=%s, audioChunks=%d, inflightChars=%d, flushed=%s, replaying=%s, reconnecting=%s)",
                callId,
                socketGeneration,
                closeCode,
                (closeReason == null || closeReason.isBlank()) ? "<none>" : closeReason,
                outcome.audioChunks(),
                outcome.inflightChars(),
                outcome.wasFlushed(),
                outcome.replayTurn(),
                outcome.reconnectGeneration() > 0L
        );
        final String detail = String.format(
                "code=%s, reason=%s, audioChunks=%d, inflightChars=%d, flushed=%s, replaying=%s",
                closeCode,
                (closeReason == null || closeReason.isBlank()) ? "<none>" : closeReason,
                outcome.audioChunks(),
                outcome.inflightChars(),
                outcome.wasFlushed(),
                outcome.replayTurn()
        );
        if (outcome.audioChunks() > 0 || outcome.inflightChars() > 0) {
            onError.accept("tts_socket_closed", detail);
        }
        if (outcome.reconnectGeneration() > 0L) {
            openSocket(outcome.reconnectGeneration());
        }
        if (outcome.notifySpeechDone()) {
            onSpeechDone.run();
            if (outcome.reconnectGeneration() > 0L) {
                onTurnInterrupted.accept("tts_socket_closed", detail);
            }
        }
    }

    private CloseOutcome transitionOnUnexpectedClose(final long socketGeneration, final Short closeCode) {
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration) {
                return CloseOutcome.ignored();
            }
            final int audioChunks = turnAudioChunksReceived;
            final int inflightChars = inflightTurnText.length();
            final boolean wasFlushed = inflightTurnFlushed;
            final boolean hadActiveTurn = hasActiveTurnLocked();

            sessionReady = false;
            connecting = false;
            webSocket = null;
            pcmDecoder.reset();

            final long nextGeneration = ++activeGeneration;
            final boolean policyBlocked = closeCode != null && closeCode == POLICY_BLOCKED_CLOSE_CODE;
            final boolean canReconnect = consecutiveReconnects < MAX_CONSECUTIVE_RECONNECTS;
            final boolean replayTurn = canReconnect
                    && !policyBlocked
                    && inflightChars > 0
                    && audioChunks == 0
                    && !turnReplayAttempted;

            if (replayTurn) {
                prepareTurnReplayLocked(wasFlushed);
            } else {
                pendingCommands.clear();
                clearInflightTurnLocked();
            }

            long reconnectGeneration = 0L;
            if (canReconnect) {
                consecutiveReconnects++;
                connecting = true;
                reconnectGeneration = nextGeneration;
            }
            final boolean notifySpeechDone = !replayTurn && hadActiveTurn;
            return new CloseOutcome(
                    true, audioChunks, inflightChars, wasFlushed, replayTurn, notifySpeechDone, reconnectGeneration
            );
        }
    }

    private void prepareTurnReplayLocked(final boolean wasFlushed) {
        turnReplayAttempted = true;
        pendingCommands.clear();
        final String replayAppend = serializeAppendText(inflightTurnText.toString());
        if (replayAppend != null) {
            pendingCommands.addLast(replayAppend);
        }
        if (wasFlushed) {
            final String replayFlush = serializeFlushTurn();
            if (replayFlush != null) {
                pendingCommands.addLast(replayFlush);
            }
        }
    }

    private void handleInboundMessage(final String text, final long socketGeneration) {
        if (!isActiveGeneration(socketGeneration)) {
            return;
        }
        try {
            final JsonNode json = MAPPER.readTree(text);
            final String type = json.path("type").asString("");

            switch (type) {
                case "session.created" -> sendSessionUpdate(socketGeneration);
                case "session.updated" -> onSessionReady(socketGeneration);
                case "speech.audio.delta" -> onAudioDelta(json, socketGeneration);
                case "speech.audio.done" -> onSpeechDoneEvent(socketGeneration);
                case "error" -> onServerError(json, socketGeneration);
                default -> LOG.debugf("[%s] Ignored Mistral TTS event: %s", callId, type);
            }
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to parse Mistral TTS message: %s", callId, e.getMessage());
        }
    }

    private void sendSessionUpdate(final long socketGeneration) {
        final String payload = serializeSessionUpdate();
        if (payload == null) {
            return;
        }
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration || webSocket == null) {
                return;
            }
            webSocket.writeTextMessage(payload);
        }
    }

    private void onSessionReady(final long socketGeneration) {
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration || webSocket == null) {
                return;
            }
            consecutiveReconnects = 0;
            sessionReady = true;
            flushPendingCommandsLocked();
        }
        LOG.infof("[%s] Mistral TTS session ready (gen=%d, voice_id=%s, response_format=pcm)",
                callId, socketGeneration, config.voiceId());
    }

    private void onAudioDelta(final JsonNode json, final long socketGeneration) {
        final String base64 = extractAudioBase64(json);
        if (base64.isEmpty()) {
            return;
        }
        final byte[] pcmBytes = Base64.getDecoder().decode(base64);
        final short[] pcm8k;
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration) {
                return;
            }
            turnAudioChunksReceived++;
            pcm8k = pcmDecoder.decodeAndResample(pcmBytes);
        }
        if (pcm8k.length > 0 && isActiveGeneration(socketGeneration)) {
            onAudio8k.accept(pcm8k);
        }
    }

    private void onSpeechDoneEvent(final long socketGeneration) {
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration) {
                return;
            }
            clearInflightTurnLocked();
        }
        onSpeechDone.run();
    }

    private void onServerError(final JsonNode json, final long socketGeneration) {
        final boolean notifySpeechDone;
        final int audioChunks;
        final int inflightChars;
        synchronized (stateLock) {
            if (closed || activeGeneration != socketGeneration) {
                return;
            }
            notifySpeechDone = hasActiveTurnLocked();
            audioChunks = turnAudioChunksReceived;
            inflightChars = inflightTurnText.length();
            pendingCommands.clear();
            clearInflightTurnLocked();
            pcmDecoder.reset();
        }
        final String detail = json.toString();
        LOG.warnf("[%s] Mistral TTS server error (gen=%d, audioChunks=%d, inflightChars=%d): %s",
                callId, socketGeneration, audioChunks, inflightChars, detail);
        onError.accept("tts_server_error", detail);
        if (notifySpeechDone) {
            onSpeechDone.run();
            onTurnInterrupted.accept("tts_server_error", detail);
        }
    }

    private static String extractAudioBase64(final JsonNode json) {
        final JsonNode dataNode = json.path("data");
        if (dataNode.hasNonNull("audio_data")) {
            return dataNode.path("audio_data").asString("");
        }
        if (json.hasNonNull("audio_data")) {
            return json.path("audio_data").asString("");
        }
        if (json.hasNonNull("delta")) {
            return json.path("delta").asString("");
        }
        return json.path("audio").asString("");
    }

    private long sendOrQueueLocked(final String serialized) {
        if (sessionReady && webSocket != null) {
            webSocket.writeTextMessage(serialized);
            return 0L;
        }
        pendingCommands.addLast(serialized);
        if (webSocket == null && !connecting) {
            connecting = true;
            consecutiveReconnects = 0;
            return activeGeneration;
        }
        return 0L;
    }

    private void flushPendingCommandsLocked() {
        while (!pendingCommands.isEmpty() && webSocket != null && !closed) {
            webSocket.writeTextMessage(pendingCommands.pollFirst());
        }
    }

    private boolean isActiveGeneration(final long socketGeneration) {
        synchronized (stateLock) {
            return !closed && activeGeneration == socketGeneration;
        }
    }

    private boolean hasActiveTurnLocked() {
        return inflightTurnText.length() > 0 || turnAudioChunksReceived > 0;
    }

    private void clearInflightTurnLocked() {
        inflightTurnText.setLength(0);
        inflightTurnFlushed = false;
        turnAudioChunksReceived = 0;
        turnReplayAttempted = false;
    }

    private String serializeAppendText(final String textDelta) {
        final ObjectNode msg = MAPPER.createObjectNode();
        msg.put("type", "input_text.append");
        msg.put("text", textDelta);
        return serializeJson(msg);
    }

    private String serializeFlushTurn() {
        final ObjectNode msg = MAPPER.createObjectNode();
        msg.put("type", "input_text.flush");
        return serializeJson(msg);
    }

    private String serializeSessionUpdate() {
        final ObjectNode root = MAPPER.createObjectNode();
        root.put("type", "session.update");
        final ObjectNode session = root.putObject("session");
        session.put("voice_id", config.voiceId());
        session.put("response_format", "pcm");
        return serializeJson(root);
    }

    private String serializeJson(final ObjectNode msg) {
        try {
            return MAPPER.writeValueAsString(msg);
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to serialize TTS message: %s", callId, e.getMessage());
            return null;
        }
    }

    private static void closeSocketQuietly(final WebSocket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (final Exception ignored) {
            // Socket already closing
        }
    }

    @Override
    public void close() {
        final WebSocket previousSocket;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            closed = true;
            activeGeneration++;
            sessionReady = false;
            connecting = false;
            pendingCommands.clear();
            clearInflightTurnLocked();
            pcmDecoder.reset();
            previousSocket = webSocket;
            webSocket = null;
        }
        closeSocketQuietly(previousSocket);
    }
}
