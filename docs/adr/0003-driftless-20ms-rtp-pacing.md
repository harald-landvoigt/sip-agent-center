# ADR-0003: Use Dedicated Driftless 20ms RTP Pacing with Comfort Silence and Instant Barge-In Flush

- **Status:** Accepted (amended by [ADR-0009](0009-noise-resilient-barge-in-and-ask-back-recovery.md))
- **Date:** 2026-11-26

## Context and Problem Statement

Cloud AI voice services deliver synthesized audio in irregular bursts (WebSocket deltas), whereas hardware Analog Telephone Adapters like the Grandstream HT-813 expect a steady stream of 160-byte G.711 RTP frames spaced every `20ms` (`ptime=20`). Sending bursts directly overflows the ATA jitter buffer, while naïve `Thread.sleep(20)` loops accumulate OS scheduling drift and cause audible clicks, underruns, or ATA packet-loss timeouts during idle periods. Additionally, when the caller interrupts the AI, queued playback must stop immediately.

## Decision Drivers

- Smooth, jitter-free audio playback on physical hardware ATAs over multi-minute calls.
- Never block the Vert.x reactive event loop.
- Handle NAT/port differences cleanly with hardware ATAs via symmetric RTP.
- Sub-frame responsiveness when a caller interrupts (barge-in).

## Considered Options

1. **Dedicated per-call platform pacer thread using `System.nanoTime()` (`20_000_000 ns`), comfort silence, symmetric RTP latching, and lock-free `ConcurrentLinkedQueue` flush**
2. **Vert.x periodic timer (`vertx.setPeriodic(20, ...)`) on the event loop**
3. **Naïve `Thread.sleep(20)` loop without monotonic wall-clock drift correction**
4. **Send RTP packets immediately as AI audio chunks arrive (unpaced)**

## Decision Outcome

**Chosen option:** "Dedicated per-call platform pacer thread using `System.nanoTime()` (`20_000_000 ns`), comfort silence, symmetric RTP latching, and lock-free `ConcurrentLinkedQueue` flush", because measuring exact monotonic deadlines eliminates cumulative timer drift without blocking Vert.x event loops. When the outbound queue is empty, emitting ITU-T standard silence frames (`0xD5` for PCMA, `0xFF` for PCMU) keeps the ATA jitter buffer and RTP session healthy, and `outboundQueue.clear()` achieves instant barge-in cancellation.

### Consequences

- **Good:** Eliminates cumulative OS timer drift across long calls (with a `>100ms` slip resync guard if the JVM pauses).
- **Good:** Keeps the Vert.x event loop completely non-blocking while providing deterministic `20ms` cadence per call.
- **Good:** Symmetric RTP auto-latching locks onto the ATA's actual source IP/port upon receiving the first inbound packet.
- **Good:** Barge-in (`CallSession` -> `flushOutboundAudio()`) immediately drops queued AI frames within the current `20ms` tick.
- **Bad / Trade-offs:** Allocates one platform thread (`rtp-pacer-<port>`) per concurrent call. This is negligible for the gateway's target concurrency (bounded by the default 100-port RTP pool `10000–10200`), but high-density multi-thousand-call deployments would later benefit from a shared high-resolution scheduler.

## Pros and Cons of the Options

### Option 1: Dedicated `System.nanoTime()` platform pacer thread + comfort silence

- Good, because avoids cumulative drift and isolates timing precision from Vert.x event-loop load.
- Good, because continuous comfort silence prevents ATA silence/packet-loss timeouts.
- Bad, because consumes one platform thread per active call.

### Option 2: Vert.x periodic timer (`vertx.setPeriodic(20, ...)`)

- Good, because uses zero extra threads per call.
- Bad, because millisecond-resolution timers on a shared event loop are vulnerable to jitter and cumulative drift when HTTP/WebSocket handlers run on the same loop.

### Option 3: Naïve `Thread.sleep(20)` loop

- Good, because simplest possible code.
- Bad, because packet encoding/sending time plus OS wakeup overshoot accumulate on every frame, steadily starving the hardware jitter buffer.

### Option 4: Unpaced burst transmission

- Good, because requires no outbound queue or timer.
- Bad, because overflows ATA jitter buffers, garbles speech, and makes clean barge-in impossible once bursts are in flight.

## Links / References

- `src/main/java/com/landvoigtit/rtp/RtpEndpointSession.java`
- `src/main/java/com/landvoigtit/session/CallSession.java`
- `src/main/java/com/landvoigtit/audio/G711Codec.java`
- [AGENTS.md — Section 2 (Telephony & Concurrency Rules)](../../AGENTS.md)
