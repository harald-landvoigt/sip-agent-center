# Security Policy

## Supported Versions

Security fixes are provided on the latest `main` branch and the corresponding container image `latest` tag (`ghcr.io/harald-landvoigt/sip-agent-center`).

---

## Deployment Security Model (Trusted LAN Only)

`sip-agent-center` is designed to run on a **trusted local network (LAN)** directly adjacent to your Analog Telephone Adapter (such as a Grandstream HT-813). Keep the following architectural constraints in mind before deploying:

- **Unauthenticated SIP Signaling (`UDP 5060`)**: The built-in RFC 3261 engine does not implement SIP Digest authentication, SIP TLS, or SRTP media encryption (see [ADR-0002](docs/adr/0002-native-sip-rtp-in-quarkus-without-pbx.md)).
- **Unauthenticated Management REST API (`TCP 8080`)**: Endpoints such as `GET /api/calls`, `GET /api/calls/status`, and `DELETE /api/calls/{callId}` do not enforce HTTP authentication.
- **Host Networking in Docker Compose**: [`docker-compose.yml`](docker-compose.yml) sets `network_mode: host`, which binds `0.0.0.0:5060` (SIP) and `0.0.0.0:8080` (HTTP) directly on the host network interfaces.

> [!CAUTION]
> **Never expose UDP port `5060` or TCP port `8080` to the public internet.** Unauthenticated internet access allows anyone to initiate SIP calls, terminate active calls, and consume your Mistral AI API quota. Always restrict host firewall rules so only your trusted LAN / ATA IP address can reach those ports.

### Operational Hardening Checklist

- Keep `.env` out of version control and lock down permissions (`chmod 600 .env`).
- Restrict permissions on `./session-logs` (`chmod 700`, container UID `185`) and define a retention/cleanup schedule if call transcripts are logged.
- Mount `./rag-data` read-only (`:ro`) when deploying with Docker.
- Ensure only trusted, static Markdown files reside inside your `voice.ai.knowledge.directory`.

---

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities.

Instead, report vulnerabilities privately through GitHub Security Advisories:

<https://github.com/harald-landvoigt/sip-agent-center/security/advisories/new>

Include a clear description of the issue, affected component or configuration, reproduction steps, and potential impact. We will acknowledge receipt and coordinate a fix before public disclosure.
