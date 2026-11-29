package com.landvoigtit.ai.mistral;

/**
 * Immutable chat turn representation for Mistral Chat Completions API.
 */
public record ChatMessage(String role, String content) {

    public static ChatMessage system(final String content) {
        return new ChatMessage("system", content);
    }

    public static ChatMessage user(final String content) {
        return new ChatMessage("user", content);
    }

    public static ChatMessage assistant(final String content) {
        return new ChatMessage("assistant", content);
    }
}
