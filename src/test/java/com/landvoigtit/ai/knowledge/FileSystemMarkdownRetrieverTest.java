package com.landvoigtit.ai.knowledge;

import com.landvoigtit.config.VoiceGatewayConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileSystemMarkdownRetrieverTest {

    @TempDir
    Path tempDir;

    @Test
    void testRetrievesOnlyRelevantSectionsOnDemandAndReflectsLiveDiskChanges() throws Exception {
        final Path infoFile = tempDir.resolve("unternehmen.md");
        Files.writeString(infoFile, """
                ---
                title: Unternehmensdaten
                ---
                # Landvoigt IT

                ## Öffnungszeiten
                Wir sind Montag bis Freitag von 08:30 bis 17:00 Uhr telefonisch erreichbar.

                ## Preise und Pakete
                Das Basis-Wartungspaket kostet 120 Euro pro Monat.
                """, StandardCharsets.UTF_8);

        final Path nestedDir = tempDir.resolve("support");
        Files.createDirectories(nestedDir);
        Files.writeString(nestedDir.resolve("notfall.md"), """
                # Notfallhotline
                ```bash
                # Kein Markdown Header im Codeblock
                echo "ok"
                ```
                Bei kritischen Stoerungen erreichen Sie unseren Bereitschaftsdienst rund um die Uhr.
                """, StandardCharsets.UTF_8);

        // Hidden file and non-markdown file must be ignored
        Files.writeString(tempDir.resolve(".secret.md"), "# Öffnungszeiten\nGeheim", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("notes.txt"), "# Öffnungszeiten\nTextdatei", StandardCharsets.UTF_8);

        final FileSystemMarkdownRetriever retriever = new FileSystemMarkdownRetriever(createConfig(true, tempDir.toString(), 2, 4000));
        try {
            // 1. Query about opening hours retrieves only the Öffnungszeiten section
            final List<MarkdownSection> openingHours = retriever.retrieve("Wann sind Ihre Oeffnungszeiten?")
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            assertEquals(1, openingHours.size());
            assertEquals("unternehmen.md", openingHours.get(0).sourceFile());
            assertEquals("Landvoigt IT > Öffnungszeiten", openingHours.get(0).headingPath());
            assertTrue(openingHours.get(0).content().contains("08:30 bis 17:00"));
            assertFalse(openingHours.get(0).content().contains("120 Euro"));

            // 2. Query about a topic not yet on disk returns nothing
            final List<MarkdownSection> beforeUpdate = retriever.retrieve("Wo kann ich parken?")
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertTrue(beforeUpdate.isEmpty());

            // 3. Add a new .md file on disk — must be picked up immediately on the next turn without reload
            Files.writeString(tempDir.resolve("anfahrt.md"), """
                    # Anfahrt und Parken
                    Besucher koennen kostenlos in der Tiefgarage parken.
                    """, StandardCharsets.UTF_8);

            final List<MarkdownSection> afterUpdate = retriever.retrieve("Wo kann ich parken?")
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            assertEquals(1, afterUpdate.size());
            assertEquals("anfahrt.md", afterUpdate.get(0).sourceFile());
            assertTrue(afterUpdate.get(0).content().contains("Tiefgarage"));
        } finally {
            retriever.shutdown();
        }
    }

    @Test
    void testMissingDirectoryAndDisabledConfigReturnEmptyGracefully() throws Exception {
        final FileSystemMarkdownRetriever disabled = new FileSystemMarkdownRetriever(
                createConfig(false, tempDir.toString(), 3, 4000)
        );
        final FileSystemMarkdownRetriever missingDir = new FileSystemMarkdownRetriever(
                createConfig(true, tempDir.resolve("does-not-exist").toString(), 3, 4000)
        );
        try {
            assertTrue(disabled.retrieve("Preise").toCompletableFuture().get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(missingDir.retrieve("Preise").toCompletableFuture().get(5, TimeUnit.SECONDS).isEmpty());
        } finally {
            disabled.shutdown();
            missingDir.shutdown();
        }
    }

    @Test
    void testEnforcesMaxContextCharsBudget() throws Exception {
        final String longBody = "Support ".repeat(120);
        Files.writeString(tempDir.resolve("a.md"), "# Support A\n" + longBody, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("b.md"), "# Support B\n" + longBody, StandardCharsets.UTF_8);

        final FileSystemMarkdownRetriever retriever = new FileSystemMarkdownRetriever(
                createConfig(true, tempDir.toString(), 3, 300)
        );
        try {
            final List<MarkdownSection> results = retriever.retrieve("Support")
                    .toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);

            assertFalse(results.isEmpty());
            final int totalChars = results.stream().mapToInt(s -> s.content().length()).sum();
            assertTrue(totalChars <= 300, "Expected total retrieved chars <= 300, got " + totalChars);
        } finally {
            retriever.shutdown();
        }
    }

    private static VoiceGatewayConfig.KnowledgeConfig createConfig(
            final boolean enabled,
            final String directory,
            final int maxSections,
            final int maxContextChars) {
        return new VoiceGatewayConfig.KnowledgeConfig() {
            @Override public boolean enabled() { return enabled; }
            @Override public Optional<String> directory() { return Optional.ofNullable(directory); }
            @Override public int maxDepth() { return 5; }
            @Override public long maxFileBytes() { return 1_048_576L; }
            @Override public int maxSections() { return maxSections; }
            @Override public int maxSectionChars() { return 1500; }
            @Override public int maxContextChars() { return maxContextChars; }
            @Override public double minScore() { return 1.0; }
        };
    }
}
