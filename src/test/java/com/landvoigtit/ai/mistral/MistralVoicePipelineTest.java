package com.landvoigtit.ai.mistral;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.landvoigtit.audio.PcmCodec;
import com.landvoigtit.audio.VoiceActivityDetector;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.rtp.RtpEndpointSession;
import com.landvoigtit.rtp.RtpPortPool;
import com.landvoigtit.session.CallSession;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MistralVoicePipelineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String STATIC_CONTEXT = "Unsere Firma heisst Landvoigt IT in Wien.";

    private Vertx vertx;
    private HttpServer mockServer;
    private int serverPort;

    private final AtomicReference<String> capturedSttLanguage = new AtomicReference<>();
    private final AtomicReference<String> capturedTtsVoiceId = new AtomicReference<>();
    private final AtomicReference<String> capturedTtsResponseFormat = new AtomicReference<>();
    private final AtomicReference<Boolean> ttsUpdateHadForbiddenFields = new AtomicReference<>(false);
    private final AtomicReference<String> capturedSystemPrompt = new AtomicReference<>();
    private final List<String> synthesizedTexts = new CopyOnWriteArrayList<>();
    private final AtomicInteger sttAudioChunksReceived = new AtomicInteger();

    private CountDownLatch greetingSynthesizedLatch;
    private CountDownLatch replySynthesizedLatch;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        greetingSynthesizedLatch = new CountDownLatch(1);
        replySynthesizedLatch = new CountDownLatch(1);

        final HttpServerOptions serverOptions = new HttpServerOptions()
                .setMaxWebSocketFrameSize(4 * 1024 * 1024)
                .setMaxWebSocketMessageSize(8 * 1024 * 1024);
        mockServer = vertx.createHttpServer(serverOptions)
                .webSocketHandler(this::handleWebSocket)
                .requestHandler(req -> {
                    if ("/v1/chat/completions".equals(req.path())) {
                        handleChatRequest(req);
                    } else {
                        req.response().setStatusCode(404).end();
                    }
                });

        serverPort = mockServer.listen(0, "127.0.0.1")
                .toCompletionStage()
                .toCompletableFuture()
                .get(5, TimeUnit.SECONDS)
                .actualPort();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mockServer != null) {
            mockServer.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void testGreetingFullVoiceTurnAndBargeIn() throws Exception {
        final VoiceGatewayConfig config = createTestConfig(serverPort);
        final RtpPortPool portPool = new RtpPortPool();
        final int rtpPort = 18000;
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-test-call", vertx, rtpPort, "127.0.0.1", 18002, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-test-call",
                "sip:caller@test",
                "sip:agent@test",
                "local-tag",
                8,
                rtpSession,
                portPool,
                new VoiceActivityDetector(350.0, 600, 20)
        );

        final MistralVoicePipeline pipeline = new MistralVoicePipeline(vertx, config);
        callSession.setAiSession(pipeline);

        try {
            // 1. Call start triggers German TTS greeting (including a >64KB WebSocket audio frame)
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS), "Initial German greeting was not synthesized");
            assertEquals("voice_481", capturedTtsVoiceId.get());
            assertEquals("pcm", capturedTtsResponseFormat.get());
            assertEquals(Boolean.FALSE, ttsUpdateHadForbiddenFields.get());
            assertTrue(synthesizedTexts.stream().anyMatch(t -> t.contains("Guten Tag!")));
            assertTrue(awaitQueuedFrames(rtpSession, 40, 3000), "Large >64KB TTS audio frame was not decoded into RTP queue");

            // 2. Simulate barge-in followed by 15 frames (300ms) of caller speech
            pipeline.onBargeIn();
            final byte[] dummyG711 = new byte[160];
            final short[] voiceFrame = new short[160];
            for (int i = 0; i < voiceFrame.length; i++) {
                voiceFrame[i] = 2000;
            }

            pipeline.onCallerAudio(dummyG711, voiceFrame, VadState.SPEECH_STARTED);
            for (int i = 0; i < 13; i++) {
                pipeline.onCallerAudio(dummyG711, voiceFrame, VadState.SPEECH_ACTIVE);
            }
            pipeline.onCallerAudio(dummyG711, voiceFrame, VadState.SPEECH_ENDED);

            // 3. Verify STT -> Streaming Chat -> TTS turn completed
            assertTrue(replySynthesizedLatch.await(5, TimeUnit.SECONDS), "LLM reply was not streamed to TTS");
            assertEquals("de", capturedSttLanguage.get());
            assertTrue(sttAudioChunksReceived.get() >= 1, "Expected VAD-gated audio chunks sent to STT");
            assertTrue(capturedSystemPrompt.get().contains(STATIC_CONTEXT), "Static prompt text missing in system prompt");
            assertTrue(synthesizedTexts.stream().anyMatch(t -> t.contains("Gerne helfe ich Ihnen weiter.")));
        } finally {
            callSession.close();
        }
    }

    private void handleWebSocket(final ServerWebSocket ws) {
        if (ws.path().startsWith("/v1/audio/transcriptions/realtime")) {
            handleMockSttSocket(ws);
        } else if (ws.path().startsWith("/v1/audio/speech/realtime")) {
            handleMockTtsSocket(ws);
        } else {
            ws.close();
        }
    }

    private void handleMockSttSocket(final ServerWebSocket ws) {
        ws.writeTextMessage("""
                {"type":"session.created","session":{}}""");

        ws.textMessageHandler(msg -> {
            try {
                final JsonNode json = MAPPER.readTree(msg);
                final String type = json.path("type").asText("");
                switch (type) {
                    case "session.update" -> {
                        capturedSttLanguage.set(json.path("session").path("language").asText(""));
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                    }
                    case "input_audio.append" -> sttAudioChunksReceived.incrementAndGet();
                    case "input_audio.end" -> {
                        ws.writeTextMessage("""
                                {"type":"transcription.text.delta","text":"Wo befinden "}""");
                        ws.writeTextMessage("""
                                {"type":"transcription.done","text":"Wo befinden Sie sich?"}""");
                    }
                    default -> {}
                }
            } catch (final Exception ignored) {
                // Ignore malformed test frame
            }
        });
    }

    private void handleMockTtsSocket(final ServerWebSocket ws) {
        final StringBuilder currentTurnText = new StringBuilder();
        ws.writeTextMessage("""
                {"type":"session.created","session":{}}""");

        ws.textMessageHandler(msg -> {
            try {
                final JsonNode json = MAPPER.readTree(msg);
                final String type = json.path("type").asText("");
                switch (type) {
                    case "session.update" -> {
                        final JsonNode sessionNode = json.path("session");
                        if (sessionNode.has("model") || sessionNode.has("audio_format")) {
                            ttsUpdateHadForbiddenFields.set(true);
                        }
                        capturedTtsVoiceId.set(sessionNode.path("voice_id").asText(""));
                        capturedTtsResponseFormat.set(sessionNode.path("response_format").asText(""));
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                    }
                    case "input_text.append" -> currentTurnText.append(json.path("text").asText(""));
                    case "input_text.flush" -> {
                        final String spoken = currentTurnText.toString();
                        currentTurnText.setLength(0);
                        synthesizedTexts.add(spoken);
                        emitMockPcmAudio(ws);
                        if (spoken.contains("Guten Tag!")) {
                            greetingSynthesizedLatch.countDown();
                        } else if (spoken.contains("Gerne helfe ich Ihnen weiter.")) {
                            replySynthesizedLatch.countDown();
                        }
                    }
                    default -> {}
                }
            } catch (final Exception ignored) {
                // Ignore malformed test frame
            }
        });
    }

    private void emitMockPcmAudio(final ServerWebSocket ws) {
        // 24,000 float32 samples = 96,000 raw bytes (~128 KB base64), exceeding Vert.x's default 64 KB frame limit
        final float[] pcm24k = new float[24000];
        for (int i = 0; i < pcm24k.length; i++) {
            pcm24k[i] = 0.25f;
        }
        final String base64Pcm = Base64.getEncoder().encodeToString(PcmCodec.floatsToLittleEndianBytes(pcm24k));
        ws.writeTextMessage("{\"type\":\"speech.audio.delta\",\"audio_data\":\"" + base64Pcm + "\"}");
        ws.writeTextMessage("{\"type\":\"speech.audio.done\"}");
    }

    private void handleChatRequest(final io.vertx.core.http.HttpServerRequest req) {
        req.bodyHandler(body -> {
            try {
                final JsonNode json = MAPPER.readTree(body.toString());
                final JsonNode messages = json.path("messages");
                if (messages.isArray() && !messages.isEmpty()) {
                    capturedSystemPrompt.set(messages.get(0).path("content").asText(""));
                }
            } catch (final Exception ignored) {
                // Ignore parse issue
            }

            final String sse = """
                    data: {"choices":[{"delta":{"content":"Gerne helfe "}}]}

                    data: {"choices":[{"delta":{"content":"ich Ihnen weiter."}}]}

                    data: [DONE]

                    """;
            req.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "text/event-stream")
                    .end(sse);
        });
    }

    private static boolean awaitQueuedFrames(
            final RtpEndpointSession rtpSession,
            final int minFrames,
            final long timeoutMs) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (rtpSession.getQueuedFrameCount() >= minFrames) {
                return true;
            }
            Thread.sleep(20);
        }
        return rtpSession.getQueuedFrameCount() >= minFrames;
    }

    private static VoiceGatewayConfig createTestConfig(final int port) {
        final String httpUrl = "http://127.0.0.1:" + port;
        final String wsUrl = "ws://127.0.0.1:" + port;

        final VoiceGatewayConfig.MistralConfig mistral = new VoiceGatewayConfig.MistralConfig() {
            @Override public String apiBaseUrl() { return httpUrl; }
            @Override public String wsBaseUrl() { return wsUrl; }
            @Override public Optional<String> apiKey() { return Optional.of("test-mistral-key"); }
            @Override public String sttModel() { return "voxtral-mini-transcribe-realtime-3"; }
            @Override public String llmModel() { return "mistral-small-latest"; }
            @Override public String ttsModel() { return "voxtral-mini-tts-3-0"; }
            @Override public String voiceId() { return "voice_481"; }
            @Override public int ttsSampleRate() { return 24000; }
            @Override public String greetingMessage() { return "Guten Tag! Wie kann ich Ihnen helfen?"; }
            @Override public String language() { return "de"; }
            @Override public Optional<String> additionalPrompt() { return Optional.of(STATIC_CONTEXT); }
            @Override public int maxHistoryTurns() { return 10; }
            @Override public int minSpeechMs() { return 240; }
        };

        final VoiceGatewayConfig.AiConfig ai = new VoiceGatewayConfig.AiConfig() {
            @Override public String provider() { return "mistral"; }
            @Override public Optional<String> wsUrl() { return Optional.empty(); }
            @Override public Optional<String> apiKey() { return Optional.empty(); }
            @Override public String model() { return "mistral-small-latest"; }
            @Override public Optional<String> systemPrompt() { return Optional.empty(); }
            @Override public VoiceGatewayConfig.MistralConfig mistral() { return mistral; }
        };

        final VoiceGatewayConfig.RtpConfig rtp = new VoiceGatewayConfig.RtpConfig() {
            @Override public int portMin() { return 10000; }
            @Override public int portMax() { return 10200; }
            @Override public int ptimeMs() { return 20; }
        };

        return new VoiceGatewayConfig() {
            @Override public SipConfig sip() { return null; }
            @Override public RtpConfig rtp() { return rtp; }
            @Override public AudioConfig audio() { return null; }
            @Override public AiConfig ai() { return ai; }
        };
    }
}
