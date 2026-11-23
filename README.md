# sip-agent-center

Native Quarkus Voice Gateway connecting Grandstream HT-813 (FXS/FXO) directly to AI Voice Agents.

For the high-level architecture, diagrams, and Grandstream HT-813 configuration guide, see [../ARCHITECTURE.md](../ARCHITECTURE.md) and the root [../README.md](../README.md).

## Quick Commands

### Run in Dev Mode
```bash
./mvnw quarkus:dev
```
- Dev UI: <http://localhost:8080/q/dev/>
- Health status: <http://localhost:8080/q/health/ready>
- Live call telemetry: <http://localhost:8080/api/calls/status>

### Run Unit and Integration Tests
```bash
./mvnw test
```

### Build Runnable JAR
```bash
./mvnw package
java -jar target/quarkus-app/quarkus-run.jar
```

### Build Native Binary (GraalVM)
```bash
./mvnw package -Dnative -Dquarkus.native.container-build=true
./target/sip-agent-center-1.0.0-SNAPSHOT-runner
```

## Implemented Packages

- `com.landvoigtit.config`: Type-safe MicroProfile ConfigMapping (`VoiceGatewayConfig`).
- `com.landvoigtit.sip`: Zero-dependency RFC 3261 SIP controller (`SipUdpServer`, `SipParser`, `SdpNegotiator`).
- `com.landvoigtit.rtp`: Real-time media engine (`RtpEndpointSession`, `RtpPortPool`, `RtpPacket`) with 20ms driftless pacing.
- `com.landvoigtit.audio`: G.711 PCMA/PCMU transcoders, linear resamplers, and Voice Activity Detection (VAD).
- `com.landvoigtit.session`: Call session coordinator and audio router (`CallSessionManager`, `CallSession`).
- `com.landvoigtit.ai`: Pluggable AI Voice Pipeline (`EchoAiVoicePipeline`, `OpenAiRealtimeVoicePipeline`).
- `com.landvoigtit.api`: REST monitoring endpoints and readiness health check.

## Java Best Practice Ruleset

All Java code in this project follows strict conventions detailed in [../AGENTS.md](../AGENTS.md):
- **Mandatory `final`**: All method parameters and initialized, non-reassigned local variables must be declared `final`.
- **Short methods & low complexity**: Methods are kept focused ($\le$ 25 lines) with guard clauses and low cyclomatic complexity.

