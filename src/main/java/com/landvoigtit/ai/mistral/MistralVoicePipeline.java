package com.landvoigtit.ai.mistral;

import com.landvoigtit.ai.AiVoiceSession;
import com.landvoigtit.audio.PcmResampler;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.session.CallSession;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import org.jboss.logging.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cascaded Mistral Realtime Voice Pipeline:
 * VAD-gated Realtime STT WebSocket -> Streaming Mistral Chat SSE -> Realtime TTS WebSocket.
 */
public final class MistralVoicePipeline implements AiVoiceSession {

    private static final Logger LOG = Logger.getLogger(MistralVoicePipeline.class);
    private static final int BATCH_FRAMES_100MS = 5;
    private static final int FRAME_SAMPLES_8K = 160;
    private static final int MAX_WS_FRAME_SIZE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_WS_MESSAGE_SIZE_BYTES = 8 * 1024 * 1024;

    private final Vertx vertx;
    private final VoiceGatewayConfig config;
    private final Deque<ChatMessage> conversationHistory = new ArrayDeque<>();
    private final AtomicLong turnCounter = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final short[] batchBuffer8k = new short[BATCH_FRAMES_100MS * FRAME_SAMPLES_8K];
    private int batchSampleCount;
    private int speechFrameCount;
    private boolean recording;

    private CallSession callSession;
    private String systemPrompt;
    private String apiKey;
    private HttpClient httpClient;
    private WebSocketClient webSocketClient;
    private MistralChatStreamClient chatClient;
    private MistralRealtimeTtsSession ttsSession;
    private volatile MistralRealtimeSttSession activeSttSession;
    private volatile MistralRealtimeSttSession standbySttSession;
    private volatile MistralChatStreamClient.ActiveStream activeLlmStream;

    public MistralVoicePipeline(final Vertx vertx, final VoiceGatewayConfig config) {
        this.vertx = vertx;
        this.config = config;
    }

    @Override
    public void start(final CallSession callSession) {
        this.callSession = callSession;
        this.apiKey = resolveApiKey();
        if (apiKey.isBlank()) {
            LOG.warnf("[%s] No Mistral API key configured (voice.ai.mistral.api-key / voice.ai.api-key).",
                    callSession.getCallId());
            return;
        }

        final VoiceGatewayConfig.MistralConfig mistralCfg = config.ai().mistral();
        this.systemPrompt = MistralPromptComposer.composeSystemPrompt(config.ai());
        this.httpClient = vertx.createHttpClient(new HttpClientOptions());
        final WebSocketClientOptions wsOptions = new WebSocketClientOptions()
                .setMaxFrameSize(MAX_WS_FRAME_SIZE_BYTES)
                .setMaxMessageSize(MAX_WS_MESSAGE_SIZE_BYTES);
        this.webSocketClient = vertx.createWebSocketClient(wsOptions);
        this.chatClient = new MistralChatStreamClient(callSession.getCallId(), httpClient, mistralCfg, apiKey);
        this.ttsSession = new MistralRealtimeTtsSession(
                callSession.getCallId(),
                webSocketClient,
                mistralCfg,
                apiKey,
                this::onSynthesizedAudio,
                this::onTtsTurnDone
        );

        prewarmStandbyStt();
        ttsSession.connect();
        playInitialGreeting(mistralCfg.greetingMessage());
    }

    @Override
    public void onCallerAudio(final byte[] g711Frame, final short[] pcm16Frame, final VadState vadState) {
        if (closed.get() || callSession == null || !callSession.isActive() || httpClient == null) {
            return;
        }
        if (pcm16Frame == null || pcm16Frame.length == 0) {
            return;
        }

        switch (vadState) {
            case SPEECH_STARTED -> onSpeechStarted(pcm16Frame);
            case SPEECH_ACTIVE -> onSpeechActive(pcm16Frame);
            case SPEECH_ENDED -> onSpeechEnded(pcm16Frame);
            case SILENCE -> {
                // Intentionally drop silence frames so STT bills $0 during idle periods.
            }
        }
    }

