package com.landvoigtit.ai.mistral;

import com.landvoigtit.ai.AiVoiceSession;
import com.landvoigtit.ai.knowledge.KnowledgeRetriever;
import com.landvoigtit.ai.knowledge.MarkdownSection;
import com.landvoigtit.audio.PcmResampler;
import com.landvoigtit.audio.VoiceActivityDetector.VadState;
import com.landvoigtit.config.VoiceGatewayConfig;
import com.landvoigtit.session.CallSession;
import com.landvoigtit.session.ConversationSessionLogger;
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
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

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
    private static final int MAX_CONSECUTIVE_BARGE_IN_PROMPTS = 1;
    private static final int MAX_CONSECUTIVE_TTS_ERROR_PROMPTS = 1;

    private final Vertx vertx;
    private final VoiceGatewayConfig config;
    private final KnowledgeRetriever knowledgeRetriever;
    private final ConversationSessionLogger.SessionLogHandle sessionLog;
    private final Deque<ChatMessage> conversationHistory = new ArrayDeque<>();
    private final AtomicLong turnCounter = new AtomicLong(0L);
    private final AtomicInteger consecutiveBargeInPrompts = new AtomicInteger(0);
    private final AtomicInteger consecutiveTtsErrorPrompts = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object turnLock = new Object();

    private final short[] batchBuffer8k = new short[BATCH_FRAMES_100MS * FRAME_SAMPLES_8K];
    private int batchSampleCount;
    private int speechFrameCount;
    private volatile boolean recording;
    private volatile boolean bargeInPending;
    private boolean currentUtteranceFromBargeIn;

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
        this(vertx, config, KnowledgeRetriever.noop(), ConversationSessionLogger.SessionLogHandle.noop());
    }

    public MistralVoicePipeline(
            final Vertx vertx,
            final VoiceGatewayConfig config,
            final KnowledgeRetriever knowledgeRetriever) {
        this(vertx, config, knowledgeRetriever, ConversationSessionLogger.SessionLogHandle.noop());
    }

    public MistralVoicePipeline(
            final Vertx vertx,
            final VoiceGatewayConfig config,
            final KnowledgeRetriever knowledgeRetriever,
            final ConversationSessionLogger.SessionLogHandle sessionLog) {
        this.vertx = vertx;
        this.config = config;
        this.knowledgeRetriever = (knowledgeRetriever != null) ? knowledgeRetriever : KnowledgeRetriever.noop();
        this.sessionLog = (sessionLog != null) ? sessionLog : ConversationSessionLogger.SessionLogHandle.noop();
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
                this::onTtsTurnDone,
                this::onTtsError,
                this::onTtsTurnInterrupted
        );

        prewarmStandbyStt();
        ttsSession.connect();
        sessionLog.logCallStarted(
                config.ai().provider(),
                callSession.getFrom(),
                callSession.getTo(),
                callSession.getPayloadType()
        );
        playInitialGreeting(config.ai().greetingMessage());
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
        final long cancelledTurnId;
        final MistralChatStreamClient.ActiveStream streamToCancel;
        synchronized (turnLock) {
            cancelledTurnId = turnCounter.getAndIncrement();
            bargeInPending = true;
            streamToCancel = activeLlmStream;
            activeLlmStream = null;
        }
        cancelStreamQuietly(streamToCancel);
        if (ttsSession != null) {
            ttsSession.resetForBargeIn();
        }
        sessionLog.logBargeIn(cancelledTurnId);
        LOG.infof("[%s] Barge-in processed in Mistral pipeline: cancelled active turn %d",
                callSession.getCallId(), cancelledTurnId);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        turnCounter.incrementAndGet();
        if (callSession != null) {
            sessionLog.logCallEnded(System.currentTimeMillis() - callSession.getStartTimeMs());
        }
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
        sessionLog.logGreeting(trimmed);
        appendHistory(ChatMessage.assistant(trimmed));
        synchronized (turnLock) {
            if (closed.get() || !callSession.isActive() || ttsSession == null) {
                return;
            }
            callSession.setAiSpeaking(true);
            ttsSession.appendText(trimmed);
            ttsSession.flushTurn();
        }
    }

    private void onSpeechStarted(final short[] pcm16Frame) {
        closeQuietly(activeSttSession);
        activeSttSession = takeOrCreateSttSession();
        currentUtteranceFromBargeIn = bargeInPending;
        bargeInPending = false;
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
        final boolean fromBargeIn = currentUtteranceFromBargeIn;
        currentUtteranceFromBargeIn = false;
        bufferSpeechFrame(pcm16Frame);
        flushBatchToActiveStt();

        final MistralRealtimeSttSession finishedStt = activeSttSession;
        activeSttSession = null;
        prewarmStandbyStt();

        final int spokenMs = speechFrameCount * config.rtp().ptimeMs();
        if (finishedStt == null || spokenMs < config.ai().minSpeechMs()) {
            closeQuietly(finishedStt);
            if (fromBargeIn) {
                playBargeInPrompt(turnCounter.get(), "speech_too_short");
            }
            return;
        }

        final long turnId;
        final MistralChatStreamClient.ActiveStream supersededStream;
        final boolean hadActiveTts;
        synchronized (turnLock) {
            turnId = turnCounter.incrementAndGet();
            supersededStream = activeLlmStream;
            activeLlmStream = null;
            hadActiveTts = ttsSession != null && ttsSession.hasActiveTurn();
            if (supersededStream != null || hadActiveTts) {
                callSession.setAiSpeaking(false);
            }
        }
        cancelStreamQuietly(supersededStream);
        if (hadActiveTts) {
            if (callSession.getRtpSession() != null) {
                callSession.getRtpSession().flushOutboundAudio();
            }
            ttsSession.abortInflightTurn();
        }
        final boolean interruptedResponse = fromBargeIn || supersededStream != null || hadActiveTts;
        finishedStt.finishAndTranscribe()
                .whenComplete((transcript, error) -> onTranscriptReady(turnId, transcript, error, interruptedResponse));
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

    private void onTranscriptReady(
            final long turnId,
            final String transcript,
            final Throwable error,
            final boolean fromBargeIn) {
        if (!isCurrentTurn(turnId)) {
            return;
        }
        if (error != null) {
            sessionLog.logPipelineError(turnId, "stt_error", formatErrorDetail(error));
        }
        if (error != null || !hasSpokenContent(transcript)) {
            if (fromBargeIn) {
                final String reason = (error != null) ? "stt_error" : "no_spoken_content";
                playBargeInPrompt(turnId, reason);
            }
            return;
        }
        consecutiveBargeInPrompts.set(0);
        consecutiveTtsErrorPrompts.set(0);
        final String cleanTranscript = transcript.trim();
        LOG.infof("[%s] Caller transcript (turn %d): %s", callSession.getCallId(), turnId, cleanTranscript);
        sessionLog.logCallerTranscript(turnId, cleanTranscript);

        final long retrievalStartNanos = System.nanoTime();
        knowledgeRetriever.retrieve(cleanTranscript).whenComplete(
                (sections, retrievalError) ->
                        onKnowledgeRetrieved(turnId, cleanTranscript, sections, retrievalError, retrievalStartNanos)
        );
    }

    private void playBargeInPrompt(final long expectedTurnId, final String reason) {
        if (!isCurrentTurn(expectedTurnId) || recording || ttsSession == null) {
            return;
        }
        final String prompt = config.ai().bargeInPromptMessage();
        if (prompt == null || prompt.isBlank()) {
            return;
        }
        if (consecutiveBargeInPrompts.incrementAndGet() > MAX_CONSECUTIVE_BARGE_IN_PROMPTS) {
            LOG.infof("[%s] Suppressing repeated barge-in ask-back prompt (reason=%s)",
                    callSession.getCallId(), reason);
            return;
        }
        final String trimmed = prompt.trim();
        synchronized (turnLock) {
            if (!isCurrentTurn(expectedTurnId) || recording || ttsSession == null) {
                return;
            }
            LOG.infof("[%s] Barge-in produced no valid speech (%s); asking caller back: %s",
                    callSession.getCallId(), reason, trimmed);
            sessionLog.logBargeInPrompt(trimmed);
            callSession.setAiSpeaking(true);
            ttsSession.appendText(trimmed);
            ttsSession.flushTurn();
        }
    }

    static boolean hasSpokenContent(final String transcript) {
        if (transcript == null || transcript.isBlank()) {
            return false;
        }
        return transcript.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    private void onKnowledgeRetrieved(
            final long turnId,
            final String cleanTranscript,
            final List<MarkdownSection> sections,
            final Throwable error,
            final long retrievalStartNanos) {
        final long elapsedMs = (System.nanoTime() - retrievalStartNanos) / 1_000_000L;
        final List<MarkdownSection> safeSections = (error == null && sections != null) ? sections : List.of();
        final String errorMessage = (error != null) ? error.getMessage() : null;

        final MistralChatStreamClient.ActiveStream previousStream;
        synchronized (turnLock) {
            if (!isCurrentTurn(turnId)) {
                logSupersededRag(turnId, cleanTranscript, safeSections, elapsedMs, errorMessage);
                return;
            }
            previousStream = activeLlmStream;
            activeLlmStream = null;
            callSession.setAiSpeaking(true);
        }
        cancelStreamQuietly(previousStream);
        logRagOutcome(turnId, cleanTranscript, safeSections, elapsedMs, error, errorMessage);
        sessionLog.logRagRetrieval(turnId, cleanTranscript, safeSections, elapsedMs, false, errorMessage);

        final List<ChatMessage> requestMessages = buildChatRequestMessages(cleanTranscript, safeSections);
        appendHistory(ChatMessage.user(cleanTranscript));
        startLlmStream(turnId, requestMessages);
    }

    private void logSupersededRag(
            final long turnId,
            final String cleanTranscript,
            final List<MarkdownSection> safeSections,
            final long elapsedMs,
            final String errorMessage) {
        sessionLog.logRagRetrieval(turnId, cleanTranscript, safeSections, elapsedMs, true, errorMessage);
        if (callSession != null) {
            LOG.infof("[%s] RAG turn %d discarded after %d ms (superseded by barge-in/hangup)",
                    callSession.getCallId(), turnId, elapsedMs);
        }
    }

    private void startLlmStream(final long turnId, final List<ChatMessage> requestMessages) {
        final long llmStartNanos = System.nanoTime();
        final AtomicBoolean streamFinished = new AtomicBoolean(false);
        final MistralChatStreamClient.ActiveStream stream = chatClient.streamCompletion(
                requestMessages,
                token -> onLlmTokenDelta(turnId, token),
                fullReply -> {
                    streamFinished.set(true);
                    onLlmComplete(turnId, fullReply, llmStartNanos);
                },
                ex -> {
                    streamFinished.set(true);
                    onLlmError(turnId, ex);
                }
        );
        final boolean superseded;
        synchronized (turnLock) {
            if (!isCurrentTurn(turnId)) {
                superseded = true;
            } else {
                if (!streamFinished.get()) {
                    activeLlmStream = stream;
                }
                superseded = false;
            }
        }
        if (superseded) {
            stream.cancel();
        }
    }

    private void logRagOutcome(
            final long turnId,
            final String cleanTranscript,
            final List<MarkdownSection> safeSections,
            final long elapsedMs,
            final Throwable error,
            final String errorMessage) {
        if (error != null) {
            LOG.warnf("[%s] Markdown knowledge retrieval failed for turn %d (%d ms), continuing without extra context: %s",
                    callSession.getCallId(), turnId, elapsedMs, errorMessage);
        } else if (!safeSections.isEmpty()) {
            final int totalChars = safeSections.stream().mapToInt(s -> s.content().length()).sum();
            LOG.infof("[%s] RAG turn %d matched %d section(s) in %d ms (%d chars): %s",
                    callSession.getCallId(), turnId, safeSections.size(), elapsedMs, totalChars,
                    formatSectionSummary(safeSections));
        } else if (config.ai().knowledge() != null && config.ai().knowledge().enabled()) {
            LOG.infof("[%s] RAG turn %d matched 0 sections in %d ms (query='%s')",
                    callSession.getCallId(), turnId, elapsedMs, cleanTranscript);
        }
    }

    private void onLlmTokenDelta(final long turnId, final String tokenDelta) {
        synchronized (turnLock) {
            if (!isCurrentTurn(turnId) || ttsSession == null) {
                return;
            }
            ttsSession.appendText(tokenDelta);
        }
    }

    private void onLlmComplete(final long turnId, final String fullReply, final long llmStartNanos) {
        final boolean hasReply = fullReply != null && !fullReply.isBlank();
        synchronized (turnLock) {
            if (!isCurrentTurn(turnId)) {
                return;
            }
            activeLlmStream = null;
            if (hasReply && ttsSession != null) {
                ttsSession.flushTurn();
            } else if (callSession != null) {
                callSession.setAiSpeaking(false);
            }
        }
        if (!hasReply) {
            if (ttsSession != null) {
                ttsSession.abortInflightTurn();
            }
            return;
        }
        final long llmElapsedMs = (System.nanoTime() - llmStartNanos) / 1_000_000L;
        LOG.infof("[%s] Mistral reply (turn %d, %d ms): %s",
                callSession.getCallId(), turnId, llmElapsedMs, fullReply);
        sessionLog.logAssistantReply(turnId, fullReply, llmElapsedMs);
        appendHistory(ChatMessage.assistant(fullReply));
    }

    private void onLlmError(final long turnId, final Throwable error) {
        final MistralChatStreamClient.ActiveStream streamToCancel;
        synchronized (turnLock) {
            if (!isCurrentTurn(turnId)) {
                return;
            }
            streamToCancel = activeLlmStream;
            activeLlmStream = null;
            if (callSession != null) {
                callSession.setAiSpeaking(false);
            }
        }
        cancelStreamQuietly(streamToCancel);
        if (ttsSession != null) {
            ttsSession.abortInflightTurn();
        }
        final String detail = formatErrorDetail(error);
        LOG.warnf("[%s] Mistral chat stream failed (turn %d): %s", callSession.getCallId(), turnId, detail);
        sessionLog.logPipelineError(turnId, "llm_stream_error", detail);
    }

    private static String formatSectionSummary(final List<MarkdownSection> sections) {
        return sections.stream()
                .map(s -> String.format(Locale.ROOT, "%s#%s (score=%.2f, %dc)",
                        s.sourceFile(), s.headingPath(), s.score(), s.content().length()))
                .collect(Collectors.joining(", ", "[", "]"));
    }

    private void onSynthesizedAudio(final short[] pcm8k) {
        if (closed.get() || callSession == null || !callSession.isActive()) {
            return;
        }
        callSession.sendOutboundPcm16Audio(pcm8k);
    }

    private void onTtsTurnDone() {
        synchronized (turnLock) {
            if (activeLlmStream != null) {
                return;
            }
            if (callSession != null) {
                callSession.setAiSpeaking(false);
            }
        }
    }

    private void onTtsError(final String stage, final String detail) {
        if (closed.get()) {
            return;
        }
        sessionLog.logPipelineError(turnCounter.get(), stage, detail);
    }

    private void onTtsTurnInterrupted(final String stage, final String detail) {
        if (closed.get() || callSession == null || !callSession.isActive()) {
            return;
        }
        final MistralChatStreamClient.ActiveStream streamToCancel;
        final long interruptedTurnId;
        synchronized (turnLock) {
            streamToCancel = activeLlmStream;
            activeLlmStream = null;
            interruptedTurnId = turnCounter.getAndIncrement();
            callSession.setAiSpeaking(false);
        }
        cancelStreamQuietly(streamToCancel);
        playTtsErrorPrompt(interruptedTurnId, stage);
    }

    private void playTtsErrorPrompt(final long interruptedTurnId, final String stage) {
        if (closed.get() || callSession == null || !callSession.isActive() || recording || ttsSession == null) {
            return;
        }
        final String prompt = config.ai().ttsErrorPromptMessage();
        if (prompt == null || prompt.isBlank()) {
            return;
        }
        if (consecutiveTtsErrorPrompts.incrementAndGet() > MAX_CONSECUTIVE_TTS_ERROR_PROMPTS) {
            LOG.infof("[%s] Suppressing repeated TTS error fallback prompt (stage=%s)",
                    callSession.getCallId(), stage);
            return;
        }
        final String trimmed = prompt.trim();
        synchronized (turnLock) {
            if (closed.get() || !callSession.isActive() || recording || ttsSession == null) {
                return;
            }
            LOG.infof("[%s] TTS turn interrupted (%s); speaking fallback prompt: %s",
                    callSession.getCallId(), stage, trimmed);
            sessionLog.logTtsErrorPrompt(interruptedTurnId, stage, trimmed);
            callSession.setAiSpeaking(true);
            ttsSession.appendText(trimmed);
            ttsSession.flushTurn();
        }
    }

    private List<ChatMessage> buildChatRequestMessages(
            final String userTranscript,
            final List<MarkdownSection> retrievedSections) {
        final List<ChatMessage> messages = new ArrayList<>();
        final String turnSystemPrompt = MistralPromptComposer.composeTurnSystemPrompt(systemPrompt, retrievedSections);
        messages.add(ChatMessage.system(turnSystemPrompt));
        synchronized (conversationHistory) {
            messages.addAll(conversationHistory);
        }
        messages.add(ChatMessage.user(userTranscript));
        return List.copyOf(messages);
    }

    private void appendHistory(final ChatMessage message) {
        final int maxMessages = Math.max(2, config.ai().maxHistoryTurns() * 2);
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
                config.ai().language(),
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
        final MistralChatStreamClient.ActiveStream current;
        synchronized (turnLock) {
            current = activeLlmStream;
            activeLlmStream = null;
        }
        cancelStreamQuietly(current);
    }

    private static void cancelStreamQuietly(final MistralChatStreamClient.ActiveStream stream) {
        if (stream != null) {
            stream.cancel();
        }
    }

    private static String formatErrorDetail(final Throwable error) {
        if (error == null) {
            return "unknown error";
        }
        return (error.getMessage() != null && !error.getMessage().isBlank())
                ? error.getMessage()
                : error.getClass().getSimpleName();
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
