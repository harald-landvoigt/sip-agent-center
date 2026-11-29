package com.landvoigtit.ai.mistral;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.landvoigtit.audio.PcmCodec.LittleEndianFloat32PcmStreamDecoder;
import com.landvoigtit.config.VoiceGatewayConfig;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import org.jboss.logging.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Persistent WebSocket client for Mistral Realtime TTS (/v1/audio/speech/realtime).
 * Streams LLM text deltas in, decodes pcm_f32le (response_format=pcm) audio chunks out
 * at 8kHz telephony rate, and supports instant barge-in reset by rotating the active
 * generation and socket.
 */
public final class MistralRealtimeTtsSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MistralRealtimeTtsSession.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int TELEPHONY_SAMPLE_RATE = 8000;

    private record OutboundCommand(long generation, String payload) {}

    private final String callId;
    private final WebSocketClient webSocketClient;
    private final VoiceGatewayConfig.MistralConfig config;
    private final String apiKey;
    private final Consumer<short[]> onAudio8k;
    private final Runnable onSpeechDone;
    private final LittleEndianFloat32PcmStreamDecoder pcmDecoder;

    private final Queue<OutboundCommand> pendingCommands = new ConcurrentLinkedQueue<>();
    private final AtomicLong activeGeneration = new AtomicLong(1L);
    private final AtomicBoolean sessionReady = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile WebSocket webSocket;

    public MistralRealtimeTtsSession(
            final String callId,
            final WebSocketClient webSocketClient,
            final VoiceGatewayConfig.MistralConfig config,
            final String apiKey,
            final Consumer<short[]> onAudio8k,
            final Runnable onSpeechDone) {
        this.callId = callId;
        this.webSocketClient = webSocketClient;
        this.config = config;
        this.apiKey = apiKey;
        this.onAudio8k = onAudio8k;
        this.onSpeechDone = onSpeechDone;
        this.pcmDecoder = new LittleEndianFloat32PcmStreamDecoder(config.ttsSampleRate(), TELEPHONY_SAMPLE_RATE);
    }

    public void connect() {
        openSocket(activeGeneration.get());
    }

    public void appendText(final String textDelta) {
        if (closed.get() || textDelta == null || textDelta.isEmpty()) {
            return;
        }
        final ObjectNode msg = MAPPER.createObjectNode();
        msg.put("type", "input_text.append");
        msg.put("text", textDelta);
        enqueueOrSend(msg);
    }

    public void flushTurn() {
        if (closed.get()) {
            return;
        }
        final ObjectNode msg = MAPPER.createObjectNode();
        msg.put("type", "input_text.flush");
        enqueueOrSend(msg);
    }

    /**
     * Immediately drops queued text and stale server audio on barge-in,
     * rotating to a clean TTS WebSocket for the next turn.
     */
    public void resetForBargeIn() {
        if (closed.get()) {
            return;
        }
        final long nextGeneration = activeGeneration.incrementAndGet();
        sessionReady.set(false);
        connecting.set(false);
        pendingCommands.clear();
        pcmDecoder.reset();
        closeCurrentSocket();
        openSocket(nextGeneration);
    }

    private void openSocket(final long socketGeneration) {
        if (closed.get() || activeGeneration.get() != socketGeneration) {
            return;
        }
        connecting.set(true);
        final String encodedModel = URLEncoder.encode(config.ttsModel(), StandardCharsets.UTF_8);
        final MistralUriHelper.Endpoint endpoint = MistralUriHelper.resolve(
                config.wsBaseUrl(),
                "/v1/audio/speech/realtime?model=" + encodedModel
        );

        final WebSocketConnectOptions options = new WebSocketConnectOptions()
                .setHost(endpoint.host())
                .setPort(endpoint.port())
                .setURI(endpoint.uri())
                .setSsl(endpoint.ssl())
                .addHeader("Authorization", "Bearer " + apiKey);

        webSocketClient.connect(options).onComplete(ar -> {
            if (activeGeneration.get() == socketGeneration) {
                connecting.set(false);
            }
            if (ar.failed()) {
                LOG.warnf("[%s] Mistral TTS WebSocket connect failed: %s", callId, ar.cause().getMessage());
                return;
            }
            attachSocket(ar.result(), socketGeneration);
        });
    }

    private void attachSocket(final WebSocket socket, final long socketGeneration) {
        if (closed.get() || activeGeneration.get() != socketGeneration) {
            socket.close();
            return;
        }
        this.webSocket = socket;
        socket.textMessageHandler(text -> handleInboundMessage(text, socketGeneration));
        socket.closeHandler(v -> {
            if (activeGeneration.get() == socketGeneration) {
                sessionReady.set(false);
                webSocket = null;
                if (!closed.get()) {
                    LOG.warnf("[%s] Mistral TTS WebSocket closed unexpectedly (gen=%d)", callId, socketGeneration);
                }
            }
        });
        socket.exceptionHandler(ex -> {
            if (activeGeneration.get() == socketGeneration) {
                LOG.warnf("[%s] Mistral TTS WebSocket error: %s", callId, ex.getMessage());
            }
        });
    }

    private void handleInboundMessage(final String text, final long socketGeneration) {
        if (closed.get() || activeGeneration.get() != socketGeneration) {
            return;
        }
        try {
            final JsonNode json = MAPPER.readTree(text);
            final String type = json.path("type").asText("");

            switch (type) {
                case "session.created" -> sendSessionUpdate(socketGeneration);
                case "session.updated" -> onSessionReady(socketGeneration);
                case "speech.audio.delta" -> onAudioDelta(json, socketGeneration);
                case "speech.audio.done" -> onSpeechDone.run();
                case "error" -> LOG.warnf("[%s] Mistral TTS server error: %s", callId, json.toString());
                default -> LOG.debugf("[%s] Ignored Mistral TTS event: %s", callId, type);
            }
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to parse Mistral TTS message: %s", callId, e.getMessage());
        }
    }

    private void sendSessionUpdate(final long socketGeneration) {
        final WebSocket socket = webSocket;
        if (socket == null || closed.get() || activeGeneration.get() != socketGeneration) {
            return;
        }
        try {
            final ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "session.update");
            final ObjectNode session = root.putObject("session");
            session.put("voice_id", config.voiceId());
            session.put("response_format", "pcm");
            socket.writeTextMessage(MAPPER.writeValueAsString(root));
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to send Mistral TTS session.update: %s", callId, e.getMessage());
        }
    }

    private void onSessionReady(final long socketGeneration) {
        if (activeGeneration.get() != socketGeneration) {
            return;
        }
        LOG.infof("[%s] Mistral TTS session ready (voice_id=%s, response_format=pcm)", callId, config.voiceId());
        sessionReady.set(true);
        flushPendingCommands(socketGeneration);
    }

    private void onAudioDelta(final JsonNode json, final long socketGeneration) {
        if (activeGeneration.get() != socketGeneration) {
            return;
        }
        final String base64 = extractAudioBase64(json);
        if (base64.isEmpty()) {
            return;
        }
        final byte[] pcmBytes = Base64.getDecoder().decode(base64);
        final short[] pcm8k = pcmDecoder.decodeAndResample(pcmBytes);
        if (pcm8k.length > 0 && activeGeneration.get() == socketGeneration) {
            onAudio8k.accept(pcm8k);
        }
    }

    private static String extractAudioBase64(final JsonNode json) {
        final JsonNode dataNode = json.path("data");
        if (dataNode.hasNonNull("audio_data")) {
            return dataNode.path("audio_data").asText("");
        }
        if (json.hasNonNull("audio_data")) {
            return json.path("audio_data").asText("");
        }
        if (json.hasNonNull("delta")) {
            return json.path("delta").asText("");
        }
        return json.path("audio").asText("");
    }

    private void enqueueOrSend(final ObjectNode msg) {
        try {
            final long generation = activeGeneration.get();
            final String serialized = MAPPER.writeValueAsString(msg);
            if (sessionReady.get() && webSocket != null) {
                writeToSocket(serialized, generation);
                return;
            }
            pendingCommands.add(new OutboundCommand(generation, serialized));
            if (webSocket == null && connecting.compareAndSet(false, true)) {
                openSocket(generation);
            }
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to serialize TTS message: %s", callId, e.getMessage());
        }
    }

    private void flushPendingCommands(final long socketGeneration) {
        OutboundCommand cmd = pendingCommands.poll();
        while (cmd != null) {
            if (cmd.generation() == socketGeneration) {
                writeToSocket(cmd.payload(), socketGeneration);
            }
            cmd = pendingCommands.poll();
        }
    }

    private void writeToSocket(final String payload, final long expectedGeneration) {
        final WebSocket socket = webSocket;
        if (socket == null || closed.get() || activeGeneration.get() != expectedGeneration) {
            return;
        }
        socket.writeTextMessage(payload);
    }

    private void closeCurrentSocket() {
        final WebSocket socket = webSocket;
        webSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (final Exception ignored) {
                // Socket already closing
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        activeGeneration.incrementAndGet();
        sessionReady.set(false);
        pendingCommands.clear();
        pcmDecoder.reset();
        closeCurrentSocket();
    }
}
