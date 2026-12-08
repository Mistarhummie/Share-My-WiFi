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
| Payment fraud | Callbacks and webhooks only trigger a re-check. Access is granted only when Paystack Verify Transaction (exact KES amount) or Daraja STK Query says paid. Paystack webhooks also need a fresh HMAC-SHA512 signature. A purchase settles once and creates one guest. | Done |
| Host's data or battery drained | Per-guest data and time limits on the host; disconnect and stop; battery cut-off and session data cap in the app. | Done |
| Abuse from the host's connection | SMTP and SMB ports blocked; metadata-only connection log; malware domain blocklist later. | Core done (ports, log) |
| M-Pesa prompt spam to strangers | At most 1 pending and 5 prompts per 10 minutes per phone number, 60 per host. | Done |
| Portal attacks (XSS, someone else's purchase page) | No JavaScript, strict CSP, all values escaped; purchase pages only open on the device that started them. | Done |
| Device sign-in hijack | Signed-in devices are tracked by guest-network address; a guest copying it could ride along. Password sign-in avoids this. | Known limit |
| Brute-forcing guest passwords | 16-character random passwords, PBKDF2 hashes, lockout after 5 failures per device. | Core done |
| Modified guest app skipping limits | All limits are enforced on the host, never on the guest. | Core done |

Known limit: data caps can be overshot by at most 16 KB per open connection.
