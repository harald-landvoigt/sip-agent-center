package com.landvoigtit.session;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.landvoigtit.ai.knowledge.MarkdownSection;
import com.landvoigtit.config.VoiceGatewayConfig;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Asynchronous per-call conversation and RAG audit logger.
 * Writes one JSONL file per call session on a dedicated background writer thread so the Vert.x event loop never blocks.
 */
@ApplicationScoped
public class ConversationSessionLogger {

    private static final Logger LOG = Logger.getLogger(ConversationSessionLogger.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter FILE_TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    private static final int MAX_SANITIZED_CALL_ID_LENGTH = 64;

    private final VoiceGatewayConfig.SessionLogConfig config;
    private final ExecutorService writerExecutor;

    @Inject
    public ConversationSessionLogger(final VoiceGatewayConfig gatewayConfig) {
        this(gatewayConfig.sessionLog());
    }

    public ConversationSessionLogger(final VoiceGatewayConfig.SessionLogConfig config) {
        this.config = config;
        this.writerExecutor = Executors.newSingleThreadExecutor(runnable -> {
            final Thread thread = new Thread(runnable, "session-log-writer");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    public void shutdown() {
        writerExecutor.shutdown();
        try {
            if (!writerExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                writerExecutor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            writerExecutor.shutdownNow();
        }
    }

    /**
     * Opens a per-call session log handle, or returns a no-op handle when session logging is disabled.
     */
    public SessionLogHandle openSession(final String callId) {
        if (!config.enabled()) {
            return SessionLogHandle.noop();
        }
        final String dirConfig = config.directory().map(String::trim).orElse("");
        if (dirConfig.isEmpty()) {
            LOG.warnf("[%s] voice.session-log.enabled=true but voice.session-log.directory is not set", callId);
            return SessionLogHandle.noop();
        }

        final Path directory = Path.of(dirConfig).toAbsolutePath().normalize();
        final String fileName = FILE_TIMESTAMP_FORMAT.format(Instant.now()) + "_" + sanitizeCallId(callId) + ".jsonl";
        final Path logFile = directory.resolve(fileName);
        return new ActiveSessionLogHandle(callId, logFile, config.includeRagContent(), writerExecutor);
    }

    static String sanitizeCallId(final String callId) {
        if (callId == null || callId.isBlank()) {
            return "unknown-call";
        }
        final StringBuilder sanitized = new StringBuilder(Math.min(callId.length(), MAX_SANITIZED_CALL_ID_LENGTH));
        for (int i = 0; i < callId.length() && sanitized.length() < MAX_SANITIZED_CALL_ID_LENGTH; i++) {
            final char c = callId.charAt(i);
            final boolean safe = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            sanitized.append(safe ? c : '_');
        }
        return sanitized.toString();
    }

    /**
     * Per-call structured conversation and RAG event logger.
     */
    public interface SessionLogHandle {

        void logCallStarted(String provider, String fromUri, String toUri, int payloadType);

        void logGreeting(String greetingText);

        void logCallerTranscript(long turnId, String transcript);

        void logRagRetrieval(
                long turnId,
                String query,
                List<MarkdownSection> sections,
                long elapsedMs,
                boolean superseded,
                String errorMessage);

        void logAssistantReply(long turnId, String reply, long llmElapsedMs);

        void logBargeIn(long cancelledTurnId);

        default void logBargeInPrompt(final String promptText) {}

        default void logTtsErrorPrompt(final long turnId, final String stage, final String promptText) {}

        default void logPipelineError(final long turnId, final String stage, final String detail) {}

        void logCallEnded(long durationMs);

        static SessionLogHandle noop() {
            return NoopSessionLogHandle.INSTANCE;
        }
    }

    private enum NoopSessionLogHandle implements SessionLogHandle {
        INSTANCE;

        @Override public void logCallStarted(final String provider, final String fromUri, final String toUri, final int payloadType) {}
        @Override public void logGreeting(final String greetingText) {}
        @Override public void logCallerTranscript(final long turnId, final String transcript) {}
        @Override public void logRagRetrieval(
                final long turnId, final String query, final List<MarkdownSection> sections,
                final long elapsedMs, final boolean superseded, final String errorMessage) {}
        @Override public void logAssistantReply(final long turnId, final String reply, final long llmElapsedMs) {}
        @Override public void logBargeIn(final long cancelledTurnId) {}
        @Override public void logCallEnded(final long durationMs) {}
    }

    private static final class ActiveSessionLogHandle implements SessionLogHandle {

        private final String callId;
        private final Path logFile;
        private final boolean includeRagContent;
        private final ExecutorService writerExecutor;

        private ActiveSessionLogHandle(
                final String callId,
                final Path logFile,
                final boolean includeRagContent,
                final ExecutorService writerExecutor) {
            this.callId = callId;
            this.logFile = logFile;
            this.includeRagContent = includeRagContent;
            this.writerExecutor = writerExecutor;
        }

        @Override
        public void logCallStarted(
                final String provider,
                final String fromUri,
                final String toUri,
                final int payloadType) {
            final ObjectNode event = baseEvent("call_started");
            event.put("provider", provider);
            event.put("from", fromUri != null ? fromUri : "");
            event.put("to", toUri != null ? toUri : "");
            event.put("payloadType", payloadType);
            submitAsync(event);
        }

        @Override
        public void logGreeting(final String greetingText) {
            final ObjectNode event = baseEvent("greeting");
            event.put("text", greetingText);
            submitAsync(event);
        }

        @Override
        public void logCallerTranscript(final long turnId, final String transcript) {
            final ObjectNode event = baseEvent("caller_transcript");
            event.put("turnId", turnId);
            event.put("text", transcript);
            submitAsync(event);
        }

        @Override
        public void logRagRetrieval(
                final long turnId,
                final String query,
                final List<MarkdownSection> sections,
                final long elapsedMs,
                final boolean superseded,
                final String errorMessage) {
            final ObjectNode event = baseEvent("rag_retrieval");
            event.put("turnId", turnId);
            event.put("query", query);
            event.put("elapsedMs", elapsedMs);
            event.put("superseded", superseded);
            if (errorMessage != null && !errorMessage.isBlank()) {
                event.put("error", errorMessage);
            }
            final List<MarkdownSection> safeSections = (sections != null) ? sections : List.of();
            event.put("matchCount", safeSections.size());

            final ArrayNode sectionArray = event.putArray("sections");
            for (final MarkdownSection section : safeSections) {
                final ObjectNode item = sectionArray.addObject();
                item.put("sourceFile", section.sourceFile());
                item.put("headingPath", section.headingPath());
                item.put("score", Math.round(section.score() * 100.0) / 100.0);
                item.put("chars", section.content().length());
                if (includeRagContent) {
                    item.put("content", section.content());
                }
            }
            submitAsync(event);
        }

        @Override
        public void logAssistantReply(final long turnId, final String reply, final long llmElapsedMs) {
            final ObjectNode event = baseEvent("assistant_reply");
            event.put("turnId", turnId);
            event.put("elapsedMs", llmElapsedMs);
            event.put("text", reply);
            submitAsync(event);
        }

        @Override
        public void logBargeIn(final long cancelledTurnId) {
            final ObjectNode event = baseEvent("barge_in");
            event.put("cancelledTurnId", cancelledTurnId);
            submitAsync(event);
        }

        @Override
        public void logBargeInPrompt(final String promptText) {
            final ObjectNode event = baseEvent("barge_in_prompt");
            event.put("text", promptText);
            submitAsync(event);
        }

        @Override
        public void logTtsErrorPrompt(final long turnId, final String stage, final String promptText) {
            final ObjectNode event = baseEvent("tts_error_prompt");
            if (turnId >= 0L) {
                event.put("turnId", turnId);
            }
            event.put("stage", stage != null ? stage : "unknown");
            event.put("text", promptText != null ? promptText : "");
            submitAsync(event);
        }

        @Override
        public void logPipelineError(final long turnId, final String stage, final String detail) {
            final ObjectNode event = baseEvent("pipeline_error");
            if (turnId >= 0L) {
                event.put("turnId", turnId);
            }
            event.put("stage", stage != null ? stage : "unknown");
            event.put("detail", detail != null ? detail : "");
            submitAsync(event);
        }

        @Override
        public void logCallEnded(final long durationMs) {
            final ObjectNode event = baseEvent("call_ended");
            event.put("durationMs", durationMs);
            submitAsync(event);
        }

        private ObjectNode baseEvent(final String eventType) {
            final ObjectNode node = MAPPER.createObjectNode();
            node.put("timestamp", Instant.now().toString());
            node.put("callId", callId);
            node.put("event", eventType);
            return node;
        }

        private void submitAsync(final ObjectNode event) {
            final String line;
            try {
                line = MAPPER.writeValueAsString(event) + System.lineSeparator();
            } catch (final Exception e) {
                LOG.warnf("[%s] Failed to serialize session log event: %s", callId, e.getMessage());
                return;
            }
            if (writerExecutor.isShutdown()) {
                return;
            }
            writerExecutor.execute(() -> appendLine(line));
        }

        private void appendLine(final String line) {
            try {
                final Path parent = logFile.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(
                        logFile,
                        line,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND
                );
            } catch (final IOException e) {
                LOG.warnf("[%s] Failed to write session log file %s: %s", callId, logFile, e.getMessage());
            }
        }
    }
}
