# ADR-0005: Isolate Static Prompt Composition as the Seam for Future RAG Integration

- **Status:** Accepted
- **Date:** 2026-11-26

## Context and Problem Statement

The Mistral voice assistant needs domain-specific instructions and reference knowledge (e.g., business hours, service scope, callback instructions) in addition to spoken-telephony formatting rules (short German answers, plain prose without Markdown or emojis). While full Retrieval-Augmented Generation (RAG) is planned as a future evolution, introducing a vector database, embedding pipeline, and retrieval latency tuning upfront would delay core telephony delivery.

## Decision Drivers

- Deliver domain-aware voice responses immediately using configuration-only static context.
- Enforce spoken-telephony style rules consistently so TTS never reads Markdown, bullet points, or emojis aloud.
- Keep `MistralVoicePipeline` decoupled from how domain context is sourced, so dynamic per-turn RAG retrieval can replace or augment static context later with minimal refactoring.
- Keep prompt construction pure, deterministic, and easily unit-testable.

## Considered Options

1. **Dedicated `MistralPromptComposer` combining a base spoken-telephony system prompt with a configurable static `additional-prompt` string (Step 1 seam for future RAG)**
2. **Introduce a full RAG stack (embeddings + vector store + retrieval client) immediately**
3. **Inline raw prompt strings directly inside `MistralVoicePipeline`**

## Decision Outcome

**Chosen option:** "Dedicated `MistralPromptComposer` combining a base spoken-telephony system prompt with a configurable static `additional-prompt` string (Step 1 seam for future RAG)", because it satisfies immediate domain-context needs with zero infrastructure overhead while isolating prompt assembly in a single, unit-tested boundary (`MistralPromptComposer` / `MistralPromptComposerTest`).

### Consequences

- **Good:** Zero external dependencies (no vector DB or embedding API) for the initial release, and zero retrieval latency added per turn.
- **Good:** Clean extension point: a future RAG ADR can evolve `MistralPromptComposer` (or introduce a `ContextRetriever` behind it) to inject per-utterance retrieved snippets using the caller's transcript in `buildChatRequestMessages(...)` without altering STT/TTS/RTP code.
- **Good:** Safe defaults (`DEFAULT_SYSTEM_PROMPT`, `DEFAULT_STATIC_PROMPT_TEXT`) guarantee telephony-appropriate German output even when properties are left blank.
- **Bad / Trade-offs:** Static context is fixed at call start (`start(callSession)`) and bounded by practical system-prompt length; dynamic or large knowledge bases cannot be queried until RAG is introduced in a subsequent ADR.

## Pros and Cons of the Options

### Option 1: Dedicated `MistralPromptComposer` with static `additional-prompt` seam

- Good, because simple, fast, configuration-driven, and trivial to unit-test.
- Good, because cleanly isolates prompt assembly for future RAG evolution.
- Bad, because limited to static context that fits comfortably inside the system prompt.

### Option 2: Full RAG stack upfront

- Good, because supports large, dynamically updated knowledge bases from day one.
- Bad, because premature operational complexity (ingestion, chunking, embeddings, vector storage, retrieval latency budgets) before core telephony behavior is stabilized.

### Option 3: Inline prompt assembly inside `MistralVoicePipeline`

- Good, because one fewer class initially.
- Bad, because couples prompt policy to real-time WebSocket/SSE orchestration and makes adding RAG noisier later.

## Links / References

- `sip-agent-center/src/main/java/com/landvoigtit/ai/mistral/MistralPromptComposer.java`
- `sip-agent-center/src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java`
- `sip-agent-center/src/test/java/com/landvoigtit/ai/mistral/MistralPromptComposerTest.java`
- `sip-agent-center/src/main/resources/application.properties` (`voice.ai.system-prompt`, `voice.ai.mistral.additional-prompt`)
- [ADR-0004: Support Pluggable AI Voice Pipelines with a VAD-Gated Cascaded Mistral Default](0004-vad-gated-cascaded-mistral-pipeline.md)
