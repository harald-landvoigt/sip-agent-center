package com.landvoigtit.session;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.landvoigtit.ai.knowledge.MarkdownSection;
import com.landvoigtit.config.VoiceGatewayConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationSessionLoggerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void testWritesStructuredJsonlEventsIncludingRagMetadata() throws Exception {
        final ConversationSessionLogger logger = new ConversationSessionLogger(
                createConfig(true, tempDir.toString(), false)
        );
        final ConversationSessionLogger.SessionLogHandle handle = logger.openSession("call-42@192.168.1.38");

        handle.logCallStarted("mistral", "sip:caller@lan", "sip:agent@lan", 8);
        handle.logGreeting("Guten Tag!");
        handle.logCallerTranscript(1L, "Wann sind die Oeffnungszeiten vom Kundenservice?");
        handle.logRagRetrieval(
                1L,
                "Wann sind die Oeffnungszeiten vom Kundenservice?",
                List.of(new MarkdownSection("oeffnungszeiten.md", "Kundenservice", "Montag bis Donnerstag 08:00 bis 17:00 Uhr", 7.25)),
                3L,
                false,
                null
        );
        handle.logAssistantReply(1L, "Montag bis Donnerstag ab acht Uhr.", 420L);
        handle.logBargeIn(2L);
        handle.logBargeInPrompt("Entschuldigung, wollten Sie etwas sagen?");
        handle.logTtsErrorPrompt(2L, "tts_socket_closed", "Entschuldigung, die Sprachausgabe wurde unterbrochen.");
        handle.logPipelineError(2L, "llm_stream_error", "Mistral Chat HTTP 503");
        handle.logCallEnded(5000L);
        logger.shutdown();

        final List<Path> files;
        try (Stream<Path> list = Files.list(tempDir)) {
            files = list.toList();
        }
        assertEquals(1, files.size());
        assertTrue(files.get(0).getFileName().toString().endsWith("_call-42_192.168.1.38.jsonl"));

        final List<String> lines = Files.readAllLines(files.get(0), StandardCharsets.UTF_8);
        assertEquals(10, lines.size());
        final JsonNode bargeInPromptEvent = MAPPER.readTree(lines.get(6));
        assertEquals("barge_in_prompt", bargeInPromptEvent.path("event").asString());
        assertEquals("Entschuldigung, wollten Sie etwas sagen?", bargeInPromptEvent.path("text").asString());

        final JsonNode ttsErrorPromptEvent = MAPPER.readTree(lines.get(7));
        assertEquals("tts_error_prompt", ttsErrorPromptEvent.path("event").asString());
        assertEquals(2L, ttsErrorPromptEvent.path("turnId").asLong());
        assertEquals("tts_socket_closed", ttsErrorPromptEvent.path("stage").asString());
        assertEquals("Entschuldigung, die Sprachausgabe wurde unterbrochen.", ttsErrorPromptEvent.path("text").asString());

        final JsonNode pipelineErrorEvent = MAPPER.readTree(lines.get(8));
        assertEquals("pipeline_error", pipelineErrorEvent.path("event").asString());
        assertEquals(2L, pipelineErrorEvent.path("turnId").asLong());
        assertEquals("llm_stream_error", pipelineErrorEvent.path("stage").asString());
        assertEquals("Mistral Chat HTTP 503", pipelineErrorEvent.path("detail").asString());

        final JsonNode ragEvent = MAPPER.readTree(lines.get(3));
        assertEquals("rag_retrieval", ragEvent.path("event").asString());
        assertEquals(1, ragEvent.path("matchCount").asInt());
        assertEquals(3L, ragEvent.path("elapsedMs").asLong());
        assertFalse(ragEvent.path("superseded").asBoolean());
        assertEquals("oeffnungszeiten.md", ragEvent.path("sections").get(0).path("sourceFile").asString());
        assertEquals("Kundenservice", ragEvent.path("sections").get(0).path("headingPath").asString());
        assertFalse(ragEvent.path("sections").get(0).has("content"), "content should be omitted when includeRagContent=false");
    }

    @Test
    void testIncludeRagContentFlagSerializesFullSectionText() throws Exception {
        final ConversationSessionLogger logger = new ConversationSessionLogger(
                createConfig(true, tempDir.toString(), true)
        );
        final ConversationSessionLogger.SessionLogHandle handle = logger.openSession("call-content");
        handle.logRagRetrieval(
                1L,
                "Versandzeiten",
                List.of(new MarkdownSection("versand.md", "Expressversand", "Bestellungen bis 13 Uhr gehen am selben Tag raus.", 5.0)),
                1L,
                false,
                null
        );
        logger.shutdown();

        final Path logFile;
        try (Stream<Path> list = Files.list(tempDir)) {
            logFile = list.findFirst().orElseThrow();
        }
        final JsonNode ragEvent = MAPPER.readTree(Files.readAllLines(logFile, StandardCharsets.UTF_8).get(0));
        assertEquals("Bestellungen bis 13 Uhr gehen am selben Tag raus.", ragEvent.path("sections").get(0).path("content").asString());
    }

    @Test
    void testDisabledLoggerCreatesNoFiles() throws Exception {
        final ConversationSessionLogger logger = new ConversationSessionLogger(
                createConfig(false, tempDir.toString(), false)
        );
        final ConversationSessionLogger.SessionLogHandle handle = logger.openSession("disabled-call");
        handle.logCallStarted("mistral", "a", "b", 8);
        handle.logCallEnded(10L);
        logger.shutdown();

        try (Stream<Path> list = Files.list(tempDir)) {
            assertEquals(0L, list.count());
        }
    }

    private static VoiceGatewayConfig.SessionLogConfig createConfig(
            final boolean enabled,
            final String directory,
            final boolean includeRagContent) {
        return new VoiceGatewayConfig.SessionLogConfig() {
            @Override public boolean enabled() { return enabled; }
            @Override public Optional<String> directory() { return Optional.ofNullable(directory); }
            @Override public boolean includeRagContent() { return includeRagContent; }
        };
    }
}
