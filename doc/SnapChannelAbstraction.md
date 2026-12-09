# SNAP channel abstraction

How a channel sends and receives via SNAP. For the services and bootstrap, see
[SnapArchitecture.md](SnapArchitecture.md).

## Underlay

A `ScionService` has one or more underlays (`ScionService.getUnderlays()`): at most one UDP
underlay (the border routers of the local AS) and one SNAP underlay per set of SNAP control nodes
that serve the same ISD-ASes. Each is a public `ScionUnderlay`, backed by an internal
`UnderlayProvider` (`UdpUnderlayProvider`, `SnapUnderlayProvider`). The provider knows everything
that does not depend on a channel: the local ISD-ASes, the first hop of a path, the dispatcher port
range, and, for SNAP, the data plane.

A channel uses exactly one underlay for its whole lifetime: the one given to its builder
(`ScionDatagramChannel.Builder.underlay()`), otherwise the service's default underlay
(`ScionService.getDefaultUnderlay()`). The provider creates the channel's `Underlay`, either
`UdpUnderlay` (plain UDP, with NAT mapping/STUN) or `SnapUnderlay` (SNAP tunnel). Apart from this,
channels contain no SNAP-specific code. `ScmpResponder` only supports UDP, because it reads its
`DatagramChannel` directly.

Paths are specific to an underlay: `ScionService.getPaths(..., underlay)` returns paths with the
first hop and local ISD-AS of that underlay, and `Path.getUnderlay()` tells which one. A channel
rejects (`IllegalArgumentException`) a path of another underlay. Paths without underlay (created
manually, or received by a channel without service) are still accepted.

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
  90 s. Under load the data plane answers with a cookie reply; like scion-sdk, the next init
  carries the cookie (mac2). A response to the previous init is accepted too. A response with an
  invalid mac1, or one that cannot be authenticated (e.g. forged), is ignored and the handshake
  keeps waiting, like in WireGuard. Right after the handshake, the client sends a keepalive: like scion-sdk, the data
  plane uses a new session only after it has received data on it.
- **Rekey:** after 120 s the session is renewed in the background while the current session is
  still used. Only a session older than 180 s blocks sending and receiving until a new handshake
  has completed. If renewals keep failing for 10 minutes, the tunnel is closed.
- **Keepalive:** one thread per tunnel sends keepalives when idle and triggers renewals, also for
  channels that only receive.
- **Dead peer:** like scion-sdk, if data was sent but nothing was received for 15 s, the timer
  starts a new handshake.
- **Blocking mode:** the `DatagramChannel` stays non-blocking (for the handshake and selectors);
  blocking mode is emulated. Like a `DatagramChannel`, a new channel is blocking. If the socket
  buffer is full, a blocking send retries and a non-blocking send returns 0.
- **Selectors:** a handshake may read data packets from the `DatagramChannel` and queue them. A
  selector on the `DatagramChannel` does not see them, so users of a selector
  (`SelectingDatagramChannel`, `ScmpSenderAsync`) check `Underlay.hasPendingPackets()` before
  waiting, and register the selector with `Underlay.addWakeupSelector()`, which wakes it when a
  packet is queued.
- **Receiving:** data packets are decrypted and checked against a replay window. Handshake
  responses that arrive while another thread receives are handed over to the thread that waits for
  the handshake.
