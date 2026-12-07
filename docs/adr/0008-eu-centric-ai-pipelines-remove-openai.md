# ADR-0008: Focus on EU-Centric AI Providers and Remove OpenAI Realtime Pipeline

- **Status:** Accepted
- **Date:** 2026-12-07
- **Amends:** [ADR-0004](0004-vad-gated-cascaded-mistral-pipeline.md)

## Context and Problem Statement

[ADR-0004](0004-vad-gated-cascaded-mistral-pipeline.md) established a pluggable `AiVoiceSession` abstraction with `MistralVoicePipeline` as the default production provider alongside `OpenAiRealtimeVoicePipeline` and `EchoAiVoicePipeline`. Since then, core gateway capabilities — on-demand per-turn Markdown RAG ([ADR-0007](0007-on-demand-markdown-section-retrieval.md)), per-call JSONL conversation/RAG session logging, and German telephony prompt composition — have been built around the cascaded Mistral pipeline, leaving `OpenAiRealtimeVoicePipeline` unintegrated and untested. Because `sip-agent-center` is intended to be an EU-centric telephony gateway, maintaining a non-EU OpenAI Realtime integration adds dead configuration surface (`voice.ai.ws-url`, `voice.ai.model`) and maintenance overhead without strategic value.

## Decision Drivers

- Align production AI integrations with an EU-centric telephony architecture (Mistral AI as primary cloud provider).
- Eliminate unmaintained, untested provider code that lacks feature parity (Markdown RAG and JSONL session logging).
- Keep the pluggable `AiVoiceSession` / `AiVoicePipelineFactory` seam intact for `echo` loopback testing and potential future EU or self-hosted providers.
- Simplify `VoiceGatewayConfig.AiConfig` by removing OpenAI-only properties.

## Considered Options

1. **Remove `OpenAiRealtimeVoicePipeline` and OpenAI-only config properties while keeping the `AiVoiceSession` seam (`mistral` + `echo`)**
2. **Keep `OpenAiRealtimeVoicePipeline` and retrofit Markdown RAG and session logging onto the OpenAI Realtime protocol**
3. **Remove `AiVoicePipelineFactory` altogether and hardcode `MistralVoicePipeline`**

## Decision Outcome

**Chosen option:** "Remove `OpenAiRealtimeVoicePipeline` and OpenAI-only config properties while keeping the `AiVoiceSession` seam (`mistral` + `echo`)", because it achieves EU-centric focus and removes unmaintained code and dead configuration (`voice.ai.ws-url`, `voice.ai.model`) while preserving offline ATA verification (`echo`) and clean extensibility for future EU or local providers.

### Consequences

- **Good:** Single production AI pipeline (`MistralVoicePipeline`) with full feature parity across STT, Markdown RAG, LLM, TTS, and JSONL session logging.
- **Good:** Smaller, cleaner configuration surface in `VoiceGatewayConfig` (`voice.ai.api-key` remains as an optional fallback for `voice.ai.mistral.api-key`).
- **Good:** `AiVoiceSession` and `AiVoicePipelineFactory` remain intact for `echo` and future EU/self-hosted voice backends.
- **Bad / Trade-offs:** Operators who previously configured `voice.ai.provider=openai-realtime` or `openai` will fall back to the `echo` pipeline with a warning log until switched to `mistral`.

## Pros and Cons of the Options

### Option 1: Remove `OpenAiRealtimeVoicePipeline` while keeping `AiVoiceSession`

- Good, because removes dead/divergent code immediately and aligns the repository with its EU-centric scope.
- Bad, because drops the built-in native G.711 speech-to-speech OpenAI option.

### Option 2: Retain and retrofit OpenAI Realtime with RAG and session logging

- Good, because preserves multi-vendor parity across both Mistral and OpenAI.
- Bad, because adds protocol complexity (Realtime tool calling or transcription-gated turns) for a non-EU provider outside the project's target direction.

### Option 3: Hardcode `MistralVoicePipeline` and remove the factory seam

- Good, because slightly fewer classes.
- Bad, because breaks `%test` and offline Grandstream HT-813 LAN testing via `EchoAiVoicePipeline`, and makes adding future EU/self-hosted pipelines harder.

## Links / References

- `src/main/java/com/landvoigtit/ai/AiVoiceSession.java`
- `src/main/java/com/landvoigtit/ai/AiVoicePipelineFactory.java`
- `src/main/java/com/landvoigtit/config/VoiceGatewayConfig.java`
- [ADR-0004: Support Pluggable AI Voice Pipelines with a VAD-Gated Cascaded Mistral Default](0004-vad-gated-cascaded-mistral-pipeline.md)
- [ADR-0007: On-Demand Per-Turn Markdown Section Retrieval from External Filesystem](0007-on-demand-markdown-section-retrieval.md)
