# ADR-0004: Support Pluggable AI Voice Pipelines with a VAD-Gated Cascaded Mistral Default

- **Status:** Accepted (amended by [ADR-0008](0008-eu-centric-ai-pipelines-remove-openai.md))
- **Date:** 2026-11-26

## Context and Problem Statement

The gateway must connect live telephony calls to conversational AI backends while supporting offline hardware testing, European/German voice quality, predictable per-minute STT cost, and future provider flexibility. Speech-to-speech APIs (such as OpenAI Realtime) offer native G.711 streaming with minimal transcoding, whereas cascaded pipelines (Realtime STT -> Streaming Chat LLM -> Realtime TTS, such as Mistral Voxtral + Mistral Chat) offer independent control over transcription, prompt/context injection, conversation history, and voice selection.

## Decision Drivers

- Avoid vendor lock-in and enable offline LAN/ATA verification without API keys (`echo` provider).
- Optimize cost by not streaming silence frames to billed realtime STT endpoints.
- Keep perceived response latency low via streaming WebSockets, SSE token-to-TTS piping, and pre-warmed STT connections.
- Support German telephony defaults (`language=de`, preset voice `voice_481`) and clean barge-in cancellation across turns.

## Considered Options

1. **Pluggable `AiVoiceSession` interface with `MistralVoicePipeline` (VAD-gated cascaded STT -> SSE LLM -> TTS) as default, alongside `OpenAiRealtimeVoicePipeline` and `EchoAiVoicePipeline`**
2. **OpenAI Realtime WebSocket API only (native G.711 speech-to-speech)**
3. **Continuous (non-VAD-gated) audio streaming to Mistral Realtime STT**

## Decision Outcome

**Chosen option:** "Pluggable `AiVoiceSession` interface with `MistralVoicePipeline` (VAD-gated cascaded STT -> SSE LLM -> TTS) as default, alongside `OpenAiRealtimeVoicePipeline` and `EchoAiVoicePipeline`", because decoupling `CallSession` behind `AiVoiceSession` and `AiVoicePipelineFactory` lets operators switch providers via configuration (`voice.ai.provider`) while the Mistral cascaded pipeline gives full control over German STT/TTS, system prompting, bounded turn history, and future RAG injection.

In `MistralVoicePipeline`:
- Local RMS `VoiceActivityDetector` gates audio so `SILENCE` frames are dropped (`$0` billed during idle periods).
- A standby STT WebSocket is pre-warmed (`prewarmStandbyStt()`) to eliminate handshake latency when speech starts; audio is batched in `100ms` chunks (`5 x 20ms`), resampled `8kHz -> 16kHz`, and filtered by `min-speech-ms` (`240ms`) to suppress short noise spikes.
- LLM SSE deltas from `MistralChatStreamClient` stream directly into the persistent `MistralRealtimeTtsSession` (`24kHz/16kHz/8kHz` resampled back to `8kHz` telephony PCM).
- An atomic `turnCounter` invalidates in-flight STT/LLM/TTS work immediately on barge-in (`onBargeIn()`).

### Consequences

- **Good:** Zero-cost silence handling on STT; offline loopback (`echo`) works in `%test` and local ATA bring-up.
- **Good:** Clean separation of STT, LLM, and TTS enables independent model upgrades, prompt engineering, and future RAG retrieval before LLM invocation.
- **Good:** `OpenAiRealtimeVoicePipeline` remains available as a zero-transcoding native G.711 alternative via a single property change.
- **Bad / Trade-offs:** Cascaded pipeline introduces PCM resampling (`8kHz <-> 16kHz/24kHz`) and slightly higher end-of-turn latency compared to single-hop speech-to-speech APIs, plus higher orchestration complexity (standby WebSocket lifecycle, turn counters, SSE cancellation).

## Pros and Cons of the Options

### Option 1: Pluggable `AiVoiceSession` with VAD-gated Mistral cascaded default

- Good, because combines provider flexibility, offline testability, German voice control, and zero-cost silence gating.
- Bad, because requires maintaining local VAD tuning (`vad-rms-threshold`, `vad-silence-ms`, `min-speech-ms`) and PCM resampling.

### Option 2: OpenAI Realtime API only

- Good, because lowest latency and native `g711_alaw`/`g711_ulaw` streaming with zero resampling.
- Bad, because locks the gateway to a single vendor/pricing model and makes deterministic pre-LLM prompt/RAG orchestration harder.

### Option 3: Always-on streaming to Mistral Realtime STT

- Good, because avoids any risk of clipping the first milliseconds of speech from local VAD thresholds.
- Bad, because bills continuously for background noise and silence over the entire duration of a phone call.

## Links / References

- `sip-agent-center/src/main/java/com/landvoigtit/ai/AiVoiceSession.java`
- `sip-agent-center/src/main/java/com/landvoigtit/ai/AiVoicePipelineFactory.java`
- `sip-agent-center/src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java`
- `sip-agent-center/src/main/java/com/landvoigtit/ai/OpenAiRealtimeVoicePipeline.java`
- `sip-agent-center/src/main/java/com/landvoigtit/audio/VoiceActivityDetector.java`
- `sip-agent-center/src/main/java/com/landvoigtit/audio/PcmResampler.java`
- [ADR-0005: Isolate Static Prompt Composition as the Seam for Future RAG Integration](0005-static-prompt-seam-for-future-rag.md)
