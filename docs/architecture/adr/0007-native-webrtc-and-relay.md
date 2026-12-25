# ADR-0007: Native WebRTC packages and a relay for exact-location sharing

- Status: Proposed; needs the security review listed below
- Date: 2026-12-24
- Decision source: time-boxed spike for
  [#251](https://github.com/subculture-collective/patchwork/issues/251)
- Builds on: [ADR-0005](0005-separate-native-mobile-apps.md)
- Implemented by: [#253](https://github.com/subculture-collective/patchwork/issues/253)
  (server and web), #285 and #286 (iOS), #288 (Android), #290 (real phones)

## Decision

1. **iOS** uses `stasel/WebRTC` 159.0.0. **Android** uses
   `io.github.webrtc-sdk:android-prefixed-stripped` 150.7871.10. Both are pinned
   by version and checksum.
2. **The signaling and proof formats stay as they are.** Both packages
   exchanged data with today's web component through today's signaling service.
3. **Once a relay is configured, every exact-location session goes through it**,
   on the web as well as in the apps. Without a relay, two people on different
   networks often cannot connect, and a direct connection shows each person the
   other's network address.
4. **The API hands out short-lived relay credentials** as two new fields in the
   existing session response. The relay forwards encrypted packets. It never
   gets coordinates or proofs.
5. **Until then the apps do not offer exact-location sharing** and say so. They
   never fall back to a direct connection. The website keeps the direct
   connection it has today, because turning off a feature people can already use
   is the owner's decision, not a side effect of #253.

This record deploys nothing, and no relay provider has been chosen or
contacted.

## Terms

- **Signaling**: the two clients pass connection details to each other through
  the Patchwork API before they can talk.
- **Candidate**: one network address where a client might be reached.
- **Relay (TURN)**: a server that forwards packets between two clients that
  cannot, or should not, reach each other directly.
- **DTLS**: the encryption WebRTC puts on the connection between two clients.

## Packages

| | iOS | Android |
|---|---|---|
| Package | `stasel/WebRTC` 159.0.0, a Swift package | `io.github.webrtc-sdk:android-prefixed-stripped:150.7871.10`, Maven Central |
| Publisher | One maintainer; the README says it is unmodified Google source built in public GitHub Actions | The webrtc-sdk project, a maintained fork that LiveKit also uses |
| WebRTC version | M159, the same as Chrome stable on this date | M150, nine versions behind |
| Licence | BSD-3-Clause | BSD-3-Clause for WebRTC, Apache 2.0 for the LiveKit and Shiguredo code the fork adds, MIT for its packaging |
| Download | 46,324,141 bytes | 14,340,236 bytes |
| SHA-256 | `34c3be7fbb40818e1f56215d58998811771692c8324d4583a1237ecc6fbaffa7` | `9032a662101426b384b2a24c4badb2a6706cf53486591c6de00e0e2f033d21a6` |
| Size added per phone (arm64) | 12.5 MB, about 5.8 MB compressed | 7.7 MB library plus 0.5 MB code; the library is about 3.5 MB compressed |
| Minimum system | iOS 15 (we require 17) | API 21 (we require 29) |
| Processors | arm64 phones; arm64 and x86_64 simulators | arm64, armv7, x86, x86_64 |
| 16 KB memory pages | Does not apply | Yes: both 64-bit libraries, also checked inside our staging APK |

Notes:

- Swift Package Manager checks the iOS checksum by itself. Gradle does not, and
  this repository has no dependency verification yet. #288 must add
  `gradle/verification-metadata.xml` or an equivalent check.
- The Android package has no software video codecs. We only use the data channel.
- Its Java classes live under `livekit.org.webrtc`, so they cannot clash with
  another copy of WebRTC.
- The iOS framework includes a privacy manifest. It declares no tracking.

### Security updates

Neither package updates itself. WebRTC gets security fixes often, and they
reach us only when the publisher releases and we raise the pin.

- iOS releases have followed each Chrome version within weeks.
- **Android is the weaker side.** The fork releases often but moves to a new
  WebRTC version rarely (M137, M144, M150). Three later upstream commits on the
  M150 branch, all in media code we do not call, were not found in the fork by
  title. Between M150 and M155, upstream also changed the data-channel code. We
  did not check each change against the fork.

Before each store release, compare both pins with current Chrome and the
published WebRTC security fixes. If Android lacks a fix that affects data
channels, move to another package or build WebRTC from Google's source.

### Options not chosen

| Option | Why not |
|---|---|
| `org.jitsi:webrtc` 155.0.1 (Android) | Newer and also ready for 16 KB pages, so it is the first fallback. Built by hand by one person, about 12.5 MB per phone, and nothing on Maven Central between May 2024 and October 2026 |
| `io.github.webrtc-sdk:android` 150.7871.10 | Same source with video codecs we do not need; 12.3 MB per phone |
| `ch.threema:webrtc-android` 149.0.0 | Older, and no advantage found |
| `io.getstream:stream-webrtc-android` | No longer released |
| webrtc-sdk or LiveKit package for iOS | Same code as our Android choice, but a download of about 687 MB |
| GetStream audio-only package for iOS | Much smaller (4.2 MB), but one vendor's fork, first released this month |
| Google's own mobile packages | Discontinued |
| libdatachannel 0.25.0 | Data only and small, but we found no ready iOS or Android package in its release |
| Building WebRTC ourselves | Best control over updates, but too much upkeep for one feature. It is the last fallback |

## Wire compatibility

### What was tested

Throwaway tests ran on GitHub's runners. They used the repository's real
signaling service, HTTP handler and web component, with a stand-in for the
database and for sign-in. The web side ran in headless Chromium. The relay was
a temporary coturn on the runner. All data was made up.

| Check, native client against the web client | iOS simulator | Android emulator |
|---|---|---|
| Direct, web sends the offer | Works | Works |
| Direct, native sends the offer | Works | Works |
| Relay only, web sends the offer | Works | Works |
| Relay only, native sends the offer | Works | Works |
| Web refuses a wrong proof | Yes | Yes |
| Web refuses the right proof sent as a binary message | Yes | Yes |
| Web refuses a location sent before the proof | Yes | Yes |
| Native refuses a wrong proof | Yes | Yes |
| Expired relay credentials | No connection | No connection |
| Direct, browser hides its address | Channel opened | No connection |
| Relay only, web client in Firefox | Not run | Failed because of the test's address, see below |

"Works" means that both sides accepted the other's proof and a made-up location
arrived in both directions. In the relay checks, both ends used the relay, and
their candidates did not carry the sender's own address.

- [Run 51570893451](https://github.com/subculture-collective/patchwork/actions/runs/51570893451)
  has every result in the table: iOS 11 of 11 tests, Android 11 of 13. The run
  is red because of the two Firefox tests. The macOS build in that run passed
  10 of 11; the empty-candidate test ended in the exception described below.
- [Run 51567762342](https://github.com/subculture-collective/patchwork/actions/runs/51567762342)
  passed the same iOS and Android tests before that. It also shows the Android
  crash without `ACCESS_NETWORK_STATE`, and which lines each session description
  has.
- iOS: iPhone 17 simulator, iOS 26.2, Xcode 16.4. Android: API 35, x86_64.
- Every connection whose details were recorded used DTLS 1.3.

**Firefox.** The web client failed in Firefox because the test served the page
from `localhost`. A page without camera or microphone access gets only one local
address from Firefox: the one it uses to reach the page's own server. For
`localhost` that is a loopback address, which Firefox does not offer, so it has
nothing to connect with and reports a failure within a few milliseconds. The
preference `media.peerconnection.ice.loopback` did not change that. Real visitors
are not affected, because the website is not on their own computer.

On 24 December 2026 the page connected and a made-up location arrived when
Firefox 146 loaded it from another address of the same computer (#579):

| Requester | Helper | Result |
|---|---|---|
| Firefox | Firefox | Works |
| Firefox | Chromium | Works |
| Chromium | Firefox | Works |
| Firefox on `localhost` | Firefox on `localhost` | No connection |

Both browsers ran on one computer without a relay, with
`apps/web/e2e/exact-location.spec.ts` and its stand-in for the server. To test in
Firefox, serve the page from an address that is not loopback, and add that
address to the preference `dom.securecontext.allowlist`. Firefox with a native
app and Firefox through a relay are still untested.

The failure in the test for #251 also exposed a bug: when the connection failed
while the web client was polling, the polling went on, opened a new connection
and sent another offer in the same session. The helper's second answer then got
`409 LOCATION_SESSION_ALREADY_USED`. #580 fixed it.

### What a native client must do

The proof is **not** a cryptographic signature. The server makes 32 random
bytes per person, encodes them as 43 base64url characters, and gives each
client its own proof and the one to expect. The first data-channel message is
`{"kind":"auth","proof":"…"}`, and the receiver compares the text. So no keys or
signatures have to match between WebCrypto, CryptoKit and Android. It also
limits what the proof can promise; see the security review below.

- Create the channel as ordered, with the label `exact-location`. The requester
  sends the offer and the helper answers.
- Send text messages. The web client refuses the right proof in a binary one.
- Send the proof first, then location. Refuse anything else, and anything over
  2,048 characters.
- Send all four candidate fields. `usernameFragment` may be `null`.
- Hold remote candidates until the remote description is set. Skip empty
  candidate strings: Firefox can send one, and both packages reject it. The iOS
  package returned an error in the simulator, but its macOS build raised an
  Objective-C exception, which Swift cannot catch.
- Attach the channel listener at once and check whether the channel is already
  open. An early message could otherwise be lost.
- Treat `disconnected` as the end of the session, as the web client does. In
  one macOS test the web client had closed and only the connection state showed
  it; the channel never reported that it closed.
- Answer only the first offer of a session. The server accepts one answer. A
  second offer means that the other side has started over, so end the attempt.
- Android: declare `ACCESS_NETWORK_STATE`. Without it, WebRTC's network monitor
  **aborts the whole app** on the first connection.

## Relay

### What works without one

The web client uses `iceServers: []`, so a client only knows its own local
addresses.

- On one network, two clients can connect if the network lets devices reach
  each other. Guest and public Wi-Fi often does not.
- On different networks, two clients behind ordinary home or mobile routers
  usually cannot connect: their local addresses mean nothing to each other.
- Browsers hide their local address behind a random `.local` name. The Android
  emulator could not connect to such a browser. That may be the emulator's
  separate network rather than the package. The iOS simulator could.
- iOS asks for local-network permission before a direct local connection. So
  does Android once an app targets Android 17. The simulator does not enforce
  it.

A STUN server alone would help some pairs, not all, and would still show each
person the other's address. A relay solves both.

### Protocol change

`POST /location/consent` and `GET /location/session` already return a `session`
object to an authorized participant. Add two fields next to `participantProof`:

```json
{
  "iceServers": [
    {
      "urls": [
        "turn:relay.example.org:3478?transport=udp",
        "turns:relay.example.org:443?transport=tcp"
      ],
      "username": "1798113960:5f1d0c7a9be24836",
      "credential": "<base64>"
    }
  ],
  "iceTransportPolicy": "relay"
}
```

- **Who issues them:** the API, after the same participant checks as the
  proofs. It shares one secret with the relay and calls nobody else.
- **Format:** the username is an expiry time and random characters, never a DID
  or connection ID. The credential is the base64 HMAC-SHA1 of the username with
  the shared secret. coturn supports this as `use-auth-secret`. SHA-1 is what
  that scheme requires.
- **Lifetime:** the session's five minutes plus one minute. Create them once per
  participant and session, and return the same ones on each poll.
- **Expiry limits new use, not a running connection.** A relay may let an open
  path outlive the credentials, and it does not learn about a revoked session.
  Clients must close at revoke or expiry, as the web client does. #253 should
  also set the shortest practical allocation lifetime on the relay.
- **Clients** keep the credentials in memory and drop them with the proofs.
- **The web client** passes both fields to `RTCPeerConnection` when the session
  has them, and connects as today when it does not. It is the only change it
  needs for the connection itself.

### When it fails

| Situation | Behaviour |
|---|---|
| No relay configured, request from an app | `/location/consent` returns `503 LOCATION_RELAY_UNAVAILABLE` before it stores consent. The app says that sharing is unavailable |
| No relay configured, request from the website | As today: a session without the two new fields, and a direct connection |
| Session without `iceServers` | A native client stops and shows the same state. It does not connect directly |
| Credentials wrong or expired, or relay down | The client gets no relay candidates. Nothing else happens: the web client showed no error for 60 seconds. **Every client needs a time limit**, about 25 seconds from the start of the connection, then a clear message and a way to start again |
| Too many signals, revoked, or no longer authorized | As today |

### Relay setup

#253 documents these; an operator applies them later, with separate approval:
low per-credential and total quotas, a bandwidth limit, no forwarding to private
or loopback addresses, minimal logs that are deleted soon, and TLS on port 443
for networks that block UDP. The shared secret goes in the existing secret store
and must be replaceable without a client release.

## Privacy

| Who | Direct connection | Relay only |
|---|---|---|
| The other person | Your network address, which often shows your town and provider | The relay's address only |
| The relay | Not involved | Both people's network addresses, times, amount of data, the random username. Not the coordinates, proofs or names |
| The Patchwork API | Your addresses, in memory for up to five minutes | Relay addresses in the signals. Your own address only as for any request |

Two people coordinating help may not know each other, so relay-only is the
right default. We recommend no "allow direct" setting in the first release.

**Never log or store**, in the API, the clients, crash reports or test
artifacts: coordinates, proofs, session descriptions, candidates, network
addresses from either, relay usernames or credentials, or connection IDs
together with any of these.

**Not met on Android yet:** WebRTC writes shortened network addresses to the
phone's own log. The Java interface could still switch that off in WebRTC 144, but
no longer in 150, nor in Jitsi's 155. #599 has the details and the options.

**On iOS** the app switches the library's own log off before it does anything else
(#285). Two real connections inside one process on a Mac then wrote nothing to the
error output and nothing telling to the system log. With the log switched on, the same
test finds connection details. `apps/ios/README.md` has the command. The Mac build of
the library is not the iOS build, which has not been checked on a phone or a simulator.

The server stays free of coordinates: this change adds no field that could hold
one. `node scripts/check-exact-location-absence.mjs` must still pass in #253.

## Security review still needed

No person has reviewed this yet. A reviewer should look at:

1. **The API is trusted.** It creates both proofs and passes on the DTLS
   fingerprints that identify each side. A compromised API could place itself
   between two people and read the location. Texts that say "end-to-end
   encrypted" must not promise more than that.
2. **The proof is not tied to the encrypted connection.** It shows that the
   other side has what the API gave it, not that nobody is in between. Tying it
   to both DTLS fingerprints would not help against the API, which knows the
   proofs.
3. **The relay cannot read or alter messages**, provided the fingerprints come
   through the API unchanged.
4. **Relay misuse.** A participant can send other traffic through the relay
   while the credentials last. Are quotas and blocked address ranges enough?
5. **Relay-only for everyone** once a relay is configured, including existing
   web users, and the direct connection on the website until then.
6. **The two publishers.** Do we accept a one-person project on iOS, and an
   Android fork several versions behind?
7. **The phone's log on Android** (#599). Do we accept shortened addresses there
   until WebRTC fixes it, or filter them in the app?

## Not proven

- Real phones, mobile networks, and two networks that are really separate. Both
  clients and the relay ran on one machine.
- iOS with Android, iOS with iOS, Android with Android, Safari, and Firefox with
  a native app or through a relay.
- A relay over TCP or TLS. Only UDP was tested.
- iOS's local-network prompt, switching between Wi-Fi and mobile data, and
  battery use.
- The iOS framework inside the running app. The app builds with it, but it only
  ran in test packages. The Android library did run inside the app's debug build.
- That an active connection ends when its relay credentials expire.

## Consequences

- Exact-location sharing needs a running relay, and that costs money or upkeep.
  Until one is approved, the apps cannot share an exact location, and the
  website can only where a direct connection works.
- Configuring the relay moves the website to it at the same moment. Web texts
  such as "browser-to-browser" and "sent directly to the connected browser" must
  be true in both cases, so #253 changes them.
- Until then, two people who share on the website can still learn each other's
  network address. That is so today.
- Each app grows by several megabytes, and we take on watching two packages for
  security fixes.
