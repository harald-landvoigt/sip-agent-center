package com.landvoigtit.ai.mistral;

import com.landvoigtit.config.VoiceGatewayConfig;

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
}