    @Override
    public void onBargeIn() {
        if (closed.get() || callSession == null) {
            return;
        }
        turnCounter.incrementAndGet();
        cancelActiveLlmStream();
        if (ttsSession != null) {
            ttsSession.resetForBargeIn();
        }
        LOG.infof("[%s] Barge-in processed in Mistral pipeline: cancelled active turn", callSession.getCallId());
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        turnCounter.incrementAndGet();
        cancelActiveLlmStream();
        closeQuietly(activeSttSession);
        closeQuietly(standbySttSession);
        closeQuietly(ttsSession);
        activeSttSession = null;
        standbySttSession = null;
        ttsSession = null;
        if (webSocketClient != null) {
            try {
                webSocketClient.close();
            } catch (final Exception ignored) {
                // Ignore close failure
            }
        }
        if (httpClient != null) {
            try {
                httpClient.close();
            } catch (final Exception ignored) {
                // Ignore close failure
            }
        }
    }

    private void playInitialGreeting(final String greeting) {
        if (greeting == null || greeting.isBlank() || ttsSession == null) {
            return;
        }
        final String trimmed = greeting.trim();
        LOG.infof("[%s] Playing initial Mistral TTS greeting: %s", callSession.getCallId(), trimmed);
        appendHistory(ChatMessage.assistant(trimmed));
        ttsSession.appendText(trimmed);
        ttsSession.flushTurn();
    }

    private void onSpeechStarted(final short[] pcm16Frame) {
        closeQuietly(activeSttSession);
        activeSttSession = takeOrCreateSttSession();
        recording = true;
        speechFrameCount = 0;
        batchSampleCount = 0;
        bufferSpeechFrame(pcm16Frame);
    }

    private void onSpeechActive(final short[] pcm16Frame) {
        if (!recording) {
            return;
        }
        bufferSpeechFrame(pcm16Frame);
    }

    private void onSpeechEnded(final short[] pcm16Frame) {
        if (!recording) {
            return;
        }
        recording = false;
        bufferSpeechFrame(pcm16Frame);
        flushBatchToActiveStt();

        final MistralRealtimeSttSession finishedStt = activeSttSession;
        activeSttSession = null;
        prewarmStandbyStt();

        final int spokenMs = speechFrameCount * config.rtp().ptimeMs();
        if (finishedStt == null || spokenMs < config.ai().mistral().minSpeechMs()) {
            closeQuietly(finishedStt);
            return;
        }

        final long turnId = turnCounter.incrementAndGet();
        finishedStt.finishAndTranscribe().thenAccept(transcript -> onTranscriptReady(turnId, transcript));
    }

    private void bufferSpeechFrame(final short[] pcm16Frame) {
        speechFrameCount++;
        final int remaining = batchBuffer8k.length - batchSampleCount;
        if (pcm16Frame.length <= remaining) {
            System.arraycopy(pcm16Frame, 0, batchBuffer8k, batchSampleCount, pcm16Frame.length);
            batchSampleCount += pcm16Frame.length;
            if (batchSampleCount >= batchBuffer8k.length) {
                flushBatchToActiveStt();
            }
            return;
        }
        flushBatchToActiveStt();
        sendFrameDirectlyToStt(pcm16Frame);
    }

    private void flushBatchToActiveStt() {
        final MistralRealtimeSttSession stt = activeSttSession;
        if (stt == null || batchSampleCount == 0) {
            batchSampleCount = 0;
            return;
        }
        final short[] slice = new short[batchSampleCount];
        System.arraycopy(batchBuffer8k, 0, slice, 0, batchSampleCount);
        batchSampleCount = 0;
        sendFrameDirectlyToStt(slice);
    }

    private void sendFrameDirectlyToStt(final short[] pcm8k) {
        final MistralRealtimeSttSession stt = activeSttSession;
        if (stt == null || pcm8k.length == 0) {
            return;
        }
        final short[] pcm16k = PcmResampler.resample8kTo16k(pcm8k);
        stt.appendAudio16k(pcm16k);
    }

