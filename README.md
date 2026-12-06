# Share My WiFi

Share your internet (an expiring phone bundle, or unlimited home fibre) with guests and neighbours,
without ever letting them near your own devices.

Guests never join your real network. The host app creates a private Wi-Fi group and runs a
**guarded gateway**: the only thing a guest can talk to. The gateway forwards traffic to the public
internet only, after checking every connection.

Plan, architecture and threat model: see [docs/threat-model.md](docs/threat-model.md).

## Repository layout

| Path | What it is |
| --- | --- |
| `gateway-core/` | Pure Kotlin/JVM security core: destination policy, per-guest credentials and limits, SOCKS5 and HTTP proxy front ends. No Android dependencies, fully unit-tested. |
| `docs/` | Threat model and design notes. |

Coming next: the Android host app (Wi-Fi Direct group, QR join, guest list, kill switch) and the
Android guest app, both built on `gateway-core`.

## What the gateway guarantees (and tests)

- Guests reach only public internet addresses. Private, loopback, link-local, carrier-NAT, multicast
  and reserved ranges (and IPv6 wrappers around them) are refused before anything is dialled.
- Hostnames are resolved on the host and the resulting address is what is checked and dialled, which
  defeats DNS-rebinding attempts to reach the home router.
- Every guest has their own random username and password (PBKDF2-hashed, never stored in plain text),
  plus optional data and time limits. Revoking a guest cuts their open connections immediately.
- Repeated wrong passwords from one device lock it out for 5 minutes.
- Only outbound TCP CONNECT is offered: no SOCKS BIND, no UDP, so guests cannot open ports on the host.
- SMTP (25) and Windows file-sharing ports are blocked.
- The proxy refuses to listen on all interfaces; it binds only to the guest network address.
- The connection log records who, where, when and how many bytes. Never content.

## Build and test

Requires JDK 17 or newer.

```sh
./gradlew :gateway-core:test
```
