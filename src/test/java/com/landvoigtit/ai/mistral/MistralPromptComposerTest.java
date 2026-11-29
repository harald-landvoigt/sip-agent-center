package com.landvoigtit.ai.mistral;

import org.junit.jupiter.api.Test;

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

        assertTrue(prompt.equals("Basisprompt"));
        assertFalse(prompt.contains("Zusaetzlicher Kontext"));
    }
}
