# SNAP channel abstraction

How a channel sends and receives via SNAP. For the services and bootstrap, see
[SnapArchitecture.md](SnapArchitecture.md).

## Underlay

`AbstractScionChannel` sends and receives through an `Underlay`, either `UdpUnderlay` (plain UDP,
with NAT mapping/STUN) or `SnapUnderlay` (SNAP tunnel). The channel chooses it once, in
`createUnderlay()`: `SnapUnderlay` if the service has a SNAP data plane, otherwise `UdpUnderlay`.
`ScmpResponder` always uses UDP. Apart from this choice, channels contain no SNAP-specific code.

Differences of `SnapUnderlay`:
- Every packet is sent through the tunnel; the first hop of the path is ignored.
- The SCION source address is the tunnel address that the data plane assigns in the handshake.
- No NAT mapping and no dispatcher port range. An explicitly bound port is used.
  The data plane may reject a handshake from a local port that was used by a session shortly
  before.

## Tunnel

`SnapTunnel` owns the channel's `DatagramChannel` (IPv4 only; it opens one if none is given) and
implements the WireGuard-like protocol:

- **Handshake:** Noise IK with the data plane's static key, the shared client identity and its PSK.
  The first handshake happens when the channel is bound or connected (explicitly, or implicitly by
  the first send or receive). An init is retransmitted after 5 s, and a handshake gives up after
  90 s. Under load the data plane answers with a cookie reply: the current init is resent at once
  with the cookie (mac2), and later retransmissions use the cookie too. Inits carry strictly
  increasing TAI64N timestamps, because the data plane rejects an init that is not newer than the
  last one of the (shared) identity. A response that cannot be authenticated (e.g. forged) is
  ignored and the handshake keeps waiting, like in WireGuard.
- **Rekey:** after 120 s the session is renewed in the background while the current session is
  still used. Only a session older than 180 s blocks sending and receiving until a new handshake
  has completed. If renewals keep failing for 10 minutes, the tunnel is closed.
- **Keepalive:** one thread per tunnel sends keepalives when idle and triggers renewals, also for
  channels that only receive.
- **Dead peer:** like scion-sdk, if data was sent after the last packet was received and nothing
  (data, keepalive or handshake response) was received for 15 s (keepalive + rekey timeout), the
  timer starts a new handshake, once per such episode.
- **Blocking mode:** the `DatagramChannel` stays non-blocking (for the handshake and selectors);
  blocking mode is emulated. Like a `DatagramChannel`, a new channel is blocking. If the socket
  buffer is full, a blocking send waits until the socket is writable, and a non-blocking send
  returns 0 (nothing sent), like scion-sdk and `DatagramChannel`.
- **Selectors:** a handshake may read data packets from the `DatagramChannel` and queue them. A
  selector on the `DatagramChannel` does not see them, so users of a selector
  (`SelectingDatagramChannel`, `ScmpSenderAsync`) check `Underlay.hasPendingPackets()` before
  waiting, and register the selector with `Underlay.addWakeupSelector()`, which wakes it when a
  packet is queued.
- **Receiving:** data packets are decrypted and checked against a replay window. Handshake
  responses that arrive while another thread receives are handed over to the thread that waits for
  the handshake.
