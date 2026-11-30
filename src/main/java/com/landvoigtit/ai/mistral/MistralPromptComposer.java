package com.landvoigtit.ai.mistral;

import com.landvoigtit.ai.knowledge.MarkdownSection;
import com.landvoigtit.config.VoiceGatewayConfig;

import java.util.List;

/**
 * Composes the system prompt for the Mistral voice assistant.
 * Step 1 combines telephony voice instructions with a static additional prompt string,
 * forming a clean extension seam for future RAG context injection.
 */
public final class MistralPromptComposer {

    public static final String DEFAULT_SYSTEM_PROMPT = """
            Du bist ein freundlicher, kompetenter KI-Telefonassistent.
            Antworte immer auf Deutsch, es sei denn, der Anrufer spricht eindeutig eine andere Sprache.
            Halte deine Antworten kurz, klar und natuerlich gesprochen wie in einem echten Telefonat.
            Verwende ausschliesslich reinen Fliesstext ohne Markdown, ohne Aufzaehlungszeichen, ohne Sternchen und ohne Emojis.""";

    public static final String DEFAULT_STATIC_PROMPT_TEXT = """
            Du beantwortest eingehende Anrufe fuer den telefonischen Assistenten-Service.
            Wenn eine Information nicht bekannt ist, sage dies ehrlich und biete an, eine Nachricht fuer einen Rueckruf aufzunehmen.
            Nenne bei Bedarf kurze, leicht merkbare Informationen und frage hoechstens eine Rueckfrage pro Antwort.""";

    private MistralPromptComposer() {}

    /**
     * Builds the combined system prompt from base telephony instructions
     * and the static additional prompt string.
     */
    public static String composeSystemPrompt(final VoiceGatewayConfig.AiConfig aiConfig) {
        final String basePrompt = aiConfig.systemPrompt()
                .filter(s -> !s.isBlank())
                .orElse(DEFAULT_SYSTEM_PROMPT);

        final String additionalPrompt = aiConfig.mistral().additionalPrompt()
                .filter(s -> !s.isBlank())
                .orElse(DEFAULT_STATIC_PROMPT_TEXT);

        return composeSystemPrompt(basePrompt, additionalPrompt);
    }

    /**
     * Combines an explicit base prompt and additional static prompt text.
     */
    public static String composeSystemPrompt(final String basePrompt, final String additionalPrompt) {
        final String safeBase = (basePrompt == null || basePrompt.isBlank())
                ? DEFAULT_SYSTEM_PROMPT
                : basePrompt.trim();

        if (additionalPrompt == null || additionalPrompt.isBlank()) {
            return safeBase;
        }

        return safeBase + "\n\nZusaetzlicher Kontext und Anweisungen:\n" + additionalPrompt.trim();
    }

    /**
     * Composes the per-turn system prompt by transiently appending retrieved Markdown sections.
     * Retrieved sections are never persisted in conversation history.
     */
    public static String composeTurnSystemPrompt(
            final String baseSystemPrompt,
            final List<MarkdownSection> retrievedSections) {
        final String safeBase = (baseSystemPrompt == null || baseSystemPrompt.isBlank())
                ? DEFAULT_SYSTEM_PROMPT
                : baseSystemPrompt.trim();

        if (retrievedSections == null || retrievedSections.isEmpty()) {
            return safeBase;
        }

        final StringBuilder prompt = new StringBuilder(safeBase);
        prompt.append("\n\nRelevante Referenzdaten aus Dokumenten ")
                .append("(nur als Faktenbasis fuer diese Anfrage verwenden; ")
                .append("antworte weiterhin ausschliesslich in kurzem, gesprochenem Fliesstext ohne Markdown):");

        for (final MarkdownSection section : retrievedSections) {
            if (section == null || section.content() == null || section.content().isBlank()) {
                continue;
            }
            prompt.append("\n\n[Quelle: ")
                    .append(section.sourceFile())
                    .append(" | Abschnitt: ")
                    .append(section.headingPath())
                    .append("]\n")
                    .append(section.content().trim());
        }
        return prompt.toString();
    }
}
