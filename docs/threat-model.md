# Threat model

The full, living version of the plan is a shared Claude Doc. This file keeps the security rules next
to the code so every change can be checked against them.

**Main rule:** a guest gets the public internet and nothing else.

| Threat | How it is closed | Status |
| --- | --- | --- |
| Guest attacks the host phone | Gateway listens only on the Wi-Fi Direct address, one port per protocol, authenticated per guest. | Core done |
| Guest reaches the home network (router admin, TV, CCTV, laptops) | Destination policy refuses private/loopback/link-local/CGNAT/multicast/reserved ranges and IPv6 wrappers; names resolved on the host and the checked address is dialled (no DNS rebinding). Host's own public addresses can be added to the block list. | Core done |
| Guest attacks other guests | Android cannot isolate clients inside a Wi-Fi Direct group. Guest app tunnels and encrypts traffic; one-guest mode; full isolation on the OpenWrt router (Phase 2). | Planned |
| Eavesdropping over the air | Fresh random group passphrase per session; encrypted tunnel from the guest app. | Planned (app) |
| Evil-twin hotspot | QR code carries network, password and host key fingerprint; guest app checks it. | Planned (app) |
| Malicious host | Host never sees HTTPS content; guest app never installs host certificates; ratings later. | Planned |
| Payment fraud | Access granted only from Safaricom's Daraja callback, confirmed by a status query. Never from a host tapping "paid". | Phase 1 |
| Host's data or battery drained | Per-guest data and time limits enforced on the host; revoke and revoke-all; battery cut-off in the app. | Core done (limits) |
| Abuse from the host's connection | SMTP and SMB ports blocked; metadata-only connection log; malware domain blocklist later. | Core done (ports, log) |
| Brute-forcing guest passwords | 16-character random passwords, PBKDF2 hashes, lockout after 5 failures per device. | Core done |
| Modified guest app skipping limits | All limits are enforced on the host, never on the guest. | Core done |

Known limit: data caps can be overshot by at most 16 KB per open connection.
