package com.landvoigtit.ai.knowledge;

/**
 * Immutable retrieved Markdown section scored for a single caller turn.
 */
public record MarkdownSection(
        String sourceFile,
        String headingPath,
        String content,
        double score) {
}
