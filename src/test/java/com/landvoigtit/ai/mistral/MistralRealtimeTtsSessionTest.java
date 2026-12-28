package com.landvoigtit.ai.mistral;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.landvoigtit.audio.PcmCodec;
import com.landvoigtit.config.VoiceGatewayConfig;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.http.WebSocketClient;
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
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MistralRealtimeTtsSessionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Vertx vertx;
    private HttpServer mockServer;
    private WebSocketClient wsClient;
    private int serverPort;
    private volatile BiConsumer<ServerWebSocket, Integer> socketBehavior;
    private final AtomicInteger connectionCount = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        wsClient = vertx.createWebSocketClient();
        connectionCount.set(0);

        mockServer = vertx.createHttpServer()
                .webSocketHandler(ws -> {
                    final int connNum = connectionCount.incrementAndGet();
                    final BiConsumer<ServerWebSocket, Integer> behavior = socketBehavior;
                    if (behavior != null) {
                        behavior.accept(ws, connNum);
                    } else {
                        ws.close();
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
        if (wsClient != null) {
            wsClient.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        if (mockServer != null) {
            mockServer.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        if (vertx != null) {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void testUnexpectedCloseBeforeAudioReplaysTurnOnReconnectedSocket() throws Exception {
        final List<String> replayedTexts = new CopyOnWriteArrayList<>();
        final AtomicInteger audioCallbacks = new AtomicInteger();
        final AtomicInteger speechDoneCount = new AtomicInteger();
        final CountDownLatch speechDoneLatch = new CountDownLatch(1);

        socketBehavior = (ws, connNum) -> {
            final StringBuilder buffer = new StringBuilder();
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> ws.writeTextMessage("""
                            {"type":"session.updated","session":{}}""");
                    case "input_text.append" -> buffer.append(extractField(msg, "text"));
                    case "input_text.flush" -> {
                        final String turnText = buffer.toString();
                        buffer.setLength(0);
                        if (connNum == 1) {
                            ws.close((short) 1011, "server reset");
                        } else {
                            replayedTexts.add(turnText);
                            emitAudioAndDone(ws);
                        }
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-replay-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> audioCallbacks.incrementAndGet(),
                () -> {
                    speechDoneCount.incrementAndGet();
                    speechDoneLatch.countDown();
                }
        )) {
            session.connect();
            session.appendText("Für den Kundenservice ");
            session.appendText("gelten folgende Öffnungszeiten.");
            session.flushTurn();

            assertTrue(speechDoneLatch.await(5, TimeUnit.SECONDS), "Replayed turn did not complete");
            assertEquals(2, connectionCount.get(), "Expected automatic reconnect on gen=2");
            assertEquals(List.of("Für den Kundenservice gelten folgende Öffnungszeiten."), replayedTexts);
            assertTrue(audioCallbacks.get() >= 1, "Expected synthesized audio callback after replay");
            assertEquals(1, speechDoneCount.get(), "Expected exactly one speechDone notification");
        }
    }

    @Test
    void testUnexpectedCloseAfterPartialAudioNotifiesDoneAndReconnectsWithoutReplay() throws Exception {
        final List<String> conn2Texts = new CopyOnWriteArrayList<>();
        final AtomicInteger audioCallbacks = new AtomicInteger();
        final CountDownLatch firstTurnDone = new CountDownLatch(1);
        final CountDownLatch secondConnReady = new CountDownLatch(1);
        final CountDownLatch secondTurnDone = new CountDownLatch(1);
        final AtomicInteger doneCounter = new AtomicInteger();

        socketBehavior = (ws, connNum) -> {
            final StringBuilder buffer = new StringBuilder();
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> {
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                        if (connNum == 2) {
                            secondConnReady.countDown();
                        }
                    }
                    case "input_text.append" -> buffer.append(extractField(msg, "text"));
                    case "input_text.flush" -> {
                        final String turnText = buffer.toString();
                        buffer.setLength(0);
                        if (connNum == 1) {
                            emitAudioDeltaOnly(ws);
                            ws.close((short) 1006, "dropped mid-stream");
                        } else {
                            conn2Texts.add(turnText);
                            emitAudioAndDone(ws);
                        }
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-partial-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> audioCallbacks.incrementAndGet(),
                () -> {
                    final int count = doneCounter.incrementAndGet();
                    if (count == 1) {
                        firstTurnDone.countDown();
                    } else if (count == 2) {
                        secondTurnDone.countDown();
                    }
                }
        )) {
            session.connect();
            session.appendText("Erste Antwort.");
            session.flushTurn();

            assertTrue(firstTurnDone.await(5, TimeUnit.SECONDS), "onSpeechDone not called after partial-audio drop");
            assertTrue(secondConnReady.await(5, TimeUnit.SECONDS), "Expected proactive reconnect after drop");
            assertTrue(conn2Texts.isEmpty(), "Should not replay turn after partial audio was already played");
            assertTrue(audioCallbacks.get() >= 1);

            session.appendText("Zweite Antwort.");
            session.flushTurn();

            assertTrue(secondTurnDone.await(5, TimeUnit.SECONDS), "Follow-up turn did not complete on reconnected socket");
            assertEquals(List.of("Zweite Antwort."), conn2Texts);
        }
    }

    @Test
    void testUnexpectedCloseWhileIdleReconnectsProactivelyWithoutSpuriousDone() throws Exception {
        final CountDownLatch greetingDone = new CountDownLatch(1);
        final CountDownLatch secondConnReady = new CountDownLatch(1);
        final CountDownLatch turn2Done = new CountDownLatch(1);
        final AtomicInteger doneCounter = new AtomicInteger();

        socketBehavior = (ws, connNum) -> {
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> {
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                        if (connNum == 2) {
                            secondConnReady.countDown();
                        }
                    }
                    case "input_text.flush" -> {
                        emitAudioAndDone(ws);
                        if (connNum == 1) {
                            vertx.setTimer(50, id -> ws.close((short) 1000, "idle timeout"));
                        }
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-idle-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                () -> {
                    final int count = doneCounter.incrementAndGet();
                    if (count == 1) {
                        greetingDone.countDown();
                    } else if (count == 2) {
                        turn2Done.countDown();
                    }
                }
        )) {
            session.connect();
            session.appendText("Guten Tag!");
            session.flushTurn();

            assertTrue(greetingDone.await(5, TimeUnit.SECONDS), "Greeting did not complete");
            assertTrue(secondConnReady.await(5, TimeUnit.SECONDS), "Expected proactive reconnect after idle drop");
            assertEquals(1, doneCounter.get(), "Idle socket close should not trigger extra onSpeechDone");

            session.appendText("Nächste Antwort.");
            session.flushTurn();
            assertTrue(turn2Done.await(5, TimeUnit.SECONDS), "Turn 2 did not complete after idle reconnect");
        }
    }

    @Test
    void testReplayAttemptedAtMostOncePerTurn() throws Exception {
        final CountDownLatch speechDoneLatch = new CountDownLatch(1);
        final AtomicInteger flushesReceived = new AtomicInteger();

        socketBehavior = (ws, connNum) -> {
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> ws.writeTextMessage("""
                            {"type":"session.updated","session":{}}""");
                    case "input_text.flush" -> {
                        flushesReceived.incrementAndGet();
                        ws.close((short) 1011, "persistent error");
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-replay-cap-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                speechDoneLatch::countDown
        )) {
            session.connect();
            session.appendText("Testtext.");
            session.flushTurn();

            assertTrue(speechDoneLatch.await(5, TimeUnit.SECONDS), "Expected onSpeechDone after replay failure");
            assertEquals(2, flushesReceived.get(), "Expected original attempt plus at most one replay");
        }
    }

    @Test
    void testServerErrorEventClearsInflightTurnReportsErrorAndNotifiesSpeechDone() throws Exception {
        final CountDownLatch speechDoneLatch = new CountDownLatch(1);
        final List<String> reportedStages = new CopyOnWriteArrayList<>();

        socketBehavior = (ws, connNum) -> {
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> ws.writeTextMessage("""
                            {"type":"session.updated","session":{}}""");
                    case "input_text.flush" -> {
                        emitAudioDeltaOnly(ws);
                        ws.writeTextMessage("""
                                {"type":"error","error":{"message":"synthesis interrupted"}}""");
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-server-error-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                speechDoneLatch::countDown,
                (stage, detail) -> reportedStages.add(stage)
        )) {
            session.connect();
            session.appendText("Halber Satz");
            session.flushTurn();

            assertTrue(speechDoneLatch.await(5, TimeUnit.SECONDS),
                    "Expected onSpeechDone after TTS server error so isAiSpeaking never gets stuck");
            assertFalse(session.hasActiveTurn(), "In-flight turn should be cleared after TTS server error");
            assertEquals(List.of("tts_server_error"), reportedStages);
        }
    }

    @Test
    void testFlushTurnWithoutActiveTextNotifiesSpeechDoneImmediately() throws Exception {
        final CountDownLatch readyLatch = new CountDownLatch(1);
        final CountDownLatch speechDoneLatch = new CountDownLatch(1);
        final AtomicInteger flushesSent = new AtomicInteger();

        socketBehavior = (ws, connNum) -> {
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> {
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                        readyLatch.countDown();
                    }
                    case "input_text.flush" -> flushesSent.incrementAndGet();
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-empty-flush-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                speechDoneLatch::countDown
        )) {
            session.connect();
            assertTrue(readyLatch.await(5, TimeUnit.SECONDS));

            session.flushTurn();

            assertTrue(speechDoneLatch.await(2, TimeUnit.SECONDS),
                    "Empty flushTurn must notify onSpeechDone immediately instead of hanging");
            assertEquals(0, flushesSent.get(), "Empty flushTurn must not send input_text.flush to server");
        }
    }

    @Test
    void testAbortInflightTurnRotatesOnlyWhenTurnIsActive() throws Exception {
        final CountDownLatch conn1Ready = new CountDownLatch(1);
        final CountDownLatch conn2Ready = new CountDownLatch(1);

        socketBehavior = (ws, connNum) -> {
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                if ("session.update".equals(extractType(msg))) {
                    ws.writeTextMessage("""
                            {"type":"session.updated","session":{}}""");
                    if (connNum == 1) {
                        conn1Ready.countDown();
                    } else if (connNum == 2) {
                        conn2Ready.countDown();
                    }
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-abort-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                () -> {}
        )) {
            session.connect();
            assertTrue(conn1Ready.await(5, TimeUnit.SECONDS));

            // Idle abort must not tear down a healthy socket
            session.abortInflightTurn();
            assertEquals(1, connectionCount.get(), "Idle abortInflightTurn should not reconnect socket");

            // Active partial turn abort must rotate socket and clear active turn state
            session.appendText("Ungeflushter Anfang ");
            assertTrue(session.hasActiveTurn());
            session.abortInflightTurn();

            assertTrue(conn2Ready.await(5, TimeUnit.SECONDS), "Active abortInflightTurn should rotate TTS socket");
            assertFalse(session.hasActiveTurn(), "Active turn should be cleared after abortInflightTurn");
            assertEquals(2, connectionCount.get());
        }
    }

    @Test
    void testGuardrail4403DoesNotReplayAndInvokesTurnInterruptedAfterSpeechDone() throws Exception {
        final List<String> conn2Texts = new CopyOnWriteArrayList<>();
        final List<String> callbackOrder = new CopyOnWriteArrayList<>();
        final List<String> interruptedStages = new CopyOnWriteArrayList<>();
        final CountDownLatch interruptedLatch = new CountDownLatch(1);
        final CountDownLatch secondConnReady = new CountDownLatch(1);
        final CountDownLatch secondTurnDone = new CountDownLatch(1);
        final AtomicInteger doneCounter = new AtomicInteger();

        socketBehavior = (ws, connNum) -> {
            final StringBuilder buffer = new StringBuilder();
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> {
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                        if (connNum == 2) {
                            secondConnReady.countDown();
                        }
                    }
                    case "input_text.append" -> buffer.append(extractField(msg, "text"));
                    case "input_text.flush" -> {
                        final String turnText = buffer.toString();
                        buffer.setLength(0);
                        if (connNum == 1) {
                            ws.close((short) 4403, "Request blocked by guardrail policy");
                        } else {
                            conn2Texts.add(turnText);
                            emitAudioAndDone(ws);
                        }
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-guardrail-4403-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                () -> {
                    callbackOrder.add("speech_done");
                    if (doneCounter.incrementAndGet() == 2) {
                        secondTurnDone.countDown();
                    }
                },
                (stage, detail) -> {},
                (stage, detail) -> {
                    callbackOrder.add("turn_interrupted");
                    interruptedStages.add(stage);
                    interruptedLatch.countDown();
                }
        )) {
            session.connect();
            session.appendText("Blockierter Text.");
            session.flushTurn();

            assertTrue(interruptedLatch.await(5, TimeUnit.SECONDS), "Expected onTurnInterrupted on 4403 close");
            assertTrue(secondConnReady.await(5, TimeUnit.SECONDS), "Expected reconnect after 4403 close");
            assertEquals(List.of("speech_done", "turn_interrupted"), callbackOrder,
                    "onSpeechDone must run before onTurnInterrupted");
            assertEquals(List.of("tts_socket_closed"), interruptedStages);
            assertTrue(conn2Texts.isEmpty(), "4403 guardrail-blocked turn must not be replayed");

            session.appendText("Nächste Antwort.");
            session.flushTurn();

            assertTrue(secondTurnDone.await(5, TimeUnit.SECONDS), "Follow-up turn should succeed after 4403 reconnect");
            assertEquals(List.of("Nächste Antwort."), conn2Texts);
        }
    }

    @Test
    void testPartialAudioCloseInvokesTurnInterruptedAfterSpeechDone() throws Exception {
        final List<String> callbackOrder = new CopyOnWriteArrayList<>();
        final List<String> interruptedStages = new CopyOnWriteArrayList<>();
        final CountDownLatch interruptedLatch = new CountDownLatch(1);
        final CountDownLatch secondConnReady = new CountDownLatch(1);

        socketBehavior = (ws, connNum) -> {
            ws.writeTextMessage("""
                    {"type":"session.created","session":{}}""");
            ws.textMessageHandler(msg -> {
                final String type = extractType(msg);
                switch (type) {
                    case "session.update" -> {
                        ws.writeTextMessage("""
                                {"type":"session.updated","session":{}}""");
                        if (connNum == 2) {
                            secondConnReady.countDown();
                        }
                    }
                    case "input_text.flush" -> {
                        emitAudioDeltaOnly(ws);
                        ws.close((short) 4403, "Request blocked by guardrail policy");
                    }
                    default -> {}
                }
            });
        };

        try (MistralRealtimeTtsSession session = new MistralRealtimeTtsSession(
                "tts-partial-callback-order-test",
                wsClient,
                createMistralConfig(serverPort),
                "test-key",
                pcm -> {},
                () -> callbackOrder.add("speech_done"),
                (stage, detail) -> {},
                (stage, detail) -> {
                    callbackOrder.add("turn_interrupted");
                    interruptedStages.add(stage);
                    interruptedLatch.countDown();
                }
        )) {
            session.connect();
            session.appendText("Abgeschnittener Satz.");
            session.flushTurn();

            assertTrue(interruptedLatch.await(5, TimeUnit.SECONDS), "Expected onTurnInterrupted on partial-audio close");
            assertTrue(secondConnReady.await(5, TimeUnit.SECONDS), "Expected reconnect after partial-audio close");
            assertEquals(List.of("speech_done", "turn_interrupted"), callbackOrder,
                    "onSpeechDone must run before onTurnInterrupted");
            assertEquals(List.of("tts_socket_closed"), interruptedStages);
        }
    }

    private static void emitAudioDeltaOnly(final ServerWebSocket ws) {
        final float[] pcm24k = new float[960];
        for (int i = 0; i < pcm24k.length; i++) {
            pcm24k[i] = 0.2f;
        }
        final String base64Pcm = Base64.getEncoder().encodeToString(PcmCodec.floatsToLittleEndianBytes(pcm24k));
        ws.writeTextMessage("{\"type\":\"speech.audio.delta\",\"audio_data\":\"" + base64Pcm + "\"}");
    }

    private static void emitAudioAndDone(final ServerWebSocket ws) {
        emitAudioDeltaOnly(ws);
        ws.writeTextMessage("{\"type\":\"speech.audio.done\"}");
    }

    private static String extractType(final String jsonText) {
        return extractField(jsonText, "type");
    }

    private static String extractField(final String jsonText, final String field) {
        try {
            final JsonNode node = MAPPER.readTree(jsonText);
            return node.path(field).asString("");
        } catch (final Exception e) {
            return "";
        }
    }

    private static VoiceGatewayConfig.MistralConfig createMistralConfig(final int port) {
        final String httpUrl = "http://127.0.0.1:" + port;
        final String wsUrl = "ws://127.0.0.1:" + port;
        return new VoiceGatewayConfig.MistralConfig() {
            @Override public String apiBaseUrl() { return httpUrl; }
            @Override public String wsBaseUrl() { return wsUrl; }
            @Override public Optional<String> apiKey() { return Optional.of("test-key"); }
            @Override public String sttModel() { return "voxtral-mini-transcribe-realtime-3"; }
            @Override public String llmModel() { return "mistral-small-latest"; }
            @Override public String ttsModel() { return "voxtral-mini-tts-3-0"; }
            @Override public String voiceId() { return "voice_481"; }
            @Override public int ttsSampleRate() { return 24000; }
        };
    }
}
