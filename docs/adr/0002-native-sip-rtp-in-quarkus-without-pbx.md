# ADR-0002: Terminate SIP and RTP Natively in Quarkus Without an External PBX

- **Status:** Accepted
- **Date:** 2026-11-26

## Context and Problem Statement

Connecting a physical Grandstream HT-813 Analog Telephone Adapter (FXS/FXO) to real-time AI voice agents requires terminating SIP signaling (UDP port `5060`) and bidirectional G.711 RTP media streams (dynamic UDP ports `10000–10200`). We need to decide whether to deploy an external PBX (e.g., Asterisk or FreePBX), embed a heavy third-party Java SIP stack (e.g., JAIN-SIP), or implement a focused, zero-dependency RFC 3261 / RFC 3550 engine natively on Quarkus and Vert.x.

## Decision Drivers

- Minimal end-to-end audio latency between the analog handset/PSTN line and cloud AI pipelines.
- Single-process deployment with low operational complexity (no separate PBX container, dialplan config, or AGI/ARI bridge).
- Non-blocking reactive I/O compatible with Quarkus 3 / Java 21 (and potential GraalVM native compilation).
- Tight control over SDP codec negotiation (G.711 PCMA/PCMU, `ptime=20`), symmetric RTP latching, and barge-in media flushing.

## Considered Options

1. **Zero-dependency native SIP/RTP engine on Vert.x `DatagramSocket` inside Quarkus**
2. **External PBX (Asterisk / FreePBX) bridged via ARI / AudioSocket / ExternalMedia**
3. **Third-party Java SIP stack (e.g., JAIN-SIP / Mobicents)**

## Decision Outcome

**Chosen option:** "Zero-dependency native SIP/RTP engine on Vert.x `DatagramSocket` inside Quarkus", because the gateway operates on a trusted LAN directly against a Grandstream HT-813 and only needs a well-defined subset of RFC 3261 (`REGISTER`, `OPTIONS`, `INVITE`, `ACK`, `BYE`, `CANCEL`) and RFC 3550 RTP. Implementing it directly avoids extra network hops, external PBX maintenance, and legacy Java SIP library impedance mismatches.

### Consequences

- **Good:** Single Quarkus artifact (`quarkus-run.jar`) owns the entire call lifecycle, UDP sockets, DSP, and AI streaming with zero extra hops.
- **Good:** Direct, deterministic access to raw G.711 frames and outbound queues enables instant barge-in and straightforward integration testing (`SipCallFlowIntegrationTest`).
- **Bad / Trade-offs:** Only the implemented SIP/SDP subset is supported (UDP transport, G.711 PCMA/PCMU, no SIP TLS/SRTP, no Digest auth, no SIP REFER/transfer, no ICE/STUN). Supporting untrusted WAN SIP trunks or broader PBX features later will require extending the parser/state machine or revisiting this decision.

## Pros and Cons of the Options

### Option 1: Native SIP/RTP on Vert.x `DatagramSocket` in Quarkus

- Good, because zero external infrastructure or telephony library dependencies (`pom.xml` relies only on Quarkus + Vert.x).
- Good, because clean Java 21 code with full control over non-blocking I/O and unit/integration testing.
- Bad, because the project owns RFC compliance for any additional SIP methods, retransmissions, or security features needed in the future.

### Option 2: External PBX (Asterisk / FreePBX) + Bridge

- Good, because battle-tested SIP/RTP/NAT/codec/routing capabilities out of the box.
- Bad, because introduces a second stateful service, dialplan configuration, and an extra media bridge hop between the ATA and Quarkus.

### Option 3: Third-party Java SIP stack (JAIN-SIP)

- Good, because implements full RFC 3261 transaction/dialog state machines.
- Bad, because heavy legacy API, poor ergonomics with reactive Vert.x/Quarkus and GraalVM native image, and still requires building the RTP/DSP pipeline separately.

## Links / References

- `sip-agent-center/src/main/java/com/landvoigtit/sip/SipUdpServer.java`
- `sip-agent-center/src/main/java/com/landvoigtit/sip/SipParser.java`
- `sip-agent-center/src/main/java/com/landvoigtit/sip/SdpNegotiator.java`
- `sip-agent-center/src/main/java/com/landvoigtit/rtp/RtpPacket.java`
- `sip-agent-center/src/main/java/com/landvoigtit/rtp/RtpPortPool.java`
- [ARCHITECTURE.md](../../ARCHITECTURE.md)
