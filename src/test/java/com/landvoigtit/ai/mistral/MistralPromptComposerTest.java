package com.landvoigtit.ai.mistral;

import com.landvoigtit.ai.knowledge.MarkdownSection;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MistralPromptComposerTest {

    @Test
    void testComposeWithDefaultBaseAndStaticPrompt() {
        final String prompt = MistralPromptComposer.composeSystemPrompt(
                MistralPromptComposer.DEFAULT_SYSTEM_PROMPT,
                MistralPromptComposer.DEFAULT_STATIC_PROMPT_TEXT
        );

        assertTrue(prompt.contains("Deutsch"));
        assertTrue(prompt.contains("Zusaetzlicher Kontext und Anweisungen:"));
        assertTrue(prompt.contains("Rueckruf"));
    }

    @Test
    void testComposeWithCustomAdditionalStaticString() {
        final String customStatic = "Oeffnungszeiten: Montag bis Freitag von 8 bis 17 Uhr.";
        final String prompt = MistralPromptComposer.composeSystemPrompt(null, customStatic);

        assertTrue(prompt.contains(MistralPromptComposer.DEFAULT_SYSTEM_PROMPT));
        assertTrue(prompt.contains(customStatic));
    }

    @Test
    void testComposeWithBlankAdditionalPromptOmitsSection() {
        final String prompt = MistralPromptComposer.composeSystemPrompt("Basisprompt", "   ");

        assertEquals("Basisprompt", prompt);
        assertFalse(prompt.contains("Zusaetzlicher Kontext"));
    }

    @Test
    void testComposeTurnSystemPromptAppendsRetrievedSections() {
        final List<MarkdownSection> sections = List.of(
                new MarkdownSection("kontakt.md", "Standort > Wien", "Unser Buero liegt am Stephansplatz 1.", 4.5)
        );

        final String turnPrompt = MistralPromptComposer.composeTurnSystemPrompt("Basisprompt", sections);

        assertTrue(turnPrompt.startsWith("Basisprompt"));
        assertTrue(turnPrompt.contains("Relevante Referenzdaten aus Dokumenten"));
        assertTrue(turnPrompt.contains("[Quelle: kontakt.md | Abschnitt: Standort > Wien]"));
        assertTrue(turnPrompt.contains("Stephansplatz 1"));
    }

    @Test
    void testComposeTurnSystemPromptReturnsBaseWhenNoSectionsRetrieved() {
        final String turnPrompt = MistralPromptComposer.composeTurnSystemPrompt("Basisprompt", List.of());

        assertEquals("Basisprompt", turnPrompt);
        assertFalse(turnPrompt.contains("Relevante Referenzdaten"));
    }
}
