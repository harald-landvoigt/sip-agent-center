# ADR-0007: On-Demand Per-Turn Markdown Section Retrieval from External Filesystem

- **Status:** Accepted
- **Date:** 2026-11-30

## Context and Problem Statement

[ADR-0005](0005-static-prompt-seam-for-future-rag.md) introduced `MistralPromptComposer` with a static `additional-prompt` string as Step 1 toward Retrieval-Augmented Generation (RAG). As domain knowledge grows into multiple Markdown (`.md`) documents managed on the external filesystem, injecting every document statically into every LLM request bloats prompt size, degrades time-to-first-token (TTFT) latency, and requires restarts or cache invalidation whenever files change. The gateway needs per-turn retrieval of only the relevant Markdown sections without preloading all `.md` files into memory and without blocking the Vert.x event loop.

## Decision Drivers

- Do **not** preload all `.md` files into memory at startup; keep memory usage bounded (`O(topK)` sections per turn).
- Source `.md` files directly from a configurable external filesystem directory so edits take effect immediately on the next spoken turn.
- Never block the Vert.x event loop during filesystem I/O (`AGENTS.md` §2.1) and cancel stale retrievals cleanly on caller barge-in.
- Avoid introducing external infrastructure (vector databases, embedding services) until corpus scale justifies them.
- Preserve spoken-telephony formatting rules so TTS never reads Markdown syntax aloud.

## Considered Options

1. **On-demand streaming filesystem section retrieval per turn (`FileSystemMarkdownRetriever` on a virtual-thread executor behind a `KnowledgeRetriever` interface)**
2. **Eager startup preload of all `.md` files into an in-memory cache with manual reload**
3. **Full vector-embedding RAG stack (embedding API + vector database)**

## Decision Outcome

**Chosen option:** "On-demand streaming filesystem section retrieval per turn (`FileSystemMarkdownRetriever` on a virtual-thread executor behind a `KnowledgeRetriever` interface)", because it satisfies zero preloading and immediate external filesystem freshness while keeping latency low, memory usage flat, and external dependencies at zero.

On each caller turn in `MistralVoicePipeline.onTranscriptReady(...)`:
- `KnowledgeRetriever.retrieve(cleanTranscript)` runs asynchronously on a virtual-thread executor, walking the configured external directory (`Files.walk`, bounded depth, `*.md` only, skipping hidden files and symlinks), streaming each file line-by-line, splitting sections on Markdown headings (`#`..`######`), and scoring each section with German-friendly normalization and heading-boosted term matching (`MarkdownSectionScorer`).
- Only the top `K` sections exceeding `min-score` within `max-context-chars` are retained.
- If the caller barges in or hangs up during retrieval, `isCurrentTurn(turnId)` discards the result before invoking the LLM.
- Retrieved sections are injected transiently into the per-turn system prompt via `MistralPromptComposer.composeTurnSystemPrompt(...)` and are **not** stored in `conversationHistory`.

### Consequences

- **Good:** Zero `.md` file contents held in memory between turns; external file edits apply immediately on the next turn.
- **Good:** Zero external dependencies and zero event-loop blocking.
- **Good:** Clean `KnowledgeRetriever` interface allows swapping in an indexed or vector-embedding backend in a future ADR without modifying `MistralVoicePipeline`.
- **Good:** Greetings and small-talk turns below `min-score` inject zero extra tokens into the LLM request.
- **Bad / Trade-offs:** Each spoken turn performs a bounded filesystem scan; for very large corpora (thousands of files / tens of MB), a future ADR will need an inverted or vector index behind `KnowledgeRetriever`.
- **Bad / Trade-offs:** Lexical scoring does not capture pure semantic synonyms without shared roots/keywords.

## Pros and Cons of the Options

### Option 1: On-demand streaming filesystem section retrieval

- Good, because zero preloading, always reflects current disk state, trivial operations, and bounded `O(topK)` memory.
- Bad, because scan time grows linearly with total `.md` bytes on disk.

### Option 2: Eager startup preload into memory

- Good, because sub-millisecond in-memory lookup with zero disk I/O per turn.
- Bad, because violates the non-preloading requirement, holds full corpus in heap, and requires reload triggers or file watchers for updates.

### Option 3: Full vector-embedding RAG stack

- Good, because handles semantic synonyms and large multi-gigabyte corpora.
- Bad, because adds external services, embedding latency/cost per turn, and ingestion pipeline complexity prematurely.

## Links / References

- `src/main/java/com/landvoigtit/ai/knowledge/KnowledgeRetriever.java`
- `src/main/java/com/landvoigtit/ai/knowledge/FileSystemMarkdownRetriever.java`
- `src/main/java/com/landvoigtit/ai/knowledge/MarkdownSectionScorer.java`
- `src/main/java/com/landvoigtit/ai/knowledge/MarkdownSection.java`
- `src/main/java/com/landvoigtit/ai/mistral/MistralPromptComposer.java`
- `src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java`
- `src/main/java/com/landvoigtit/session/ConversationSessionLogger.java`
- `src/main/resources/application.properties` (`voice.ai.knowledge.*`, `voice.session-log.*`)
- [ADR-0005: Isolate Static Prompt Composition as the Seam for Future RAG Integration](0005-static-prompt-seam-for-future-rag.md)
