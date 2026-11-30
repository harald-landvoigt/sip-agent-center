package com.landvoigtit.ai.knowledge;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Asynchronous per-turn knowledge retriever seam.
 * Implementations must never block the Vert.x event loop.
 */
public interface KnowledgeRetriever {

    /**
     * Retrieves relevant Markdown sections for the given caller utterance.
     */
    CompletionStage<List<MarkdownSection>> retrieve(String query);

    /**
     * Returns a no-op retriever that always completes with an empty list.
     */
    static KnowledgeRetriever noop() {
        return query -> CompletableFuture.completedFuture(List.of());
    }
}
