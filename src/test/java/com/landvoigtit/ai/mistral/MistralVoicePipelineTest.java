package com.landvoigtit.ai.mistral;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.landvoigtit.ai.knowledge.FileSystemMarkdownRetriever;
import com.landvoigtit.audio.PcmCodec;
import com.landvoigtit.audio.VoiceActivityDetector;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.rtp.RtpEndpointSession;
import com.landvoigtit.rtp.RtpPortPool;
import com.landvoigtit.session.CallSession;
import com.landvoigtit.session.ConversationSessionLogger;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MistralVoicePipelineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String STATIC_CONTEXT = "Unsere Firma heisst Landvoigt IT in Wien.";
    private static final String BARGE_IN_PROMPT = "Entschuldigung, wollten Sie etwas sagen?";
    private static final String TTS_ERROR_PROMPT =
            "Entschuldigung, die Sprachausgabe wurde unterbrochen. Bitte wiederholen Sie Ihre Frage.";

    private Vertx vertx;
    private HttpServer mockServer;
    private int serverPort;

    private final AtomicReference<String> capturedSttLanguage = new AtomicReference<>();
    private final AtomicReference<String> capturedTtsVoiceId = new AtomicReference<>();
    private final AtomicReference<String> capturedTtsResponseFormat = new AtomicReference<>();
    private final AtomicReference<Boolean> ttsUpdateHadForbiddenFields = new AtomicReference<>(false);
    private final AtomicReference<String> capturedSystemPrompt = new AtomicReference<>();
    private final AtomicReference<String> mockSttTranscript = new AtomicReference<>("Wo befinden Sie sich?");
    private final AtomicReference<Consumer<io.vertx.core.http.HttpServerRequest>> customChatHandler = new AtomicReference<>();
    private final AtomicReference<Consumer<ServerWebSocket>> customTtsFlushHandler = new AtomicReference<>();
    private final List<String> synthesizedTexts = new CopyOnWriteArrayList<>();
    private final AtomicInteger sttAudioChunksReceived = new AtomicInteger();

    private CountDownLatch greetingSynthesizedLatch;
    private CountDownLatch replySynthesizedLatch;
    private CountDownLatch bargeInPromptSynthesizedLatch;
    private CountDownLatch ttsErrorPromptSynthesizedLatch;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        greetingSynthesizedLatch = new CountDownLatch(1);
        replySynthesizedLatch = new CountDownLatch(1);
        bargeInPromptSynthesizedLatch = new CountDownLatch(1);
        ttsErrorPromptSynthesizedLatch = new CountDownLatch(1);
        mockSttTranscript.set("Wo befinden Sie sich?");
        customChatHandler.set(null);
        customTtsFlushHandler.set(null);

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
            assertFalse(synthesizedTexts.stream().anyMatch(t -> t.contains(BARGE_IN_PROMPT)),
                    "Ask-back prompt must not play when caller spoke valid speech");
        } finally {
            callSession.close();
        }
    }

    @Test
    void testBargeInNoiseWithEmptyTranscriptAsksCallerBack(@TempDir final Path sessionLogDir) throws Exception {
        mockSttTranscript.set("...");
        final VoiceGatewayConfig config = createTestConfig(serverPort, false, null, sessionLogDir.toString());
        final ConversationSessionLogger sessionLogger = new ConversationSessionLogger(config);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-bargein-noise-call", vertx, 18020, "127.0.0.1", 18022, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-bargein-noise-call",
                "sip:caller@test",
                "sip:agent@test",
                "local-tag",
                8,
                rtpSession,
                portPool,
                new VoiceActivityDetector(350.0, 600, 20)
        );

        final MistralVoicePipeline pipeline = new MistralVoicePipeline(
                vertx,
                config,
                null,
                sessionLogger.openSession(callSession.getCallId())
        );
        callSession.setAiSession(pipeline);

        try {
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));

            // Simulate barge-in caused by noise where STT returns punctuation only
            pipeline.onBargeIn();
            final byte[] dummyG711 = new byte[160];
            final short[] noiseFrame = new short[160];
            java.util.Arrays.fill(noiseFrame, (short) 2000);

            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_STARTED);
            for (int i = 0; i < 13; i++) {
                pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_ACTIVE);
            }
            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_ENDED);

            assertTrue(bargeInPromptSynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Expected barge-in ask-back prompt to be synthesized on empty/punctuation transcript");
            assertEquals(1L, synthesizedTexts.stream().filter(t -> t.contains(BARGE_IN_PROMPT)).count());

            // A second consecutive noise barge-in must not loop the ask-back prompt endlessly
            pipeline.onBargeIn();
            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_STARTED);
            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_ENDED);
            Thread.sleep(150);
            assertEquals(1L, synthesizedTexts.stream().filter(t -> t.contains(BARGE_IN_PROMPT)).count());
        } finally {
            callSession.close();
            sessionLogger.shutdown();
        }

        final List<Path> logFiles;
        try (var stream = Files.list(sessionLogDir)) {
            logFiles = stream.toList();
        }
        assertEquals(1, logFiles.size());
        final String logContent = Files.readString(logFiles.get(0), StandardCharsets.UTF_8);
        assertTrue(logContent.contains("\"event\":\"barge_in\""));
        assertTrue(logContent.contains("\"event\":\"barge_in_prompt\""));
    }

    @Test
    void testBargeInShortNoiseBelowMinSpeechAsksCallerBack() throws Exception {
        final VoiceGatewayConfig config = createTestConfig(serverPort);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-bargein-short-call", vertx, 18030, "127.0.0.1", 18032, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-bargein-short-call",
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
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));

            // Simulate barge-in followed by only 4 frames (80ms < 240ms minSpeechMs)
            pipeline.onBargeIn();
            final byte[] dummyG711 = new byte[160];
            final short[] noiseFrame = new short[160];
            java.util.Arrays.fill(noiseFrame, (short) 2000);

            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_STARTED);
            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_ACTIVE);
            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_ACTIVE);
            pipeline.onCallerAudio(dummyG711, noiseFrame, VadState.SPEECH_ENDED);

            assertTrue(bargeInPromptSynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Expected immediate barge-in ask-back prompt when speech is below minSpeechMs");
            assertTrue(synthesizedTexts.stream().anyMatch(t -> t.contains(BARGE_IN_PROMPT)));
        } finally {
            callSession.close();
        }
    }

    @Test
    void testPerTurnMarkdownSectionRetrievalInjectsOnlyMatchingSection(
            @TempDir final Path knowledgeDir,
            @TempDir final Path sessionLogDir) throws Exception {
        Files.writeString(knowledgeDir.resolve("standort.md"), """
                # Standort und Anfahrt
                ## Adresse
                Wir befinden uns in der Mariahilfer Strasse 100 in 1060 Wien.

                ## Kantine
                Das Mittagsmenue wechselt jeden Dienstag.
                """, StandardCharsets.UTF_8);

        final VoiceGatewayConfig config = createTestConfig(serverPort, true, knowledgeDir.toString(), sessionLogDir.toString());
        final FileSystemMarkdownRetriever retriever = new FileSystemMarkdownRetriever(config);
        final ConversationSessionLogger sessionLogger = new ConversationSessionLogger(config);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-rag-call", vertx, 18010, "127.0.0.1", 18012, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-rag-call",
                "sip:caller@test",
                "sip:agent@test",
                "local-tag",
                8,
                rtpSession,
                portPool,
                new VoiceActivityDetector(350.0, 600, 20)
        );

        final MistralVoicePipeline pipeline = new MistralVoicePipeline(
                vertx,
                config,
                retriever,
                sessionLogger.openSession(callSession.getCallId())
        );
        callSession.setAiSession(pipeline);

        try {
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));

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

            assertTrue(replySynthesizedLatch.await(5, TimeUnit.SECONDS), "LLM reply was not streamed to TTS");
            final String sentSystemPrompt = capturedSystemPrompt.get();
            assertTrue(sentSystemPrompt.contains("Mariahilfer Strasse 100"),
                    "Expected matching Markdown section in system prompt, got: " + sentSystemPrompt);
            assertFalse(sentSystemPrompt.contains("Mittagsmenue"),
                    "Unrelated Markdown section should not be injected into system prompt");
        } finally {
            callSession.close();
            sessionLogger.shutdown();
        }

        final List<Path> logFiles;
        try (var stream = Files.list(sessionLogDir)) {
            logFiles = stream.toList();
        }
        assertEquals(1, logFiles.size(), "Expected one per-call JSONL session log file");
        final String logContent = Files.readString(logFiles.get(0), StandardCharsets.UTF_8);
        assertTrue(logContent.contains("\"event\":\"call_started\""));
        assertTrue(logContent.contains("\"event\":\"caller_transcript\""));
        assertTrue(logContent.contains("\"event\":\"rag_retrieval\""));
        assertTrue(logContent.contains("standort.md"));
        assertTrue(logContent.contains("\"event\":\"assistant_reply\""));
        assertTrue(logContent.contains("\"event\":\"call_ended\""));
    }

    @Test
    void testSupersedingSpeechMidLlmStreamDoesNotDeadlockAiSpeaking() throws Exception {
        final CountDownLatch firstTokenSentLatch = new CountDownLatch(1);
        final AtomicReference<io.vertx.core.http.HttpServerResponse> stalledResponse = new AtomicReference<>();

        customChatHandler.set(req -> req.bodyHandler(body -> {
            final io.vertx.core.http.HttpServerResponse resp = req.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "text/event-stream")
                    .setChunked(true);
            stalledResponse.set(resp);
            resp.write("data: {\"choices\":[{\"delta\":{\"content\":\"Rehwild ist ein \"}}]}\n\n");
            firstTokenSentLatch.countDown();
            // Intentionally keep SSE stream open without [DONE] to simulate mid-stream superseding noise
        }));

        final VoiceGatewayConfig config = createTestConfig(serverPort);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-supersede-race-call", vertx, 18040, "127.0.0.1", 18042, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-supersede-race-call",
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
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));

            // Turn 1: caller asks a question, LLM starts streaming partial token (without completing yet)
            final byte[] dummyG711 = new byte[160];
            final short[] voiceFrame = new short[160];
            java.util.Arrays.fill(voiceFrame, (short) 2000);
            sendUtterance(pipeline, dummyG711, voiceFrame, 15);

            assertTrue(firstTokenSentLatch.await(5, TimeUnit.SECONDS), "Expected initial LLM token to be sent");
            assertTrue(awaitCondition(callSession::isAiSpeaking, 2000),
                    "CallSession must be marked as AI-speaking as soon as LLM response starts");

            // Simulate a superseding utterance whose STT returns empty noise (reproducing Call #26)
            mockSttTranscript.set("");
            sendUtterance(pipeline, dummyG711, voiceFrame, 15);

            // Pipeline must abort the partial TTS turn, ask caller back, and return isAiSpeaking to false
            assertTrue(bargeInPromptSynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Expected ask-back prompt after superseding an active response with empty STT");
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 2000),
                    "isAiSpeaking must not remain stuck true after superseding an active LLM/TTS turn");

            // Complete stalled mock response quietly if still open
            final io.vertx.core.http.HttpServerResponse resp = stalledResponse.get();
            if (resp != null && !resp.ended()) {
                try {
                    resp.end();
                } catch (final Exception ignored) {
                    // Already reset by client cancellation
                }
            }
        } finally {
            callSession.close();
        }
    }

    @Test
    void testLlmStreamFailureClearsAiSpeakingAndLogsPipelineError(@TempDir final Path sessionLogDir) throws Exception {
        final AtomicInteger chatAttempts = new AtomicInteger();
        customChatHandler.set(req -> req.bodyHandler(body -> {
            if (chatAttempts.incrementAndGet() == 1) {
                req.response().setStatusCode(503).end("upstream unavailable");
                return;
            }
            final String sse = """
                    data: {"choices":[{"delta":{"content":"Gerne helfe ich Ihnen weiter."}}]}

                    data: [DONE]

                    """;
            req.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "text/event-stream")
                    .end(sse);
        }));

        final VoiceGatewayConfig config = createTestConfig(serverPort, false, null, sessionLogDir.toString());
        final ConversationSessionLogger sessionLogger = new ConversationSessionLogger(config);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-llm-error-call", vertx, 18050, "127.0.0.1", 18052, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-llm-error-call",
                "sip:caller@test",
                "sip:agent@test",
                "local-tag",
                8,
                rtpSession,
                portPool,
                new VoiceActivityDetector(350.0, 600, 20)
        );

        final MistralVoicePipeline pipeline = new MistralVoicePipeline(
                vertx,
                config,
                null,
                sessionLogger.openSession(callSession.getCallId())
        );
        callSession.setAiSession(pipeline);

        try {
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 2000));

            final byte[] dummyG711 = new byte[160];
            final short[] voiceFrame = new short[160];
            java.util.Arrays.fill(voiceFrame, (short) 2000);

            // Turn 1 fails with HTTP 503 — must reset isAiSpeaking to false
            sendUtterance(pipeline, dummyG711, voiceFrame, 15);
            assertTrue(awaitCondition(() -> chatAttempts.get() >= 1, 3000));
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 3000),
                    "isAiSpeaking must be cleared when LLM chat stream fails");

            // Turn 2 must work cleanly right after the failure
            sendUtterance(pipeline, dummyG711, voiceFrame, 15);
            assertTrue(replySynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Follow-up turn should succeed after previous LLM failure");
        } finally {
            callSession.close();
            sessionLogger.shutdown();
        }

        final List<Path> logFiles;
        try (var stream = Files.list(sessionLogDir)) {
            logFiles = stream.toList();
        }
        assertEquals(1, logFiles.size());
        final String logContent = Files.readString(logFiles.get(0), StandardCharsets.UTF_8);
        assertTrue(logContent.contains("\"event\":\"pipeline_error\""), "Expected pipeline_error event in session log");
        assertTrue(logContent.contains("\"stage\":\"llm_stream_error\""));
    }

    @Test
    void testMidTurnTtsGuardrail4403SpeaksFallbackPromptOnceAndKeepsCallHealthy(@TempDir final Path sessionLogDir)
            throws Exception {
        final AtomicInteger nonGreetingFlushes = new AtomicInteger();
        customTtsFlushHandler.set(ws -> {
            final int count = nonGreetingFlushes.incrementAndGet();
            if (count == 1) {
                emitPartialAudioDelta(ws);
                ws.close((short) 4403, "Request blocked by guardrail policy");
            } else {
                emitMockPcmAudio(ws);
            }
        });

        final VoiceGatewayConfig config = createTestConfig(serverPort, false, null, sessionLogDir.toString());
        final ConversationSessionLogger sessionLogger = new ConversationSessionLogger(config);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-tts-4403-call", vertx, 18060, "127.0.0.1", 18062, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-tts-4403-call",
                "sip:caller@test",
                "sip:agent@test",
                "local-tag",
                8,
                rtpSession,
                portPool,
                new VoiceActivityDetector(350.0, 600, 20)
        );

        final MistralVoicePipeline pipeline = new MistralVoicePipeline(
                vertx,
                config,
                null,
                sessionLogger.openSession(callSession.getCallId())
        );
        callSession.setAiSession(pipeline);

        try {
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 2000));

            final byte[] dummyG711 = new byte[160];
            final short[] voiceFrame = new short[160];
            java.util.Arrays.fill(voiceFrame, (short) 2000);

            // Turn 1 hits 4403 mid-sentence -> fallback prompt is spoken on reconnected TTS socket
            sendUtterance(pipeline, dummyG711, voiceFrame, 15);
            assertTrue(ttsErrorPromptSynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Expected TTS error fallback prompt to be synthesized after 4403 disconnect");
            assertEquals(1L, synthesizedTexts.stream().filter(t -> t.contains(TTS_ERROR_PROMPT)).count());
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 3000),
                    "isAiSpeaking must return to false after fallback prompt finishes");

            // Turn 2 succeeds cleanly after recovery
            replySynthesizedLatch = new CountDownLatch(1);
            sendUtterance(pipeline, dummyG711, voiceFrame, 15);
            assertTrue(replySynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Follow-up turn should succeed after TTS 4403 recovery");
        } finally {
            callSession.close();
            sessionLogger.shutdown();
        }

        final List<Path> logFiles;
        try (var stream = Files.list(sessionLogDir)) {
            logFiles = stream.toList();
        }
        assertEquals(1, logFiles.size());
        final String logContent = Files.readString(logFiles.get(0), StandardCharsets.UTF_8);
        assertTrue(logContent.contains("\"event\":\"pipeline_error\""), "Expected pipeline_error event in session log");
        assertTrue(logContent.contains("\"stage\":\"tts_socket_closed\""));
        assertTrue(logContent.contains("\"event\":\"tts_error_prompt\""), "Expected tts_error_prompt event in session log");
    }

    @Test
    void testRepeatedTtsGuardrail4403CapsFallbackPromptToOne() throws Exception {
        customTtsFlushHandler.set(ws -> {
            emitPartialAudioDelta(ws);
            ws.close((short) 4403, "Request blocked by guardrail policy");
        });

        final VoiceGatewayConfig config = createTestConfig(serverPort);
        final RtpPortPool portPool = new RtpPortPool();
        final RtpEndpointSession rtpSession = new RtpEndpointSession(
                "mistral-tts-4403-cap-call", vertx, 18070, "127.0.0.1", 18072, 8, payload -> {}
        );
        rtpSession.start().get(5, TimeUnit.SECONDS);

        final CallSession callSession = new CallSession(
                "mistral-tts-4403-cap-call",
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
            pipeline.start(callSession);
            assertTrue(greetingSynthesizedLatch.await(5, TimeUnit.SECONDS));
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 2000));

            final byte[] dummyG711 = new byte[160];
            final short[] voiceFrame = new short[160];
            java.util.Arrays.fill(voiceFrame, (short) 2000);

            sendUtterance(pipeline, dummyG711, voiceFrame, 15);
            assertTrue(ttsErrorPromptSynthesizedLatch.await(5, TimeUnit.SECONDS),
                    "Expected initial TTS error fallback prompt");
            Thread.sleep(200);
            assertEquals(1L, synthesizedTexts.stream().filter(t -> t.contains(TTS_ERROR_PROMPT)).count(),
                    "Repeated 4403 during fallback prompt must not loop indefinitely");
            assertTrue(awaitCondition(() -> !callSession.isAiSpeaking(), 2000),
                    "isAiSpeaking must be cleared when suppressed fallback hits 4403");
        } finally {
            callSession.close();
        }
    }

    private static void sendUtterance(
            final MistralVoicePipeline pipeline,
            final byte[] g711Frame,
            final short[] pcmFrame,
            final int totalFrames) {
        pipeline.onCallerAudio(g711Frame, pcmFrame, VadState.SPEECH_STARTED);
        for (int i = 0; i < totalFrames - 2; i++) {
            pipeline.onCallerAudio(g711Frame, pcmFrame, VadState.SPEECH_ACTIVE);
        }
        pipeline.onCallerAudio(g711Frame, pcmFrame, VadState.SPEECH_ENDED);
    }

    private static boolean awaitCondition(final java.util.function.BooleanSupplier condition, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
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
                final String type = json.path("type").asString("");
                switch (type) {
                    case "session.update" -> {
                        capturedSttLanguage.set(json.path("session").path("language").asString(""));
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                    }
                    case "input_audio.append" -> sttAudioChunksReceived.incrementAndGet();
                    case "input_audio.end" -> {
                        final String transcript = mockSttTranscript.get();
                        if (transcript != null && !transcript.isBlank()) {
                            ws.writeTextMessage("{\"type\":\"transcription.text.delta\",\"text\":\"" + transcript + "\"}");
                        }
                        ws.writeTextMessage("{\"type\":\"transcription.done\",\"text\":\""
                                + (transcript != null ? transcript : "") + "\"}");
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
                final String type = json.path("type").asString("");
                switch (type) {
                    case "session.update" -> {
                        final JsonNode sessionNode = json.path("session");
                        if (sessionNode.has("model") || sessionNode.has("audio_format")) {
                            ttsUpdateHadForbiddenFields.set(true);
                        }
                        capturedTtsVoiceId.set(sessionNode.path("voice_id").asString(""));
                        capturedTtsResponseFormat.set(sessionNode.path("response_format").asString(""));
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                    }
                    case "input_text.append" -> currentTurnText.append(json.path("text").asString(""));
                    case "input_text.flush" -> {
                        final String spoken = currentTurnText.toString();
                        currentTurnText.setLength(0);
                        synthesizedTexts.add(spoken);
                        if (spoken.contains("Guten Tag!")) {
                            emitMockPcmAudio(ws);
                            greetingSynthesizedLatch.countDown();
                        } else {
                            final Consumer<ServerWebSocket> flushOverride = customTtsFlushHandler.get();
                            if (flushOverride != null) {
                                flushOverride.accept(ws);
                            } else {
                                emitMockPcmAudio(ws);
                            }
                            if (spoken.contains("Gerne helfe ich Ihnen weiter.")) {
                                replySynthesizedLatch.countDown();
                            } else if (spoken.contains(BARGE_IN_PROMPT)) {
                                bargeInPromptSynthesizedLatch.countDown();
                            } else if (spoken.contains(TTS_ERROR_PROMPT)) {
                                ttsErrorPromptSynthesizedLatch.countDown();
                            }
                        }
                    }
                    default -> {}
                }
            } catch (final Exception ignored) {
                // Ignore malformed test frame
            }
        });
    }

    private void emitPartialAudioDelta(final ServerWebSocket ws) {
        final float[] pcm24k = new float[960];
        java.util.Arrays.fill(pcm24k, 0.25f);
        final String base64Pcm = Base64.getEncoder().encodeToString(PcmCodec.floatsToLittleEndianBytes(pcm24k));
        ws.writeTextMessage("{\"type\":\"speech.audio.delta\",\"audio_data\":\"" + base64Pcm + "\"}");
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
        final Consumer<io.vertx.core.http.HttpServerRequest> override = customChatHandler.get();
        if (override != null) {
            override.accept(req);
            return;
        }
        req.bodyHandler(body -> {
            try {
                final JsonNode json = MAPPER.readTree(body.toString());
                final JsonNode messages = json.path("messages");
                if (messages.isArray() && !messages.isEmpty()) {
                    capturedSystemPrompt.set(messages.get(0).path("content").asString(""));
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
        return createTestConfig(port, false, null, null);
    }

    private static VoiceGatewayConfig createTestConfig(
            final int port,
            final boolean knowledgeEnabled,
            final String knowledgeDir,
            final String sessionLogDir) {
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
        };

        final VoiceGatewayConfig.KnowledgeConfig knowledge = new VoiceGatewayConfig.KnowledgeConfig() {
            @Override public boolean enabled() { return knowledgeEnabled; }
            @Override public Optional<String> directory() { return Optional.ofNullable(knowledgeDir); }
            @Override public int maxDepth() { return 5; }
            @Override public long maxFileBytes() { return 1_048_576L; }
            @Override public int maxSections() { return 3; }
            @Override public int maxSectionChars() { return 1500; }
            @Override public int maxContextChars() { return 4000; }
            @Override public double minScore() { return 1.0; }
        };

        final VoiceGatewayConfig.AiConfig ai = new VoiceGatewayConfig.AiConfig() {
            @Override public String provider() { return "mistral"; }
            @Override public Optional<String> apiKey() { return Optional.empty(); }
            @Override public Optional<String> systemPrompt() { return Optional.empty(); }
            @Override public Optional<String> additionalPrompt() { return Optional.of(STATIC_CONTEXT); }
            @Override public String greetingMessage() { return "Guten Tag! Wie kann ich Ihnen helfen?"; }
            @Override public String bargeInPromptMessage() { return BARGE_IN_PROMPT; }
            @Override public String ttsErrorPromptMessage() { return TTS_ERROR_PROMPT; }
            @Override public String language() { return "de"; }
            @Override public int maxHistoryTurns() { return 10; }
            @Override public int minSpeechMs() { return 240; }
            @Override public VoiceGatewayConfig.MistralConfig mistral() { return mistral; }
            @Override public VoiceGatewayConfig.KnowledgeConfig knowledge() { return knowledge; }
        };

        final VoiceGatewayConfig.RtpConfig rtp = new VoiceGatewayConfig.RtpConfig() {
            @Override public int portMin() { return 10000; }
            @Override public int portMax() { return 10200; }
            @Override public int ptimeMs() { return 20; }
        };

        final VoiceGatewayConfig.SessionLogConfig sessionLog = new VoiceGatewayConfig.SessionLogConfig() {
            @Override public boolean enabled() { return sessionLogDir != null; }
            @Override public Optional<String> directory() { return Optional.ofNullable(sessionLogDir); }
            @Override public boolean includeRagContent() { return false; }
        };

        return new VoiceGatewayConfig() {
            @Override public SipConfig sip() { return null; }
            @Override public RtpConfig rtp() { return rtp; }
            @Override public AudioConfig audio() { return null; }
            @Override public AiConfig ai() { return ai; }
            @Override public SessionLogConfig sessionLog() { return sessionLog; }
        };
    }
}