    private void onTranscriptReady(final long turnId, final String transcript) {
        if (!isCurrentTurn(turnId) || transcript == null || transcript.isBlank()) {
            return;
        }
        final String cleanTranscript = transcript.trim();
        LOG.infof("[%s] Caller transcript: %s", callSession.getCallId(), cleanTranscript);

        final List<ChatMessage> requestMessages = buildChatRequestMessages(cleanTranscript);
        appendHistory(ChatMessage.user(cleanTranscript));

        cancelActiveLlmStream();
        activeLlmStream = chatClient.streamCompletion(
                requestMessages,
                token -> onLlmTokenDelta(turnId, token),
                fullReply -> onLlmComplete(turnId, fullReply),
                ex -> LOG.warnf("[%s] Mistral chat stream failed: %s", callSession.getCallId(), ex.getMessage())
        );
    }

    private void onLlmTokenDelta(final long turnId, final String tokenDelta) {
        if (!isCurrentTurn(turnId) || ttsSession == null) {
            return;
        }
        ttsSession.appendText(tokenDelta);
    }

    private void onLlmComplete(final long turnId, final String fullReply) {
        if (!isCurrentTurn(turnId)) {
            return;
        }
        if (fullReply != null && !fullReply.isBlank()) {
            LOG.infof("[%s] Mistral reply: %s", callSession.getCallId(), fullReply);
            appendHistory(ChatMessage.assistant(fullReply));
            if (ttsSession != null) {
                ttsSession.flushTurn();
            }
        }
    }

    private void onSynthesizedAudio(final short[] pcm8k) {
        if (closed.get() || callSession == null || !callSession.isActive()) {
            return;
        }
        callSession.sendOutboundPcm16Audio(pcm8k);
    }

    private void onTtsTurnDone() {
        if (callSession != null) {
            callSession.setAiSpeaking(false);
        }
    }

    private List<ChatMessage> buildChatRequestMessages(final String userTranscript) {
        final List<ChatMessage> messages = new ArrayList<>();
        messages.add(ChatMessage.system(systemPrompt));
        synchronized (conversationHistory) {
            messages.addAll(conversationHistory);
        }
        messages.add(ChatMessage.user(userTranscript));
        return List.copyOf(messages);
    }

    private void appendHistory(final ChatMessage message) {
        final int maxMessages = Math.max(2, config.ai().mistral().maxHistoryTurns() * 2);
        synchronized (conversationHistory) {
            conversationHistory.addLast(message);
            while (conversationHistory.size() > maxMessages) {
                conversationHistory.removeFirst();
            }
        }
    }

    private MistralRealtimeSttSession takeOrCreateSttSession() {
        final MistralRealtimeSttSession existing = standbySttSession;
        standbySttSession = null;
        if (existing != null) {
            return existing;
        }
        final MistralRealtimeSttSession fresh = createSttSession();
        fresh.connect();
        return fresh;
    }

    private void prewarmStandbyStt() {
        if (closed.get() || httpClient == null) {
            return;
        }
        closeQuietly(standbySttSession);
        final MistralRealtimeSttSession next = createSttSession();
        standbySttSession = next;
        next.connect();
    }

    private MistralRealtimeSttSession createSttSession() {
        return new MistralRealtimeSttSession(
                callSession.getCallId(),
                webSocketClient,
                config.ai().mistral(),
                apiKey
        );
    }

    private boolean isCurrentTurn(final long turnId) {
        return !closed.get()
                && callSession != null
                && callSession.isActive()
                && turnCounter.get() == turnId;
    }

    private void cancelActiveLlmStream() {
        final MistralChatStreamClient.ActiveStream current = activeLlmStream;
        activeLlmStream = null;
        if (current != null) {
            current.cancel();
        }
    }

    private String resolveApiKey() {
        return config.ai().mistral().apiKey()
                .filter(k -> !k.isBlank())
                .or(() -> config.ai().apiKey().filter(k -> !k.isBlank()))
                .orElse("");
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (final Exception ignored) {
            // Ignore cleanup failure
        }
    }
}
