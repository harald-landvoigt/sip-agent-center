# ADR-0006: Mistral Realtime TTS Wire Protocol (`pcm_f32le`) and Large WebSocket Framing

- **Status:** Accepted
- **Date:** 2026-11-29

## Context and Problem Statement

Live end-to-end validation of `MistralVoicePipeline` against Mistral's production Realtime Speech WebSocket endpoint (`wss://api.mistral.ai/v1/audio/speech/realtime?model=voxtral-mini-tts-3-0`) surfaced three wire-protocol and transport constraints that differed from initial assumptions in [ADR-0004](0004-vad-gated-cascaded-mistral-pipeline.md):

1. **Strict `session.update` and `input_text.append` schemas**: Mistral's Pydantic schema (`extra=forbid`, error code `3051`) rejects `session.model` (already provided via query parameter) and `session.audio_format`, expecting `session.voice_id` and `session.response_format` (`"pcm"`, `"wav"`, `"mp3"`, `"flac"`, `"opus"`). Text appends expect the `"text"` field rather than `"delta"`.
2. **Raw `pcm_f32le` audio encoding**: Selecting `response_format: "pcm"` streams raw **32-bit little-endian IEEE 754 `float32`** mono samples in `[-1.0, 1.0]` at **24 kHz**, whereas Realtime STT (`/v1/audio/transcriptions/realtime`) consumes **16-bit signed little-endian PCM (`pcm_s16le`)** at **16 kHz**. Decoding TTS bytes as `s16le` produces unintelligible noise.
3. **Oversized WebSocket frames on multi-second utterances**: After the first ~2 seconds of speech (`5 × 51 KB` frames), Mistral TTS emits single unfragmented `speech.audio.delta` WebSocket text frames of `92 KB` up to `256 KB` (`~2.0 s` of base64-encoded 24 kHz `float32` PCM). Vert.x's default `WebSocketClientOptions` enforces a `64 KB` (`65536` bytes) `maxFrameSize`, abruptly closing the TTS socket mid-sentence.

## Decision Drivers

- Achieve minimum time-to-first-audio (TTFA) for conversational telephony without introducing third-party audio container/codec libraries (MP3/Opus/FLAC decoders).
- Prevent mid-utterance WebSocket disconnects on multi-sentence LLM responses.
- Minimize high-frequency aliasing artifacts when downsampling 24 kHz TTS audio to 8 kHz G.711 telephony.
- Keep the TTS session resilient across multi-turn calls if the remote socket closes unexpectedly while idle.

## Considered Options

1. **Use `response_format: "pcm"` (`24 kHz pcm_f32le`) with a custom boundary-safe float32 decoder, integer box-averaging decimation (`24 kHz → 8 kHz`), raised Vert.x WebSocket limits (`4 MB` frame / `8 MB` message), and auto-reconnect**
2. **Use `response_format: "wav"` (default) and parse/strip WAV headers per turn**
3. **Use compressed streaming (`mp3` or `opus`) and add a third-party Java decoder dependency**

## Decision Outcome

**Chosen option:** "Use `response_format: "pcm"` (`24 kHz pcm_f32le`) with a custom boundary-safe float32 decoder, integer box-averaging decimation (`24 kHz → 8 kHz`), raised Vert.x WebSocket limits (`4 MB` frame / `8 MB` message), and auto-reconnect", because raw PCM delivers the lowest TTFA with zero external dependencies, matches Mistral's verified WebSocket schema, and handles multi-sentence synthesis reliably.

Specifically:
- `MistralRealtimeTtsSession` sends `session.update` with `voice_id` and `response_format: "pcm"`, sends `input_text.append` using `"text"`, and extracts base64 payloads from both nested (`data.audio_data`) and top-level (`audio_data` / `delta` / `audio`) shapes.
- `PcmCodec.LittleEndianFloat32PcmStreamDecoder` preserves unaligned 4-byte sample boundaries across WebSocket chunks, guards against `NaN` and out-of-range floats via `[-1.0, 1.0]` clamping, and scales to 16-bit signed PCM.
- `PcmResampler` uses box-averaging decimation for integer downsampling factors (such as `24 kHz → 8 kHz`, factor `3`) to suppress >4 kHz aliasing prior to G.711 companding, while retaining linear interpolation for upsampling (`8 kHz → 16 kHz`).
- `MistralVoicePipeline` creates its Vert.x `WebSocketClient` with `maxFrameSize = 4 MB` and `maxMessageSize = 8 MB`.
- `MistralRealtimeTtsSession` clears stale socket references on unexpected close and automatically reconnects when subsequent turns enqueue commands.

### Consequences

- **Good:** Clear, uninterrupted multi-sentence German TTS playback over G.711 with minimal TTFA and zero new Maven dependencies.
- **Good:** `MistralVoicePipelineTest` explicitly enforces both the strict `session.update` schema (rejecting `model`/`audio_format`) and >64 KB (`~128 KB`) WebSocket audio frames, preventing regressions.
- **Good:** `PcmCodec` cleanly separates `LittleEndianPcmStreamDecoder` (`pcm_s16le`) and `LittleEndianFloat32PcmStreamDecoder` (`pcm_f32le`) with full unit coverage (`PcmCodecTest`).
- **Bad / Trade-offs:** Raw 24 kHz `float32` base64 uses higher cloud-to-gateway bandwidth (~128 KB/s) than compressed formats like Opus/MP3, and larger WebSocket frame buffers (`4 MB` / `8 MB`) increase maximum per-frame heap headroom. This is negligible on a LAN gateway at our target concurrency.

## Pros and Cons of the Options

### Option 1: Raw `pcm` (`pcm_f32le`) + custom decoder + `4 MB`/`8 MB` WS limits

- Good, because lowest TTFA and zero external codec dependencies.
- Good, because stateless per-sample framing requires no container header parsing across turns.
- Bad, because higher raw payload bandwidth (~4 bytes/sample before base64) requires raising Vert.x's default `64 KB` WebSocket frame cap.

### Option 2: `response_format: "wav"`

- Good, because self-describing sample rate/bit-depth header on the first chunk.
- Bad, because requires stateful RIFF header stripping on every turn/flush and still risks exceeding Vert.x's `64 KB` default WebSocket frame limit on large chunks.

### Option 3: Compressed `mp3` / `opus` streaming

- Good, because lower WAN bandwidth usage.
- Bad, because higher TTFA due to encoder buffering and requires adding native or third-party Java streaming audio decoder dependencies to `pom.xml`.

## Links / References

- `sip-agent-center/src/main/java/com/landvoigtit/ai/mistral/MistralVoicePipeline.java`
- `sip-agent-center/src/main/java/com/landvoigtit/ai/mistral/MistralRealtimeTtsSession.java`
- `sip-agent-center/src/main/java/com/landvoigtit/audio/PcmCodec.java`
- `sip-agent-center/src/main/java/com/landvoigtit/audio/PcmResampler.java`
- `sip-agent-center/src/test/java/com/landvoigtit/ai/mistral/MistralVoicePipelineTest.java`
- `sip-agent-center/src/test/java/com/landvoigtit/audio/PcmCodecTest.java`
- [ADR-0004: Support Pluggable AI Voice Pipelines with a VAD-Gated Cascaded Mistral Default](0004-vad-gated-cascaded-mistral-pipeline.md)
