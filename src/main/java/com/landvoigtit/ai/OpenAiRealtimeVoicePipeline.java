package com.landvoigtit.ai;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.session.CallSession;
import io.vertx.core.Vertx;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Realtime AI Voice Pipeline bridging call audio with OpenAI Realtime API over WebSocket.
 * Leverages native G.711 A-law / u-law audio formats.
 */
public class OpenAiRealtimeVoicePipeline implements AiVoiceSession {

    private static final Logger LOG = Logger.getLogger(OpenAiRealtimeVoicePipeline.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Vertx vertx;
    private final VoiceGatewayConfig config;
    private CallSession callSession;

    private WebSocketClient webSocketClient;
    private WebSocket webSocket;
    private final AtomicBoolean connected = new AtomicBoolean(false);

    public OpenAiRealtimeVoicePipeline(final Vertx vertx, final VoiceGatewayConfig config) {
        this.vertx = vertx;
        this.config = config;
    }

    @Override
    public void start(final CallSession callSession) {
        this.callSession = callSession;
        final String apiKey = config.ai().apiKey().orElse("");
        if (apiKey.isBlank()) {
            LOG.warnf("[%s] No voice.ai.api-key configured! OpenAI Realtime session will fail.", callSession.getCallId());
            return;
        }

        final String rawUrl = config.ai().wsUrl().orElse(
                "wss://api.openai.com/v1/realtime?model=" + config.ai().model()
        );

        try {
            final URI uri = URI.create(rawUrl);
            final boolean isSsl = "wss".equalsIgnoreCase(uri.getScheme()) || uri.getPort() == 443;
            final int port = (uri.getPort() != -1) ? uri.getPort() : (isSsl ? 443 : 80);
            final String host = uri.getHost();
            final String path = (uri.getRawPath() != null ? uri.getRawPath() : "/")
                    + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");

            final WebSocketClientOptions clientOptions = new WebSocketClientOptions().setSsl(isSsl);
            webSocketClient = vertx.createWebSocketClient(clientOptions);

            final WebSocketConnectOptions wsOptions = new WebSocketConnectOptions()
                    .setHost(host)
                    .setPort(port)
                    .setURI(path)
                    .setSsl(isSsl)
                    .addHeader("Authorization", "Bearer " + apiKey)
                    .addHeader("OpenAI-Beta", "realtime=v1");

            webSocketClient.connect(wsOptions).onComplete(ar -> {
                if (ar.succeeded()) {
                    webSocket = ar.result();
                    connected.set(true);
                    LOG.infof("[%s] Connected to OpenAI Realtime WebSocket: %s", callSession.getCallId(), host);

                    webSocket.textMessageHandler(this::handleInboundWsMessage);
                    webSocket.closeHandler(v -> {
                        LOG.infof("[%s] OpenAI Realtime WebSocket closed", callSession.getCallId());
                        connected.set(false);
                    });
                    webSocket.exceptionHandler(ex -> {
                        LOG.warnf("[%s] OpenAI WebSocket error: %s", callSession.getCallId(), ex.getMessage());
                    });

                    // Send initial session configuration
                    sendSessionConfig();
                } else {
                    LOG.errorf("[%s] Failed to connect to OpenAI Realtime API: %s",
                            callSession.getCallId(), ar.cause().getMessage());
                }
            });

        } catch (final Exception e) {
            LOG.errorf("[%s] Failed to initialize OpenAI Realtime WebSocket: %s", callSession.getCallId(), e.getMessage());
        }
    }

    private void sendSessionConfig() {
        if (!connected.get() || webSocket == null) return;

        try {
            final String audioFormat = (callSession.getPayloadType() == 8) ? "g711_alaw" : "g711_ulaw";
            final String prompt = config.ai().systemPrompt().orElse(
                    "You are a helpful and concise voice assistant answering an incoming telephone call. Keep responses natural, brief, and conversational."
            );

            final ObjectNode root = MAPPER.createObjectNode();
            root.put("type", "session.update");

            final ObjectNode sessionNode = root.putObject("session");
            final ArrayNode modalities = sessionNode.putArray("modalities");
            modalities.add("text");
            modalities.add("audio");

            sessionNode.put("instructions", prompt);
            sessionNode.put("voice", "alloy");
            sessionNode.put("input_audio_format", audioFormat);
            sessionNode.put("output_audio_format", audioFormat);

            final ObjectNode turnDetection = sessionNode.putObject("turn_detection");
            turnDetection.put("type", "server_vad");

            webSocket.writeTextMessage(MAPPER.writeValueAsString(root));
            LOG.infof("[%s] Sent OpenAI session.update configuration with format %s", callSession.getCallId(), audioFormat);

        } catch (final Exception e) {
            LOG.warnf("[%s] Error sending session config: %s", callSession.getCallId(), e.getMessage());
        }
    }

    private void handleInboundWsMessage(final String text) {
        try {
            final JsonNode json = MAPPER.readTree(text);
            final String type = json.path("type").asString("");

            if ("response.audio.delta".equals(type)) {
                final String deltaBase64 = json.path("delta").asString("");
                if (deltaBase64 != null && !deltaBase64.isEmpty()) {
                    final byte[] audioBytes = Base64.getDecoder().decode(deltaBase64);
                    callSession.sendOutboundG711Audio(audioBytes);
                }
            } else if ("response.audio.done".equals(type) || "response.done".equals(type)) {
                callSession.setAiSpeaking(false);
            } else if ("input_audio_buffer.speech_started".equals(type)) {
                // OpenAI server VAD detected caller interruption
                LOG.infof("[%s] OpenAI server VAD detected speech started. Flushing RTP queue.", callSession.getCallId());
                callSession.getRtpSession().flushOutboundAudio();
                callSession.setAiSpeaking(false);
            } else if ("error".equals(type)) {
                LOG.warnf("[%s] OpenAI error event: %s", callSession.getCallId(), json.path("error").toString());
            }
        } catch (final Exception e) {
            LOG.warnf("[%s] Error handling inbound OpenAI event: %s", callSession.getCallId(), e.getMessage());
        }
    }

    @Override
    public void onCallerAudio(final byte[] g711Frame, final short[] pcm16Frame, final VadState vadState) {
        if (!connected.get() || webSocket == null || g711Frame == null || g711Frame.length == 0) {
            return;
        }

        try {
            final String base64Audio = Base64.getEncoder().encodeToString(g711Frame);
            final ObjectNode appendMsg = MAPPER.createObjectNode();
            appendMsg.put("type", "input_audio_buffer.append");
            appendMsg.put("audio", base64Audio);
            webSocket.writeTextMessage(MAPPER.writeValueAsString(appendMsg));
        } catch (final Exception e) {
            LOG.debugf("[%s] Error sending caller audio to OpenAI: %s", callSession.getCallId(), e.getMessage());
        }
    }

    @Override
    public void onBargeIn() {
        if (!connected.get() || webSocket == null) return;
        try {
            final ObjectNode cancelMsg = MAPPER.createObjectNode();
            cancelMsg.put("type", "response.cancel");
            webSocket.writeTextMessage(MAPPER.writeValueAsString(cancelMsg));

            final ObjectNode clearMsg = MAPPER.createObjectNode();
            clearMsg.put("type", "input_audio_buffer.clear");
            webSocket.writeTextMessage(MAPPER.writeValueAsString(clearMsg));
        } catch (final Exception e) {
            LOG.debugf("[%s] Error sending cancel/clear to OpenAI: %s", callSession.getCallId(), e.getMessage());
        }
    }

    @Override
    public void close() {
        connected.set(false);
        if (webSocket != null) {
            try {
                webSocket.close();
            } catch (Exception ignored) {}
        }
        if (webSocketClient != null) {
            try {
                webSocketClient.close();
            } catch (final Exception ignored) {}
        }
    }
}
