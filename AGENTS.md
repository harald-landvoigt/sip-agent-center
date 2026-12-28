# AGENTS.md — Development Guidelines & Java Ruleset

This document defines the architectural principles, code standards, and Java best practices for all autonomous AI agents and human developers contributing to the `sip-agent-center` project.

---

## 1. Java Best Practice Ruleset

All Java code in this repository must strictly adhere to the following rules:

### 1.1 Mandatory `final` on Parameters and Local Variables
- **Method & Constructor Parameters**: Every parameter that is not reassigned inside the method **must** be declared `final`.
  ```java
  // Correct:
  public void onCallerAudio(final byte[] g711Frame, final short[] pcm16Frame, final VadState vadState) { ... }

  // Avoid:
  public void onCallerAudio(byte[] g711Frame, short[] pcm16Frame, VadState vadState) { ... }
  ```
- **Local Variables**: Any local variable that is initialized and never reassigned **must** be declared `final`.
  ```java
  // Correct:
  final int port = config.sip().port();
  final SipMessage response = SipParser.createResponse(request, 200, "OK", localTag);

  // Avoid:
  int port = config.sip().port();
  SipMessage response = SipParser.createResponse(request, 200, "OK", localTag);
  ```
- **Fields**: Mark all class fields as `final` unless they are explicitly stateful and mutated across the instance lifecycle (e.g., volatile reference pointers or counters).

### 1.2 Keep Methods Short and Complexity Low
- **Short Methods**: Keep methods concise and focused on a single responsibility (Single Responsibility Principle). Methods should ideally not exceed 25–30 lines.
- **Low Cyclomatic Complexity**:
  - Avoid deep nesting (maximum 2–3 levels of indentation).
  - Use **guard clauses** and **early returns** to handle edge cases, error conditions, and preconditions upfront.
  ```java
  // Correct (Guard clause / early return):
  if (!active.get() || g711Audio == null || g711Audio.length == 0) {
      return;
  }
  // Process audio...
  ```
- **Decomposition**: Extract complex parsing, validation, or transformation logic into descriptive private helper methods.
- **Pattern Matching & Switch Expressions**: Prefer Java 21 enhanced `switch` expressions and pattern matching over cascading `if-else if-else` trees:
  ```java
  return switch (provider) {
      case "mistral" -> new MistralVoicePipeline(vertx, config, knowledgeRetriever, sessionLog);
      case "echo" -> new EchoAiVoicePipeline();
      default -> new EchoAiVoicePipeline();
  };
  ```

### 1.3 Immutability and Modern Java 21 Idioms
- **Records**: Use Java `record` types for data transfer objects (DTOs), value objects, and internal carrier structs (e.g., `SdpOffer`, `CallSummary`).
- **Immutable Collections**: Use `List.of()`, `Set.of()`, `Map.of()`, or `Collections.unmodifiableList()` for static or returned collections.
- **Resource Management**: Always use `try-with-resources` for sockets, streams, and instances implementing `AutoCloseable`.
- **Text Blocks**: Use multiline text blocks `"""` for SIP payloads, SDP templates, and JSON fixtures in tests.

---

## 2. Telephony & Concurrency Rules

### 2.1 Reactive & Non-Blocking Vert.x Core
- SIP signaling (`SipUdpServer`) and RTP media transmission (`RtpEndpointSession`) rely on Vert.x reactive `DatagramSocket`.
- **Never block the Vert.x event loop**: Heavy computations or sleep operations must run on dedicated platform/virtual threads or worker pools.

### 2.2 Strict 20ms Driftless Frame Pacing
- Outbound RTP packet transmission requires high-precision pacing using `System.nanoTime()` (`20_000_000 ns` per frame).
- Never use `Thread.sleep(20)` alone without measuring elapsed wall-clock nanoseconds; timer drift causes packet jitter and buffer underruns in hardware ATAs.

### 2.3 Noise-Resilient Barge-In & State Synchronization
- While AI audio is playing or queued in RTP, evaluate inbound frames with `VoiceActivityDetector.processBargeInFrame(...)` (`voice.audio.barge-in-rms-threshold`, `voice.audio.barge-in-min-speech-ms`) when `voice.audio.barge-in-enabled=true`, dropping unconfirmed echo/noise without forwarding it to STT (or dropping all inbound playback-time frames when `voice.audio.barge-in-enabled=false`).
- Upon `VoiceActivityDetector.BargeInStatus.CONFIRMED`, immediately flush the outbound RTP queue (`flushOutboundAudio()`), notify the upstream AI pipeline (`onBargeIn()`), and replay the buffered candidate frames starting with `SPEECH_STARTED` so intentional interruptions are not clipped (see [ADR-0009](docs/adr/0009-noise-resilient-barge-in-and-ask-back-recovery.md)).

---

## 3. Architecture Decision Records (ADRs)

Significant architectural decisions are recorded as immutable Markdown files in `docs/adr/` using the MADR minimal template (`docs/adr/template.md`) and indexed in `docs/adr/README.md`.

### 3.1 Mandatory ADR Practices
- **Consult before changing**: Before proposing structural changes (protocols, concurrency/pacing, AI pipelines, prompt/RAG boundaries, or external dependencies), read the relevant ADRs in `docs/adr/`.
- **Record new decisions**: Create a new sequential ADR (`docs/adr/NNNN-short-kebab-case-title.md`) whenever introducing a new external dependency, changing SIP/RTP/concurrency architecture, adding an AI provider, or modifying core abstractions.
- **Supersede, never rewrite**: Accepted ADRs are append-only historical records. To change a past decision, create a new ADR with `Supersedes: ADR-XXXX`, mark the old ADR's status as `Superseded by ADR-NNNN`, and update `docs/adr/README.md`.

---

## 4. Verification & Testing

Before completing any task, ensure:
1. All unit tests pass: `./mvnw test`
2. End-to-end integration test passes: `SipCallFlowIntegrationTest`
3. Code compiles cleanly with zero warnings or errors.
