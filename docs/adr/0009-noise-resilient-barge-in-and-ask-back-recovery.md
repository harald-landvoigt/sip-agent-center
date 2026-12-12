# ADR-0009: Noise-Resilient Barge-In Detection with Candidate Frame Replay and Ask-Back Recovery

- **Status:** Accepted
- **Date:** 2026-12-12
- **Amends:** [ADR-0003](0003-driftless-20ms-rtp-pacing.md), [ADR-0004](0004-vad-gated-cascaded-mistral-pipeline.md)

## Context and Problem Statement

Previously, `CallSession` triggered barge-in whenever the idle `VoiceActivityDetector` transitioned to `SPEECH_STARTED` (`voice.audio.vad-rms-threshold=350.0` for `40ms` / 2 consecutive frames) while AI audio was playing or queued in `RtpEndpointSession`. On physical analog handsets and PSTN lines behind a Grandstream HT-813 ATA, acoustic echo, handset rustling, clicks, or brief background noise regularly exceed `350.0` RMS for `40ms`. This caused frequent false barge-ins that abruptly cut off the assistant mid-sentence, flushed the outbound RTP queue, and — because the noise produced no valid speech (`spokenMs < min-speech-ms` or blank/punctuation-only STT output) — left the caller in awkward dead silence.

## Decision Drivers

- Eliminate false barge-ins from acoustic echo, line pops, coughs, and brief ambient noise without degrading idle listening sensitivity (`350.0` RMS).
- Preserve crisp interruption responsiveness and avoid clipping the caller's first syllables when an intentional barge-in occurs.
- Never leave the caller in awkward silence if a loud non-speech sound still triggers barge-in.
- Avoid talking over callers who genuinely interrupt with a question or correction, and avoid infinite ask-back loops on noisy lines.
- Keep Mistral Chat message history strictly valid (no consecutive `assistant` role messages).

## Considered Options

1. **Dedicated barge-in detector (`barge-in-rms-threshold` + `barge-in-min-speech-ms`) with candidate-frame buffering/replay and conditional ask-back TTS recovery**
2. **Raise the global `voice.audio.vad-rms-threshold` for both idle listening and barge-in**
3. **Always speak a short ask-back prompt immediately on every barge-in detection**
4. **Disable barge-in completely (half-duplex AI playback)**

## Decision Outcome

**Chosen option:** "Dedicated barge-in detector (`barge-in-rms-threshold` + `barge-in-min-speech-ms`) with candidate-frame buffering/replay and conditional ask-back TTS recovery", because separating playback-time barge-in thresholds from idle VAD stops echo and short spikes from cutting off the assistant while keeping soft caller speech easy to pick up when the line is idle.

Specifically:
- **Less sensitive playback-time detection (`VoiceActivityDetector.processBargeInFrame`)**: While AI playback is active (`isAiSpeaking || rtpSession.getQueuedFrameCount() > 0`), inbound frames are evaluated against `voice.audio.barge-in-rms-threshold` (default `1200.0`) and `voice.audio.barge-in-min-speech-ms` (default `300` ms = 15 frames at `20ms` ptime), tolerating a single `20ms` consonant dip while resetting after `40ms` (2 frames) below threshold. Unconfirmed echo/noise during playback is dropped and never forwarded to STT.
- **Zero-clipping candidate replay (`CallSession`)**: Candidate frames accumulated during the confirmation window are buffered and replayed to `AiVoiceSession.onCallerAudio(...)` starting from `SPEECH_STARTED` immediately after `flushOutboundAudio()` and `onBargeIn()`, transitioning normal VAD directly into `SPEECH_ACTIVE`.
- **Smart ask-back fallback (`MistralVoicePipeline`)**: If the barge-in utterance yields valid spoken content from STT, the pipeline answers normally without talking over the caller. If it produces no valid speech (shorter than `min-speech-ms`, blank/punctuation-only transcript, or STT failure), the pipeline speaks `voice.ai.barge-in-prompt-message` (default `"Entschuldigung, wollten Sie etwas sagen?"`, blank disables) via TTS and logs a `barge_in_prompt` JSONL event. Consecutive unanswered ask-backs are capped at `1` (reset on the next valid caller transcript) to prevent noise loops, and the prompt is omitted from `conversationHistory` to preserve strict `user`/`assistant` role alternation for Mistral Chat.

### Consequences

- **Good:** Acoustic echo, handset clicks, and brief background sounds no longer interrupt the assistant or trigger unnecessary STT sessions.
- **Good:** Genuine caller interruptions still flush queued RTP playback immediately upon confirmation and retain the initial `300ms` of audio for accurate STT transcription.
- **Good:** Loud random noise that still triggers barge-in recovers gracefully with a polite spoken ask-back instead of dead silence.
- **Good:** All thresholds and the ask-back prompt remain runtime-configurable via `application.properties` and `VOICE_*` environment variables.
- **Bad / Trade-offs:** Intentional barge-in now incurs a configurable confirmation delay (default `300ms` of sustained speech) before outbound RTP playback stops, compared to `40ms` previously.
- **Bad / Trade-offs:** Adds stateful candidate-frame buffering in `CallSession` and barge-in utterance tracking in `MistralVoicePipeline`.

## Pros and Cons of the Options

### Option 1: Dedicated barge-in thresholds + candidate replay + conditional ask-back

- Good, because tunes playback interruption independently from idle VAD sensitivity.
- Good, because does not clip intentional interruptions and never talks over callers who continue speaking.
- Good, because eliminates awkward dead silence after noise-triggered interruptions.
- Bad, because introduces `~300ms` confirmation latency before playback cuts off.

### Option 2: Raise global `vad-rms-threshold`

- Good, because requires no extra state machine.
- Bad, because forces callers to speak loudly even when the assistant is silent, dropping soft speech and trailing syllables.

### Option 3: Always ask back immediately on barge-in

- Good, because provides instant verbal acknowledgement on noise spikes.
- Bad, because talks over callers who interrupt with a full sentence and risks re-triggering barge-in during the ask-back phrase itself.

### Option 4: Disable barge-in (half-duplex)

- Good, because completely eliminates false interruptions.
- Bad, because forces callers to wait until long answers finish before they can steer or correct the agent.

## Links / References

- `src/main/java/com/landvoigtit/audio/VoiceActivityDetector.java`
- `src/main/java/com/landvoigtit/session/CallSession.java`
- `src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java`
- `src/main/java/com/landvoigtit/session/ConversationSessionLogger.java`
- `src/main/java/com/landvoigtit/config/VoiceGatewayConfig.java`
- [ADR-0003: Use Dedicated Driftless 20ms RTP Pacing with Comfort Silence and Instant Barge-In Flush](0003-driftless-20ms-rtp-pacing.md)
- [ADR-0004: Support Pluggable AI Voice Pipelines with a VAD-Gated Cascaded Mistral Default](0004-vad-gated-cascaded-mistral-pipeline.md)
