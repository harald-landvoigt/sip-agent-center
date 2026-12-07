package com.landvoigtit.ai.mistral;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
            return node.path(field).asText("");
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
            @Override public String greetingMessage() { return "Guten Tag!"; }
            @Override public String language() { return "de"; }
            @Override public Optional<String> additionalPrompt() { return Optional.empty(); }
            @Override public int maxHistoryTurns() { return 10; }
            @Override public int minSpeechMs() { return 240; }
        };
    }
}
