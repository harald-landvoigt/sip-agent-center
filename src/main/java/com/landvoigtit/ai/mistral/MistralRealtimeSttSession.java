package com.landvoigtit.ai.mistral;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.landvoigtit.audio.PcmCodec;
import com.landvoigtit.config.VoiceGatewayConfig;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import org.jboss.logging.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manages a single utterance lifecycle over Mistral's Realtime Transcription WebSocket
 * (/v1/audio/transcriptions/realtime). Can be pre-warmed while idle at zero audio cost.
 */
public final class MistralRealtimeSttSession implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MistralRealtimeSttSession.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int STT_SAMPLE_RATE = 16000;

    private final String callId;
    private final WebSocketClient webSocketClient;
    private final VoiceGatewayConfig.MistralConfig config;
    private final String language;
    private final String apiKey;

    private final Queue<String> pendingAudioFrames = new ConcurrentLinkedQueue<>();
    private final StringBuilder partialTranscript = new StringBuilder();
    private final CompletableFuture<String> transcriptFuture = new CompletableFuture<>();
    private final AtomicBoolean sessionReady = new AtomicBoolean(false);
    private final AtomicBoolean endRequested = new AtomicBoolean(false);
    private final AtomicBoolean endSent = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile WebSocket webSocket;

    public MistralRealtimeSttSession(
            final String callId,
            final WebSocketClient webSocketClient,
            final VoiceGatewayConfig.MistralConfig config,
            final String language,
            final String apiKey) {
        this.callId = callId;
        this.webSocketClient = webSocketClient;
        this.config = config;
        this.language = language;
        this.apiKey = apiKey;
    }

    public void connect() {
        final String encodedModel = URLEncoder.encode(config.sttModel(), StandardCharsets.UTF_8);
        final MistralUriHelper.Endpoint endpoint = MistralUriHelper.resolve(
                config.wsBaseUrl(),
                "/v1/audio/transcriptions/realtime?model=" + encodedModel
        );

        final WebSocketConnectOptions options = new WebSocketConnectOptions()
                .setHost(endpoint.host())
                .setPort(endpoint.port())
                .setURI(endpoint.uri())
                .setSsl(endpoint.ssl())
                .addHeader("Authorization", "Bearer " + apiKey);

        webSocketClient.connect(options).onComplete(ar -> {
            if (ar.failed()) {
                LOG.warnf("[%s] Mistral STT WebSocket connect failed: %s", callId, ar.cause().getMessage());
                completeTranscriptFallback();
                return;
            }
            attachWebSocket(ar.result());
        });
    }

    public void appendAudio16k(final short[] pcm16At16k) {
        if (closed.get() || endRequested.get() || pcm16At16k == null || pcm16At16k.length == 0) {
            return;
        }
        final byte[] leBytes = PcmCodec.shortsToLittleEndianBytes(pcm16At16k);
        final String base64 = Base64.getEncoder().encodeToString(leBytes);

        if (sessionReady.get()) {
            sendAudioFrame(base64);
        } else {
            pendingAudioFrames.add(base64);
        }
    }

    public CompletableFuture<String> finishAndTranscribe() {
        if (closed.get()) {
            completeTranscriptFallback();
            return transcriptFuture;
        }
        endRequested.set(true);
        if (sessionReady.get()) {
            flushQueuedAudioAndEnd();
        }
        return transcriptFuture;
    }

    private void attachWebSocket(final WebSocket socket) {
        if (closed.get()) {
            socket.close();
            return;
        }
        this.webSocket = socket;
        socket.textMessageHandler(this::handleInboundMessage);
        socket.closeHandler(v -> completeTranscriptFallback());
        socket.exceptionHandler(ex -> {
            LOG.warnf("[%s] Mistral STT WebSocket error: %s", callId, ex.getMessage());
            completeTranscriptFallback();
        });
    }

    private void handleInboundMessage(final String text) {
        try {
            final JsonNode json = MAPPER.readTree(text);
            final String type = json.path("type").asText("");

            switch (type) {
                case "session.created" -> sendSessionUpdate();
                case "session.updated" -> onSessionReady();
                case "transcription.text.delta" -> appendDeltaText(json);
                case "transcription.done" -> onTranscriptionDone(json);
                case "error" -> onServerError(json);
                default -> LOG.debugf("[%s] Ignored Mistral STT event: %s", callId, type);
            }
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to parse Mistral STT message: %s", callId, e.getMessage());
        }
    }

    private void sendSessionUpdate() {
        final WebSocket socket = webSocket;
        if (socket == null || closed.get()) {
            return;
        }
        try {
            final ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "session.update");
            final ObjectNode session = root.putObject("session");
            final ObjectNode format = session.putObject("audio_format");
            format.put("encoding", "pcm_s16le");
            format.put("sample_rate", STT_SAMPLE_RATE);
            if (language != null && !language.isBlank()) {
                session.put("language", language.trim());
            }
            socket.writeTextMessage(MAPPER.writeValueAsString(root));
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to send Mistral STT session.update: %s", callId, e.getMessage());
        }
    }

    private void onSessionReady() {
        sessionReady.set(true);
        flushQueuedAudioAndEnd();
    }

    private void flushQueuedAudioAndEnd() {
        String frame = pendingAudioFrames.poll();
        while (frame != null) {
            sendAudioFrame(frame);
            frame = pendingAudioFrames.poll();
        }
        if (endRequested.get() && endSent.compareAndSet(false, true)) {
            sendInputAudioEnd();
        }
    }

    private void sendAudioFrame(final String base64Audio) {
        final WebSocket socket = webSocket;
        if (socket == null || closed.get()) {
            return;
        }
        try {
            final ObjectNode msg = MAPPER.createObjectNode();
            msg.put("type", "input_audio.append");
            msg.put("audio", base64Audio);
            socket.writeTextMessage(MAPPER.writeValueAsString(msg));
        } catch (final Exception e) {
            LOG.debugf("[%s] Failed to send STT audio chunk: %s", callId, e.getMessage());
        }
    }

    private void sendInputAudioEnd() {
        final WebSocket socket = webSocket;
        if (socket == null || closed.get()) {
            completeTranscriptFallback();
            return;
        }
        try {
            final ObjectNode msg = MAPPER.createObjectNode();
            msg.put("type", "input_audio.end");
            socket.writeTextMessage(MAPPER.writeValueAsString(msg));
        } catch (final Exception e) {
            LOG.warnf("[%s] Failed to send input_audio.end: %s", callId, e.getMessage());
            completeTranscriptFallback();
        }
    }

    private void appendDeltaText(final JsonNode json) {
        final String delta = json.hasNonNull("text")
                ? json.path("text").asText("")
                : json.path("delta").asText("");
        if (!delta.isEmpty()) {
            synchronized (partialTranscript) {
                partialTranscript.append(delta);
            }
        }
    }

    private void onTranscriptionDone(final JsonNode json) {
        final String doneText = json.path("text").asText("").trim();
        final String resolved = !doneText.isEmpty() ? doneText : getPartialTranscript();
        transcriptFuture.complete(resolved);
        close();
    }

    private void onServerError(final JsonNode json) {
        LOG.warnf("[%s] Mistral STT server error: %s", callId, json.toString());
        completeTranscriptFallback();
    }

    private void completeTranscriptFallback() {
        if (!transcriptFuture.isDone()) {
            transcriptFuture.complete(getPartialTranscript());
        }
    }

    private String getPartialTranscript() {
        synchronized (partialTranscript) {
            return partialTranscript.toString().trim();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        pendingAudioFrames.clear();
        completeTranscriptFallback();
        final WebSocket socket = webSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (final Exception ignored) {
                // Socket already closing
            }
        }
    }
}
