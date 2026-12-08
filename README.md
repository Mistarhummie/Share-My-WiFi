# Share My WiFi

Share your internet (an expiring phone bundle, or unlimited home fibre) with guests and neighbours,
for free or for a small M-Pesa payment, without ever letting them near your own devices.

Guests never join your real network. The host app creates a private Wi-Fi group and runs a
**guarded gateway**: the only thing a guest can talk to. The gateway forwards traffic to the public
internet only, after checking every connection.

Threat model: [docs/threat-model.md](docs/threat-model.md).

## How it works

1. The host opens the app and taps **Start sharing**. The phone creates a private Wi-Fi Direct
   network with a new random name and password, and shows two QR codes.
2. A guest scans the first QR code to join the Wi-Fi, then the second to open the payment page.
3. The guest picks a plan (for example KES 10 for 30 minutes) and approves an M-Pesa prompt.
4. The payments server confirms the payment with Paystack (or Safaricom Daraja). Only then does the
   host phone let that guest's device out to the internet, within the plan's time and data.
5. Family and friends can get a free username and password from the host instead.

## Repository layout

| Path | What it is |
| --- | --- |
| `gateway-core/` | Pure Kotlin/JVM security core: destination policy, per-guest credentials and limits, SOCKS5 and HTTP proxies, and the guest payment portal. No Android dependencies, fully unit-tested. |
| `server/` | Payments server (Kotlin, Ktor, SQLite): host accounts, plans, M-Pesa purchases through Paystack or Daraja, earnings. |
| `android/` | Android host app (Android 10+), built on `gateway-core`. |
| `docs/` | Threat model. |

## What the gateway guarantees (and tests)

- Guests reach only public internet addresses. Private, loopback, link-local, carrier-NAT, multicast
  and reserved ranges (and IPv6 wrappers around them) are refused before anything is dialled.
- Hostnames are resolved on the host and the resulting address is what is checked and dialled, which
  defeats DNS-rebinding attempts to reach the home router.
- Every guest has their own random username and password (PBKDF2-hashed, never stored in plain text),
  plus optional data and time limits. Revoking a guest cuts their open connections immediately.
- Repeated wrong passwords from one device lock it out for 5 minutes.
- The payment page has no JavaScript and a strict Content-Security-Policy. A paid purchase creates
  exactly one guest, and its page only opens on the device that started it.
- Only outbound TCP CONNECT is offered: no SOCKS BIND, no UDP, so guests cannot open ports on the host.
- SMTP (25) and Windows file-sharing ports are blocked.
- Every listener binds only to the guest network address, never to all interfaces.
- The connection log records who, where, when and how many bytes. Never content. Kept 90 days.

## Build and test

Requires JDK 17 or newer.

```sh
./gradlew :gateway-core:test :server:test     # all security and payment tests
./gradlew -p android :app:assembleDebug -PapiBaseUrl=https://your-server   # host app (needs the Android SDK)
```

CI runs the tests and builds a debug APK on every push (GitHub Actions artifact
`share-my-wifi-host-debug`).

## Running the payments server

| Variable | Meaning |
| --- | --- |
| `PAYMENT_PROVIDER` | `paystack` (default) or `daraja` |
| `PAYSTACK_SECRET_KEY` | `sk_test_...` or `sk_live_...` |
| `PAYSTACK_WEBHOOK_SECRET` | `whsec_...` signing secret (recommended) |
| `PAYSTACK_CUSTOMER_EMAIL_DOMAIN` | domain for the placeholder email Paystack needs per payment |
| `DARAJA_*`, `CALLBACK_SECRET`, `PUBLIC_BASE_URL` | only for `daraja` |
| `PLATFORM_FEE_PERCENT` | default 10 |
| `DATABASE_URL` | default `jdbc:sqlite:sharemywifi.db` |
| `PORT` | default 8080 |

Run it behind HTTPS and point the Paystack webhook at `https://<server>/v1/paystack/webhook`.

```sh
./gradlew :server:run
```

## Known limits

- Android cannot isolate guests from each other inside a Wi-Fi Direct group. Guests reach only the
  gateway, but two guests on the same group could see each other's devices. Full isolation needs the
  planned OpenWrt router.
- Device sign-in is by the device's address on the guest network, so another guest who copies that
  address could ride on the session. Username and password sign-in does not have this weakness.
- Guests' phones may say the Wi-Fi has "no internet", because their built-in check does not use the
  proxy. Browsing works once the proxy is set.
- Most phones can stay on home Wi-Fi while running a Wi-Fi Direct group, but not all.
- Host sign-up does not verify the phone number yet (needed before paying hosts out).
