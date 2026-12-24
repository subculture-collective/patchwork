# Relay for exact-location sharing

Implements the server part of [ADR-0007](../architecture/adr/0007-native-webrtc-and-relay.md)
(#253). **No relay is configured in any environment today.** Running one costs money or
upkeep and needs the owner's approval and the security review listed in the ADR. This page
is for the person who then sets it up.

A relay (TURN server) passes encrypted packets between two people who cannot, or should
not, connect directly. It sees both people's network addresses, times, amounts of data and a
random username. It does not get locations, proofs or account names.

## What people get

| | Website | Apps |
| --- | --- | --- |
| No relay | Direct connection. It often fails between two networks, and each person can learn the other's network address | `503 LOCATION_RELAY_UNAVAILABLE`, before consent is stored |
| Relay configured | Every connection goes through the relay | Every connection goes through the relay |
| Relay configured but down, or secrets do not match | Nobody connects. After 25 seconds the page says so and offers to start again | The same, once the apps have this feature (#285, #288) |

The API does not check whether the relay answers, so test after every change.

## API settings

| Setting | Value |
| --- | --- |
| `LOCATION_RELAY_URLS` | Comma-separated `turn:` or `turns:` URLs, for example `turn:relay.example.org:3478?transport=udp,turns:relay.example.org:443?transport=tcp` |
| `LOCATION_RELAY_SECRET` | The secret shared with the relay, at least 32 characters without spaces. Generate it with `openssl rand -hex 32` |

Staging's Compose file reads `STAGING_LOCATION_RELAY_URLS` and
`STAGING_LOCATION_RELAY_SECRET`. The candidate Compose file does not pass these settings on.
Use a different relay secret in each environment.

Set both or neither. With one missing or malformed, the API does not start; the message
names the setting and not its value. Keep the secret in the runtime environment file with
the other API secrets, never in the repository, a chat or a command line.

For each session, each person gets their own username and credential. The username is an
expiry time and random characters. Both work for six minutes: the session's five and one
more. The API keeps them in memory and does not log or store them. No app or website release
is needed to change the relay or its secret.

## coturn

The relay must support coturn's `use-auth-secret`. This configuration was checked once with
coturn 4.19.2 in a container (see [What was checked](#what-was-checked)). Replace the
example names, the address `203.0.113.10` and the secret.

```ini
listening-port=3478
# TLS on 443 helps on networks that block UDP. The host may not use 443 for anything else.
tls-listening-port=443
cert=/etc/coturn/cert.pem
pkey=/etc/coturn/key.pem
realm=relay.example.org
fingerprint

use-auth-secret
static-auth-secret=<the value of LOCATION_RELAY_SECRET>

# Each person needs one allocation for each URL and network connection of their device.
user-quota=10
total-quota=90
min-port=49160
max-port=49259
# Bytes per second: for one allocation, and for the whole relay.
max-bps=32000
bps-capacity=1000000

# Seconds. Clients renew while they are connected; an abandoned allocation ends.
max-allocate-lifetime=120
stale-nonce=120

# Forward only to the relay itself.
denied-peer-ip=0.0.0.0-255.255.255.255
denied-peer-ip=::-ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff
allowed-peer-ip=203.0.113.10
no-multicast-peers
no-tcp-relay

simple-log
log-file=stdout
```

- **Forwarding.** Both people use the relay, so each one's partner is always an address of
  the relay itself. Blocking every other address keeps a participant from reaching private or
  loopback addresses, or the internet, through it. This holds only while all sessions use one
  relay address. With more than one relay, allow each relay's public address and nothing else.
  If you ever allow other addresses, keep the private, loopback, link-local and other reserved
  ranges denied. Never set `allow-loopback-peers`.
- **Address translation.** Give the relay its own public address. If it is behind address
  translation (`external-ip`), test the forwarding rule again; that was not checked.
- **Firewall.** Open 3478 UDP, 443 TCP and the UDP ports from `min-port` to `max-port`.
- **Logs.** Do not set `verbose`. Even so, coturn logs the username when a credential is
  wrong or expired, and the target address when it refuses to forward. Keep its logs on the
  relay for one day at most, and do not send them to a log service.
- **Rights.** Only the coturn account may read the configuration file, because it contains
  the secret.
- **Running connections.** Expired credentials cannot open a new allocation, but coturn went
  on renewing one that was already open. It does not learn about a revoked session either.
  The website closes its connection at stop or expiry. A changed client could keep its
  allocation, which can then reach only other allocations on this relay.

## Turning it on

1. Get approval for the cost, the operator and the security points in ADR-0007.
2. Check the privacy policy. It does not mention a relay or who runs it.
3. Start the relay and set both API settings.
4. Restart the API. This ends the location sessions that are open.
5. Do the [test on two networks](#test-on-two-networks).

## Replacing the secret

coturn accepts more than one secret, so nobody is cut off:

1. Add a second `static-auth-secret` line with the new value and restart the relay.
2. Change `LOCATION_RELAY_SECRET` and restart the API.
3. Wait six minutes, remove the old line and restart the relay.

A relay restart ends the connections that are open; people have to start again. If the
secret has leaked, remove the old line at once instead of waiting.

## Turning it off

Remove both API settings and restart the API, then stop the relay. The apps answer that
sharing is unavailable. The website goes back to **direct connections**, so people can learn
each other's network address again and often cannot connect between networks.

If that is not acceptable, for example during an incident, stop exact-location sharing for
everyone with the maintenance declaration in [incident response](incident-response.md). It
also stops new submissions.

## Test on two networks

Not done yet; #290 covers real phones. You need:

- a relay with a public address and a valid certificate, and an environment that uses it;
- two test accounts with an accepted, active connection;
- two devices on networks that are really separate, for example home Wi-Fi and mobile data.
  Two devices on one Wi-Fi prove nothing.

Use a made-up location, and never publish screenshots, traces or relay logs from the test.

1. Start sharing on both devices within two minutes. Both must connect within 25 seconds.
2. Share the made-up location in both directions.
3. In the browser's WebRTC page, for example `chrome://webrtc-internals`, check that the
   selected candidate pair is `relay` on both sides.
4. Keep the connection open for more than two minutes, so that the allocation is renewed.
5. Stop on one side. The location must disappear on both.
6. Block UDP on one network and repeat step 1. This tests TLS on port 443.
7. Stop the relay and start sharing. Both sides must give up after about 25 seconds.
8. Record date, versions and networks, without addresses, names or credentials.

## What was checked

On 2026-12-24, once, in a container on a development host. A small script stood in for the
clients; there was no browser and no second network.

- Credentials from the API's own service opened allocations over UDP and over TLS on 443.
- Expired and wrong credentials got `401`. The eleventh allocation of one username got `486`.
- Data went from one allocation to the other. Private, loopback, link-local and public
  addresses other than the relay's own got `403`.
- Lifetimes were cut to 120 seconds. An open allocation could still be renewed after its
  credentials had expired.
- With two `static-auth-secret` lines, credentials from both secrets worked.

`exact-location-synthetic-caller.test.ts` plays both participants against the real handler
and service in the normal unit suite. It opens no WebRTC connection.
