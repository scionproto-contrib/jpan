# Changelog
All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](http://keepachangelog.com/en/1.0.0/)
and this project adheres to [Semantic Versioning](http://semver.org/spec/v2.0.0.html).


## TODO for 0.9.0 and beyond

- Check scion-sdk version flag in http API
- Performance TODO: When connected: buffer complete SCION header i.o. building it
  every time. Add cached header to "Path" for send()?
- Fix flaky MacOS build
  [ERROR]   NatMappingTest.testKeepAliveBR_ResetTimerAfterReceive:550 expected: <1> but was: <2>
- Implement a "Marshaller":
  Inserts/strips SCION headers from a packet. That can be useful for implementations
  that cannot use ScionDatagramSocket:
  - Implementations that use Netty
  - Implementations that require Java DatagramSocket
  - ...
- Support Netty?!?

- Later: ScionService API:
  ISA -> SSA
  SSA -> List<Path>
  (Path references SSA?) Or SPA?
  (Hide SSA.getPath)? 
  --> Document this (Conceptually: SSA has no Path. However, to enable drop-in use
  of DatagramChannel, we associate a Path with some SSAs)
  we internally )

- Consider Performance/Security debugging mode:
  - Checks that Channel.send() uses resolved addresses -> log ERROR / throw Exception?
  - Checks that Socket.send() uses ScionDatagramPacket -> log ERROR / throw Exception?
  - Checks that SimpleCaches do not overflow -> log ERROR
  - (Check that service!=null and packet address verification is enabled (once implemented))
  OR: Instead of checker, create separate LegacySocket/Channel classes that support
  unresolved addresses and DatagramPackets.
 
- STUN: check/extend auto mode: if local IP subnet is different from BR IP subnet
  then use STUN otherwise do not (check subnet mask if possible). Allow flag to override this.
- SCMP: Implement tooling to extract SCMP error payload to get ID/sequence number
  for SCMP packets that caused an error. 
- Investigate why 5-10% of paths time out in MultiPing
- Allow empty search domain "" (Francois)
- Fix subclassing of ScionService, e.g. allow calling default() requestMethod and expose 
  internals (at least getLocalAs())
 
- Peering: consider: https://github.com/scionproto/scion/tree/peering_test
- PathSelector
  - PATH_POLLING: Consolidate polling to once every 60 seconds per remote AS.
    TODO generally, we should think about doing the polling centrally so that we
    reuse path requests to the same remote AS. Central polling could be done with
    subscriptions or with a central polling timer that consolidates polling to
    identical remote ASes.
  - Path caching!!! -> Cache validity e.g. 1 minute ensures that new path become available quickly

- Move `resolvedAddresses` into PathSelector or ScionService.
  - Is a shared cache problematic for security?   
- Deprecate ScionService.getLocalIsdAs(). Also: build header with src-IA from path!
  - deprecate local MTU ?! 
  - deprecate ASInfo.isCore() ?
  - Port range?
- Add SCION discovery extension?! -> seg_extension.proto and daemon.proto
- Java 17: 
  - DNS injection
  - Better HTML requests
  - Modules
  - OkHttp 5.2 or later requires modules (?)
- P-ISD - SCIONPROTO
  - We need to define use cases. 
    - Do we really need automatic switching between ISDs?
      - If yes, what are the switching conditions?
    - SCIERA: Use private ISD if possible, otherwise public ISD (requires RANKING)
      --> This is a very solid use case, but how many other are there like SCIERA? 
    - SSFN: Application dependent? No switching necessary ever?
    - Backup ISD: Automatic switching to other ISD is 1st is unavailable (requires RANKING)
  - scionproto supports multiple P-ISDs simply by running everything in parallel, including 
    separate daemons or loading separate topology files into the application.
    THe actual SCION UDP socket can be used for multiple ISDs, because it simply takes a path
    and send out the the packet.
    --> Bootstrapping is still a problem, how do we get multiple topology files?
    Multiple New-endhost-APIs? 
  - Possible refactorings:
    - Design bootstrapping (not necessary for shared CS)
    - Multi-ISD topology file? May work, but needs adaptation of staticInfoConfig.json.
    - Single vs multiple daemons?
      - Considered in new daemon-less API in scionproto? 
    - Somehow we need to support seamless switching in endhosts. If one ISD is unavailable, we 
      should try the other one? Is that a valid scenario? Is it worth putting a lot of work into?
      --> "Backup" scenario.
- API to drop current path or even use most diverse one.
  - To be called if application detects interruption (but no SCMP errors arrive?)
  - Do not drop, but move to end of list (or attach time for retry (in 10secs or so). 
     They may become valid/valuable again. Especially if the problem is actually the 
     remote server and not the path itself.
  - Make sure that e.g. SCMP does _not_  replace the path with something else!

TODO
- Think about having multiple ISD per _destination_!
  - Does that make sense? Should we simply require multiple calls to getPaths()?
  - ScionService.getIsdAses(hostName) should return multiple ISDs.
    But we should keep the original implementation as an option to get
    only a single ISD/AS, e.g. without querying DNS.
  - Channel.connect could connect to an AS instead of an ISD/AS
  - Later?!??!!!!
  - DNS TXT record with multiple ISD/AS entries?
- Deprecation: check:
  - Try EndHostApiDemo again with UTF8 setting.
- Think about removing src address from path
  - That would simplify Path API (only one Path class).
    During send, we just use the local address or the NATed address, whichever is available. 
  - Make source address optional -> avoid sublcassing by using composition

TODO
- Implement Bootstrapping: IPv6 NDP: DNS resolver and DNS Search List [RFC6106]

- why is expiration part of the metadata? Server paths can also expire!
  Add Path.isExpiredBy(Instant)
- Deprecate send(PATH)!!!!!
- Remove BR IP detection when receiving packets. -> getFirstHopAddress(): this reverts #133
- BIG: extract testframework into separate project -> reuse by others!
- JSON is not an ordered file format -> Use JSON array for ordering...
  - More tests on unordered "destinations" in JSON
- Selectors: PingLatency, ReversePath, ...
- Authenticate SCMP / EPIC !?!?!?
- STUN: 
  - Always listen for STUN packets (e.g. eternally blocking receive()) in order to support on-demand STUN
  - Validate IP of incoming packets against known NAT mapped addresses? 
- Improve PathPolicy API:
  - Chainable PathPolicies (can be done manually or by providing a combinator class)
  - PathSelector/Supplier (e.g. for traceroute policies)
  - Ability to check for new Path or skip a broken paths, see fix/171
- Scmp API: 
  - Move ResponderCallback to Scmp?
  - Make onTimeout() a default requestMethod? 
  - Merge all methods into one? A single onMessage()???

- We could also do revers-lookup inside service.lookup() -> e.g. works for "129.132.175.104"
  -> is a SCION enabled IP; this gives us the ISD/AS.
 
- topofiles + TRC server will be deprecated at some point.
  -> migrate to new API (where possible).

- FABRID is currently in SCIONlab. WHen ported to scionproto, JPAN should show policies in
  "showpaths" etc, see
  https://github.com/netsec-ethz/scion/blob/b45a8ff2a753e95b647801577bca019c9c4a124a/private/app/path/path.go#L415
  https://github.com/netsec-ethz/scion/blob/b45a8ff2a753e95b647801577bca019c9c4a124a/private/app/path/path.go#L327
 
- implement "scion address" command
- TODO implement PathPolicy https://docs.scion.org/en/latest/dev/design/PathPolicy.html

- Change MockControlService to return parsed Segments i.o. hardcoded segments.
- Consider refactoring: separate Datagram classes for STUN/SCMP/UDP handling

- TEST all(default) with AUTO??? BR????
  - Requires improved MockChannel that can handle STUN requests (even if returning no packet)
    e.g. configureBlocking()
- Config-ify PROPERTIES etc 
- Cache paths --> We already do some caching with ScionDatagramChannel::resolvedDestinations
- Fix @Disabled tests
- remove ScionAddress?
- ScionDatagramChannel
  - GatheringByteChannel, ScatteringByteChannel
  - Selector support
  - Inherit DatagramChannel 
- Authenticate SCMP with DR-key
- Bootstrap with DHCP - Check Book page 327, chapter 13.2
- Consider using https://github.com/ascopes/protobuf-maven-plugin (more up to date) 
- Multi-release-jar?

## 0.9.0 - WIP

- TODO Endhost API version marker: Endhost-API-Version
- TODO Distinguish border routers by ISD (non-unique interface IDs)
- TODO What is up with path-services not being listed in SNAP discovery service

JPAN bug found along the way:
- Source port 0: ScionHeaderParser.validateUDP drops packets with UDP source port 0. scionproto sends the SVC request to port 0 and the CS swaps the ports in its reply, so I send the request to port 30252 instead.

JPAN also can't send to SVC addresses (the address type is hard-coded to 0), so the demo patches that header field just before sending.

TODO
- Think how to implement multi-page segment requests.
  - By default, only use first page?
  - With special policies, ask for additional pages? How do we specify that? -> Just an option in the Selector or maybe in the ScionService?


TODO Snap 
   - fix BR sorting by ISD, that may explain flaky results (contacting wrong BR interface)...
   - TODO Implement CS-grouping for fallback. E.g. only return one group from bootstrapper?
   - -> Problem in getFirstHop() on a server:
       - interface IDs are not unique, so we cannot derive the firstHop IP form the interface ID
       - border routers  may use different ports for sending/receiving traffic,
         so we cannot use the underlay address.
   Solutions:
       - Enforce the BRs use the same IP/port for send/receive

## [Unreleased]

### Changed

- One underlay per channel: a `ScionService` offers its underlays (`getUnderlays()`, UDP and/or
  one per SNAP) and a default one (`getDefaultUnderlay()`). A channel uses exactly one of them,
  selectable with `ScionDatagramChannel.Builder.underlay()` (also for sockets and SCMP senders).
  Paths know their underlay (`Path.getUnderlay()`), and a channel rejects paths of other
  underlays. Several advertised SNAP nodes are now supported: nodes with the same ISD-ASes are
  backups of each other, nodes with different ISD-ASes are separate underlays.
  A path is accepted by a channel whose underlay has the same type and the same local ISD-ASes
  (e.g. a channel of another `ScionService` in the same AS), or if the channel has no service.
- **Breaking (source):** the constructors of `AbstractScionChannel` and `SelectingDatagramChannel`
  take a `ScionUnderlay` instead of a `ScionService`. `ScionDatagramChannel` has both variants, so
  `super(null, ...)` in subclasses is ambiguous and needs a cast. The protected
  `ScionService.getBorderRouterAddress()` was removed.
- `PathSelectorFactory.createPathSelector(ScionUnderlay)`: the default implementation throws
  `UnsupportedOperationException` for underlays other than the service's default underlay.
- `ScmpResponder.Builder.build()` throws `IllegalArgumentException` if the service set with
  `setService()` has no UDP underlay.

### Fixed

- Post 0.8.2 release cleanup.
- With dispatcher port range "ALL", channels now bind to an ephemeral port instead of the lowest
  free port from 1 upward.
  [#312](https://github.com/scionproto-contrib/jpan/pull/312)
- Avoid border router check when using SNAP mode, in SNAP we don't have a list of border routers.
  [#313](https://github.com/scionproto-contrib/jpan/pull/313)
- Drop packet if it has an invalid border router ID.
  [#314](https://github.com/scionproto-contrib/jpan/pull/314)
- Hardened validation of malformed packets.
  [#315](https://github.com/scionproto-contrib/jpan/pull/315)
- Hardened SCMP responder against malformed packets.
  [#316](https://github.com/scionproto-contrib/jpan/pull/316)
- SNAP: Fix sec/nanosec compare and renew the tunnel session after 120 seconds.
  [#317](https://github.com/scionproto-contrib/jpan/pull/317)
- SNAP: send WireGuard keepalives (every 10s when idle) so NAT mappings of receive-only
  channels stay open; incoming keepalives are no longer delivered as empty packets.
  [#318](https://github.com/scionproto-contrib/jpan/pull/318)
- SNAP: drop received packets that are larger than the receive buffer instead of throwing
  `ScionRuntimeException` from `receive()`.
  [#319](https://github.com/scionproto-contrib/jpan/pull/319)
- SNAP: re-handshake no longer races with a concurrent receive, no longer drops
  queued data packets, and keeps the previous session for in-flight packets.
  [#320](https://github.com/scionproto-contrib/jpan/pull/320)
- SNAP: the keepalive timer now renews an expired session. Before, a receive-only channel kept
  sending keepalives with expired keys and stopped working after 180 seconds.
  [#321](https://github.com/scionproto-contrib/jpan/pull/321)
- SNAP: reject replayed data packets (sliding replay window).
  [#322](https://github.com/scionproto-contrib/jpan/pull/322)
- SNAP: retransmit the handshake initiation and retry identity registration; handshake failures
  now throw `IOException`.
  [#323](https://github.com/scionproto-contrib/jpan/pull/323)
- SNAP: handle WireGuard cookie replies (mac2) so that handshakes succeed when the data plane
  is under load.
  [#324](https://github.com/scionproto-contrib/jpan/pull/324)
- SNAP: close the tunnel if a re-handshake assigns a different address; send/receive then fail
  with a `ClosedChannelException`.
  [#325](https://github.com/scionproto-contrib/jpan/pull/325)
- SNAP: renew the SNAP token (obtained with an API key) before it expires and re-register
  the SNAP tunnel identity with the new token.
  [#326](https://github.com/scionproto-contrib/jpan/pull/326)
- Flaky tests: mock path and bootstrap servers used fixed ports in the OS's ephemeral port range
  and could fail with `BindException` when an outgoing connection used the same port.
  [#327](https://github.com/scionproto-contrib/jpan/pull/327)
- Flaky builds: cache maven artifacts.
  [#328](https://github.com/scionproto-contrib/jpan/pull/328)
- SNAP: code cleanup. A handshake response with an invalid assigned address now fails the
  handshake with an `IOException` instead of `ScionRuntimeException`.
  [#329](https://github.com/scionproto-contrib/jpan/pull/329)
- SNAP: split `SnapTunnel` into the handshake (`NoiseHandshake`), sessions (`SnapSession`) and
  the client identity (`SnapIdentity`).
  [#330](https://github.com/scionproto-contrib/jpan/pull/330)
- SNAP: all tunnels (channels) of a `ScionService` share one client identity, like the Rust
  client. Before, every channel generated and registered its own key pair.
  [#331](https://github.com/scionproto-contrib/jpan/pull/331)
- SNAP: cleanup. SNAP failures are reported with standard exceptions only.
  [#332](https://github.com/scionproto-contrib/jpan/pull/332)
- SNAP: receiving no longer allocates a 64 KB buffer per packet.
  [#333](https://github.com/scionproto-contrib/jpan/pull/333)
- SNAP: sending and receiving no longer wait for a session renewal. Like WireGuard, the current
  session stays in use while it is renewed in the background; only the first handshake (or a
  session that the data plane would reject) blocks.
  [#334](https://github.com/scionproto-contrib/jpan/pull/334)
- SNAP: the keepalive timer renews the session through the same background renewal as sending;
  fixed outdated comments.
  [#335](https://github.com/scionproto-contrib/jpan/pull/335)
- SNAP: fewer copies per packet; data packets are encrypted and decrypted in place.
  [#336](https://github.com/scionproto-contrib/jpan/pull/336)
- Channels delegate the differences between plain UDP and SNAP to an `Underlay`
  (`UdpUnderlay`, `SnapUnderlay`) instead of checking for SNAP in many places.
  [#337](https://github.com/scionproto-contrib/jpan/pull/337)
- Channels choose between SNAP and plain UDP in one place (`AbstractScionChannel`) instead of
  in every builder. `ScionDatagramChannel` and `SelectingDatagramChannel` lose the constructor
  argument `SnapUnderlay`; the remaining `ScionDatagramChannel` constructor is no longer
  deprecated and uses SNAP when the service has a SNAP data plane.
  [#338](https://github.com/scionproto-contrib/jpan/pull/338)
- SNAP: a data plane without a static key is rejected when the service is created, not when the
  first channel is opened. The endhost API, endhost API discovery, SNAP control and AA clients
  share one HTTP helper (`ProtoHttp`) with one connection pool; `LocalAsFromPathService` and
  `EndhostApiDiscoveryClient` no longer create a new connection pool and dispatcher per request.
  Smaller cleanups in `SnapTunnel`, `UdpUnderlay` and visibility of SNAP internals.
  [#339](https://github.com/scionproto-contrib/jpan/pull/339)
- SNAP: move `UdpUnderlay` to `udp` package.  [#340](https://github.com/scionproto-contrib/jpan/pull/340)
- SNAP: an explicit SNAP token (`SCION_SNAP_AUTH_TOKEN`) is used without SNAP auth service and
  API key; previously it was ignored in that case. Underlay mode `snap` with a bootstrap method
  other than a path service now fails when the service is created, not when a channel is opened.
  Smaller cleanups in `ScionService`, `LocalAsFromPathService`, `Config` and `Constants`.
  [#341](https://github.com/scionproto-contrib/jpan/pull/341)
- SNAP tests: removed redundant tests and merged `SnapTunnelWhiteboxTest` into `SnapTunnelTest`.
  The API key tests now actually use the AA service. `MockNetwork2` clears the SNAP auth
  properties when closed.
  [#342](https://github.com/scionproto-contrib/jpan/pull/342)
- SNAP cleanup: more cleanup and tests.
  [#343](https://github.com/scionproto-contrib/jpan/pull/343)
- SNAP: the SNAP control client verifies the server certificate against the host, like the Rust
  client. Before, IP addresses were not checked and a hostname mismatch was only logged.
  [#344](https://github.com/scionproto-contrib/jpan/pull/344)
- SNAP security fixes:
  - The SNAP control client refuses plain http (except to a loopback address). Before, the SNAP
    token could be sent in cleartext, e.g. to a SNAP control address from an http endhost API
    response.
  - A forged handshake response (matching index, but not authentic) is ignored, like in
    WireGuard. Before, it failed the handshake and, during a re-handshake, closed the tunnel for
    good. A response with a low-order key no longer throws an unchecked exception.
  - Local session indices are random instead of 1, 2, 3, ...
  [#345](https://github.com/scionproto-contrib/jpan/pull/345)
- SNAP: a new SNAP channel is blocking, like a `DatagramChannel` and a plain UDP channel. Before,
  `receive()` on a new SNAP channel returned `null` at once. Packets that a re-handshake reads
  from the socket are no longer stuck until the next datagram arrives in `ScionDatagramSocket`
  and `ScmpSenderAsync`, whose selectors did not see them.
  [#346](https://github.com/scionproto-contrib/jpan/pull/346)
- SNAP token renewal:
  - Tokens that are already expired when issued (e.g. clock skew) no longer cause renewals in a
    tight loop; the next renewal waits at least the retry delay.
  - The AA service is called without holding the token source's lock: `getToken()` no longer waits
    for a background renewal while the current token is valid.
  - If re-registering the SNAP tunnel identity after a token renewal fails, or the token is renewed
    while the first registration is in progress, the registration is repeated before the next
    handshake. Before, it was not repeated until the next token renewal.
  [#347](https://github.com/scionproto-contrib/jpan/pull/347)
- SNAP review follow-ups:
  - `send()`/`write()` return 0 if the socket buffer is full (before: negative value / exception).
  - Strictly increasing, nanosecond TAI64N timestamps; inits in the same millisecond collided.
  - The first handshake happens at bind/connect.
  - Re-handshake if data was sent but nothing was received for 15 s (like scion-sdk).
  - `auto` mode falls back to the other bootstrap methods if SNAP authentication/discovery fails.
  - Waiting for another tunnel's identity registration ends when the tunnel is closed.
  - `close()` no longer waits for a running first handshake; it aborts it.
  - HTTP calls time out after `org.scion.controlPlane.timeoutMs`; docs and log messages fixed.
  [#348](https://github.com/scionproto-contrib/jpan/pull/348)
- SNAP tunnel interop with the data plane (like scion-sdk):
  - A keepalive is sent right after each handshake. The data plane uses a new session only after
    it received data on it, so before, a receive-only channel got no packets for about 10 s.
  - A handshake response to the previous init is accepted, so a round trip longer than the
    retransmission time (5 s) no longer prevents the handshake.
  - Handshake responses with an invalid mac1 are ignored before any X25519 work.
  - Fixed a race that could cause a needless re-handshake 15 s after sending.
  - Like scion-sdk, a cookie reply is only stored; the next init retransmission carries mac2.
  - The mock data plane checks mac1 and the timestamp of handshake inits.
  - Simpler handshake code: mac1 is computed over the built packet, fewer BLAKE2s helpers.
  [#349](https://github.com/scionproto-contrib/jpan/pull/349)
- SNAP control plane:
  - The API key is only sent to an https (or loopback) authentication service, and HTTP redirects
    are no longer followed. The SNAP token goes to an http endhost API only on loopback.
  - In `auto` mode, a failed SNAP bootstrap no longer leaves a closed token source for the
    fallback, and without SNAP data plane the local ISD-AS is that of the UDP border routers.
  - With an API key but no discovery URL, the global discovery service is used, like scion-sdk.
  - A missing snap-tun control address is a SNAP failure (in `auto` mode: fallback to UDP).
  - A rejected API key (HTTP 401/403) is not retried every 5 s forever.
  - Docs: no programming API in the README; identity registration and https rules corrected.
  - The path service client uses the shared HTTP helper.
  [#350](https://github.com/scionproto-contrib/jpan/pull/350)
- SNAP simplifications: the replay window synchronizes itself; removed unused crypto constants
  and helpers and the internal `BOOTSTRAP_SNAP` mode.
  [#351](https://github.com/scionproto-contrib/jpan/pull/351)
- SNAP review fixes:
  - SNAP control addresses from an insecure (plain http, non-loopback) endhost API are ignored;
    an on-path attacker could replace them and receive the SNAP token. An explicitly configured
    SNAP control address is still used. If SNAP is required and none is configured, this is an
    error that says why.
  - No PSK is used (all zeros), like scion-sdk; the PSK share of the identity registration is
    ignored.
  - A data plane address that cannot be resolved or is not IPv4 is a SNAP failure (in `auto`
    mode: fallback to UDP) instead of a runtime exception at the first handshake.
  - All advertised SNAP control addresses are tried, not only the first.
  - Once the AA service has rejected the API key, `getToken()` does not ask it again either.
  - Concurrent senders no longer serialize on encryption; fewer copies and allocations per packet.
  - All tunnels share one keepalive thread and a pool for session renewals, instead of one thread
    per tunnel.
  - Docs: a new `ScionService` should not reuse a fixed local port of a previous one.
  [#353](https://github.com/scionproto-contrib/jpan/pull/353)

## [0.8.2] - 2026-11-17

### Fixed

- SNAP: ScionService would return non-unique ISD-AS numbers.
  [#307](https://github.com/scionproto-contrib/jpan/pull/307)
- Allow topology.json `"attributes": null`
  [#308](https://github.com/scionproto-contrib/jpan/pull/308)
- Fixed SNAP error messages in case of missing auth service.
  [#310](https://github.com/scionproto-contrib/jpan/pull/310)
- Fixed release instructions.
  [#311](https://github.com/scionproto-contrib/jpan/pull/311)

### Changed

- Don't log error on invalid SCION addresses in /etc/hosts
  [#303](https://github.com/scionproto-contrib/jpan/pull/303)
- SNAP: Improved example, better warning in case of explicit settings, and
  prefer explicit setting over derived values.
  [#305](https://github.com/scionproto-contrib/jpan/pull/305)
- SNAP: Improved API auth token handling.
  (drive-by: Test ScionService extensibility)
  [#306](https://github.com/scionproto-contrib/jpan/pull/306)

### Added

- Additional constructor for `RequestPath`
  [#302](https://github.com/scionproto-contrib/jpan/pull/302)
- CLAB support for PingPongDemo and traceroute demo
  [#304](https://github.com/scionproto-contrib/jpan/pull/304)
- Builder and extensibility for `ScionService`
  [#309](https://github.com/scionproto-contrib/jpan/pull/309)

## [0.8.1] - 2026-11-02

### Fixed

- Fixed NPE in `ScionDatagramPacket.getSocketAddress()`
  [#294](https://github.com/scionproto-contrib/jpan/pull/294)
- Fixed code format plugin failures
  [#297](https://github.com/scionproto-contrib/jpan/pull/297)

### Changed

- Post release updates
  [#293](https://github.com/scionproto-contrib/jpan/pull/293)

### Added

- Added convenience constructor for `ScionSocketAddress`
  [#295](https://github.com/scionproto-contrib/jpan/pull/295)
- Made `PathSelectorWithRefresh` properly extendable.
  [#296](https://github.com/scionproto-contrib/jpan/pull/296)
- Improved API documentation for `PathSelector`.
  [#298](https://github.com/scionproto-contrib/jpan/pull/298)
- Made `RequestPath` and `ResponsePath` extendable with protected constructor.
  [#299](https://github.com/scionproto-contrib/jpan/pull/299)
- Added `ScionUtil.toStringIAs()` utility function.
  [#300](https://github.com/scionproto-contrib/jpan/pull/300)


## [0.8.0] - 2026-10-16

### Added

- PathSelector API.
  **BREAKING CHANGE**: `send(SocketAddress)` will not refresh expired paths anymore
  **BREAKING CHANGE**: `send(Path)` will not refresh expired paths anymore
  (it did that despite the javadoc saying otherwise).
  [#275](https://github.com/scionproto-contrib/jpan/pull/275)
  [#277](https://github.com/scionproto-contrib/jpan/pull/277)
  [#284](https://github.com/scionproto-contrib/jpan/pull/284)
- Added ScionDatagram packet
  [#278](https://github.com/scionproto-contrib/jpan/pull/278)
  [#279](https://github.com/scionproto-contrib/jpan/pull/279)
  [#281](https://github.com/scionproto-contrib/jpan/pull/281)
- Closeable PathSelectors and close() calling SimpleCache
  [#280](https://github.com/scionproto-contrib/jpan/pull/280)
- Added IPv6 only topology + tests
  [#282](https://github.com/scionproto-contrib/jpan/pull/282)
  [#283](https://github.com/scionproto-contrib/jpan/pull/283)
- Added `ScionPathAddress`. This is a subclass of `ScionSocketAddress`.
  [#285](https://github.com/scionproto-contrib/jpan/pull/285)
- Added `ScionSocketAddress` lookup in `ScionService`.
  [#286](https://github.com/scionproto-contrib/jpan/pull/286)
- SNAP support
  [#271](https://github.com/scionproto-contrib/jpan/pull/271)
- SNAP support for `ScionDatagramSocket`
  [#290](https://github.com/scionproto-contrib/jpan/pull/290)

### Fixed

- Fix default discovery service port to be 8041
  [#261](https://github.com/scionproto-contrib/jpan/issues/261)
- Fix service shutdown handling.
  [#244](https://github.com/scionproto-contrib/jpan/issues/244)
  [#250](https://github.com/scionproto-contrib/jpan/issues/250)
- Fix wrong check for locks in AbstractScionChannel
  [#245](https://github.com/scionproto-contrib/jpan/issues/245)
- Fix possible duplicate channel creation in SelectingDatagramChannel
  [#247](https://github.com/scionproto-contrib/jpan/issues/247)
- Fix concurrency handling in dispatcher Shim.
  Drive-by: small fix in MockBorderRouter 
  [#249](https://github.com/scionproto-contrib/jpan/issues/249)
  [#258](https://github.com/scionproto-contrib/jpan/issues/258)
- Fix synchronization in NatMapping
  [#255](https://github.com/scionproto-contrib/jpan/issues/255)
- Fix path refresh condition
  [#252](https://github.com/scionproto-contrib/jpan/issues/252)
- Fix possible NPE in DNS parsing from properties
  [#256](https://github.com/scionproto-contrib/jpan/issues/256)
- Fix flaky builds by replacing imported Http server with own implementation
  that immediately closes all ports on `close()`.
  [#272](https://github.com/scionproto-contrib/jpan/pull/272)
- Add proper error message when no paths can be found.
  [#273](https://github.com/scionproto-contrib/jpan/pull/273)
- Fixed missing interface ids when querying daemon for border routers.
  [#276](https://github.com/scionproto-contrib/jpan/pull/276)
- Fixed flaky test: `PathSelectorWithRefreshTest.autoRefresh()`
  [#288](https://github.com/scionproto-contrib/jpan/pull/288)

### Changed

- Refactored ScionService
  [#257](https://github.com/scionproto-contrib/jpan/issues/257)
- `disconnect()` doe not anymore reset the NAT mapping.
  [#246](https://github.com/scionproto-contrib/jpan/issues/246)
- Clean up PathMetadata.Builder.
  [#274](https://github.com/scionproto-contrib/jpan/pull/274)
- **BREAKING CHANGE**: `ScionService.getIsdAses()` now returns a `List`
  instead of a `Set`. Lists are easier to use and allow rankings.
  [#289](https://github.com/scionproto-contrib/jpan/pull/289)
- Cleanup in AbstractScionChannel
  [#291](https://github.com/scionproto-contrib/jpan/pull/291)
- Release preparation: Update dependencies
  [#292](https://github.com/scionproto-contrib/jpan/pull/292)

### Removed

- Removed `getLocalInterface()` from `PathMetadata`.
  [#287](https://github.com/scionproto-contrib/jpan/pull/287)

## [0.7.0] - 2026-04-29

### Added

- SCMP packet validation (+ SCMP cleanup)
  [#212](https://github.com/scionproto-contrib/jpan/pull/212)
- SCMP error parsing
  [#213](https://github.com/scionproto-contrib/jpan/pull/213)
- SCMP error handling, e.g. switch path in case of SCMP errors 5 or 6.
  [#214](https://github.com/scionproto-contrib/jpan/pull/214)
- Ensure extensibility of AbstractChannel for protocols other than UDP.
  [#217](https://github.com/scionproto-contrib/jpan/pull/217)
- Support for new endhost API
  [#218](https://github.com/scionproto-contrib/jpan/pull/218)
- Added comprehensive integration test for demos.
  [#231](https://github.com/scionproto-contrib/jpan/pull/231)
- ScionService.setDefaultService() for subclasses
  [#238](https://github.com/scionproto-contrib/jpan/pull/238)
- Support for new endhost API service points. Configurable service point names.
  [#241](https://github.com/scionproto-contrib/jpan/pull/241) 

### Fixed

- Multiple control services should be all queried if on fails, and retried if all fails,
  regardless of error. Also: some refactoring and support for multiple CS in MockNetworks. 
  Also: better reuse of channels and stubs.
  [#208](https://github.com/scionproto-contrib/jpan/pull/208)
- Fixed JUnit warning, cleanup error messages in ControlServiceGrpc
  [#210](https://github.com/scionproto-contrib/jpan/pull/210)
- NAT keepalive uses non-daemon timer
  [#211](https://github.com/scionproto-contrib/jpan/pull/211)
- DatagramPackets should not require an address when a socket is connected
  [#226](https://github.com/scionproto-contrib/jpan/issues/226)
- Cleanup. [#229](https://github.com/scionproto-contrib/jpan/pull/229)
  - RequestPath
  - MockBorderRouter
  - MockNetwork
  - AsInfo / LocalAS
  - Barrier
- Ensure that SHIM and ScmpResponder do not respond to broadcast-source addresses.
  [#230](https://github.com/scionproto-contrib/jpan/pull/230)
  [#232](https://github.com/scionproto-contrib/jpan/pull/232)
- SCMP message port parsing is broken.
  [#233](https://github.com/scionproto-contrib/jpan/issues/233)
- Weird NPE in full PathProbviderWithRefreshTest.multiISD()
  [#235](https://github.com/scionproto-contrib/jpan/issues/235)

### Changed

- Refactor bootstrapping, AS info, and rearrange internal classes.
  [#219](https://github.com/scionproto-contrib/jpan/pull/219)
- Endhost API improvements: Refactoring to use `PathMetadata` as internal path representation 
  rather than `Daemon.Path`.
  [#220](https://github.com/scionproto-contrib/jpan/pull/220)
  - Remove `Daemon.Path` as internal data structure, use `PathMetadata` instead
  - Remove proto references from `ScionService`
  - Move firstHop from `PathMetadata` to `Path`
  - Add local ISD/AS to Path
- Endhost API improvements: Renamed "List" methods in PathMetadata API
  [#223](https://github.com/scionproto-contrib/jpan/pull/223)
- Endhost API improvements: Remove ISD/AS from AddressLookupService
  [#224](https://github.com/scionproto-contrib/jpan/pull/224)
- Endhost API improvements: Segments without srcIsdAs input
  [#225](https://github.com/scionproto-contrib/jpan/pull/225)
- PathProvider test + cleanup
  [#228](https://github.com/scionproto-contrib/jpan/pull/228)
- ScmpSenderXYZ should not throw an exceptions when receiving an SCMP error.
  - Added ScmpSender.setScmpErrorHandler() 
  - ScmpSender.setScmpErrorListener():  deprecated
  **BREAKING CHANGE**: ScmpSender.send...() does not throw on SCMP error
  [#236](https://github.com/scionproto-contrib/jpan/issues/236)
 - Pre 0.7.0 release changes [#236](https://github.com/scionproto-contrib/jpan/issues/236)

### Removed

- Removed some deprecated methods.
  [#215](https://github.com/scionproto-contrib/jpan/pull/215)
- SCMP and PathProvider clean up.
  [#216](https://github.com/scionproto-contrib/jpan/pull/216)
- Removed segment fetch optimizer. It is pointless with the new endhost API.
  BREAKING CHANGE: PROPERTY/ENV/DEFAULT_RESOLVER_MINIMIZE_REQUESTS have been removed
  [#239](https://github.com/scionproto-contrib/jpan/pull/239)
- Removed deprecation marker from `ScionDatagramChannel.send(..., path)`.
  We may keep this requestMethod, but it may change behavior.
  [#240](https://github.com/scionproto-contrib/jpan/pull/240)


## [0.6.1] - 2025-12-15

### Fixed

- Release 0.6.0 post cleanup
  [#205](https://github.com/scionproto-contrib/jpan/pull/205)
- PathProvider may cause application to hang on exit.
  [#206](https://github.com/scionproto-contrib/jpan/pull/206)
- Release 0.6.1 preparation
  [#207](https://github.com/scionproto-contrib/jpan/pull/207)

## [0.6.0] - 2025-12-12

### Added

- Support for multiple control servers per AS (fallback), compartmentalize GRPC usage and
  fully switch to OkHttp.
  [#179](https://github.com/scionproto-contrib/jpan/pull/179)
- Added instructions for getting a path from an IP address.
  [#184](https://github.com/scionproto-contrib/jpan/pull/184)
- Added bootstrapping support for DNS-SD
  [#197](https://github.com/scionproto-contrib/jpan/pull/197)
  [#198](https://github.com/scionproto-contrib/jpan/pull/198)
- Add API for concurrent PathProviders. 
  [#191](https://github.com/scionproto-contrib/jpan/pull/191)
  This enables:
  - Refresh path if expired (implemented)
  - Replace path if it causes errors (separate PR)
  - Replace path if better paths are available
  - Concurrent probing paths for latency/reliability/MTU... (separate PR)

### Changed

- **Breaking change** `ScionService.close()` should not declare `throws IOException`
  [#180](https://github.com/scionproto-contrib/jpan/pull/180)
- Changed protoc compiler to ConnectRPC buf.
  [#189](https://github.com/scionproto-contrib/jpan/pull/189)
- Clean-up: Made `ScionAddress` package private and move host file parsing to separate class.
  [#190](https://github.com/scionproto-contrib/jpan/pull/190)
- Channel `send()` cleanup.
  [#192](https://github.com/scionproto-contrib/jpan/pull/192)
- Bootstrap with reverse lookup now also considers subnet addresses, support for SOA and SRV.
  [#194](https://github.com/scionproto-contrib/jpan/pull/194)
- SCMP builder port now accepts `null` to indicate default port
  [#199](https://github.com/scionproto-contrib/jpan/pull/199)

### Fixed

- Post 0.5.0 cleanup
  [#176](https://github.com/scionproto-contrib/jpan/pull/176)
- Use `Range` in `Segments`.
  [#177](https://github.com/scionproto-contrib/jpan/pull/177)
- Cleanup unit tests for segments.
  [#178](https://github.com/scionproto-contrib/jpan/pull/178)
- Report path not found if no CORE segments are available.
  [#185](https://github.com/scionproto-contrib/jpan/pull/185)
- Fixed AS number formatting for 32bit ASes to decimal.
  [#186](https://github.com/scionproto-contrib/jpan/pull/186)
- Fixed SHIM to forward only packets with local interfaces as destination.
  [#187](https://github.com/scionproto-contrib/jpan/pull/187)
- Added timeout for connections to control service and daemon.
  [#174](https://github.com/scionproto-contrib/jpan/issues/174)
- Fixed bootstrapping for NAPTR "A" IPv6 records and added NAPTR "S" record support.
  [#195](https://github.com/scionproto-contrib/jpan/pull/195)
- Fixed bootstrapping: NAPTR "order" and "preference", SRV "priority" and "weight"
  [#196](https://github.com/scionproto-contrib/jpan/pull/196)
- Release 0.6.0 preparation
  [#200](https://github.com/scionproto-contrib/jpan/pull/200)
  [#201](https://github.com/scionproto-contrib/jpan/pull/201)
  [#202](https://github.com/scionproto-contrib/jpan/pull/202)
  [#203](https://github.com/scionproto-contrib/jpan/pull/203)
  [#204](https://github.com/scionproto-contrib/jpan/pull/204)
  
## [0.5.3] - 2025-04-14

### Fixed
- Fix broken extraction of BR identifier from path when creating return paths
  [#183](https://github.com/scionproto-contrib/jpan/pull/183)

## [0.5.2] - 2025-04-11

### Fixed
- Fix problem returning intra-AS packets with SHIM present
  [#181](https://github.com/scionproto-contrib/jpan/pull/181)
  
## [0.5.1] - 2025-04-02

### Fixed
- Use JDK 8 `javac` instead of JDK 21
  [#174](https://github.com/scionproto-contrib/jpan/pull/174)

## [0.5.0] - 2025-04-02

** BREAKING CHANGES **
- Minor: Some methods have `throw IOException` removed from their declaration.
For example: `Path.getFirstHopAddress()`, `DatagramChannel.setPathPolicy()`
- Medium: `PathPolicy.filter(...)` now returns `List<Path>` instead of `Path`.

### Added

- Added Path construction tests for tiny4. 
  [#146](https://github.com/scionproto-contrib/jpan/pull/146)
- Added experimental support for STUN / NAT traversal.
  This also reduces network calls by starting SHIM w/o service.
  [#142](https://github.com/scionproto-contrib/jpan/pull/142)
- Added LICENCE file to packaged jar. [#152](https://github.com/scionproto-contrib/jpan/pull/152)
- Added keep-alive protocol for NAT. [#151](https://github.com/scionproto-contrib/jpan/pull/151)
- Added implementation of STUN responder (currently not needed)
  [#154](https://github.com/scionproto-contrib/jpan/pull/154)
- Path policies `PplPolicy` and `PplPolicyGroup` created from Path Policy Language
  [#158](https://github.com/scionproto-contrib/jpan/pull/158)
- Path policies JSON import export
  [#170](https://github.com/scionproto-contrib/jpan/pull/170)
- Add missing metadata from staticInfo
  [#173](https://github.com/scionproto-contrib/jpan/pull/173)

### Changed
 
- Cleaned up test topologies. [#145](https://github.com/scionproto-contrib/jpan/pull/145)
- Changed checkstyle rules. [#153](https://github.com/scionproto-contrib/jpan/pull/143)
- **BREAKING CHANGE** `PathPolicy.filter(..)` to return a `List` of paths. 
  [#159](https://github.com/scionproto-contrib/jpan/pull/159)
- Policy filters should not need to throw Exceptions when the path list is empty.
  [#160](https://github.com/scionproto-contrib/jpan/pull/160)
- PplPolicy refactoring [#169](https://github.com/scionproto-contrib/jpan/pull/169)
  - renamed `PplPolicy` to `PplSubPolicy`
  - renamed `PplPolicyGroup` to `PplPolicy`
  - renamed `"group"` to `"destinations"`
  - added requirements: minMtu, minValidity, minBandwidth
  - added ordering: hops_asc, hops_desc, meta_latency_asc, meta_bandwidth_desc
  
### Fixed

- SHIM should not crash when receiving unparseable packet (e.g. dstPort = -1).
  Also, SHIM should parse SCMP error packets correctly.
  Cleaned up test topologies.  [#148](https://github.com/scionproto-contrib/jpan/pull/148)
- Fixed disabled SHIM tests and general test cleanup.  
  [#149](https://github.com/scionproto-contrib/jpan/pull/149)
- Fixed parsing of /etc/hosts [#150](https://github.com/scionproto-contrib/jpan/pull/150)
- Fixed warning when dnsjava parses /etc/hosts with SCION adresses
  [#155](https://github.com/scionproto-contrib/jpan/pull/155)
- Cleanup: `TestUtil` class for string output and sleep()
  [#156](https://github.com/scionproto-contrib/jpan/pull/156)
- Stop contacting daemon of every received packet
  [#157](https://github.com/scionproto-contrib/jpan/pull/157)
- Fixed troubleshooting documentation for slf4j
  [#161](https://github.com/scionproto-contrib/jpan/pull/161),
  [#162](https://github.com/scionproto-contrib/jpan/pull/162)
- Fixed Android problems with grpc-netty-shaded jar.
  [#165](https://github.com/scionproto-contrib/jpan/pull/165)
- Stabilized some NAT unit tests that kept failing on MacOS
  [#166](https://github.com/scionproto-contrib/jpan/pull/166)
- Fixed missing expiration time for Segments from control server
  [#171](https://github.com/scionproto-contrib/jpan/pull/171)

## [0.4.1] - 2024-11-22

### Fixed
- No path constructed for single UP segment in case there is only a single core AS.
  [#144](https://github.com/scionproto-contrib/jpan/pull/144)

### Changed
- Post 0.4.0 release updates. [#143](https://github.com/scionproto-contrib/jpan/pull/143)
- Pre 0.4.1 release updates. [#147](https://github.com/scionproto-contrib/jpan/pull/147)

## [0.4.0] - 2024-11-19

**BREAKING CHANGE**
- The SHIM now occupies port 30041. This means any application trying to use that port will fail.
  - Solution #1: Just use any other port instead, the SHIM will forward traffic to it.
  - Solution #2: Disable the SHIM with `org.scion.shim = false` or `SCION_SHIM = false`.

### Added
- Add a SHIM, required for #130 (topo file port range support).
  [#131](https://github.com/scionproto-contrib/jpan/pull/131)
- ManagedThread unit test helper. [#136](https://github.com/scionproto-contrib/jpan/pull/136)
- Support for `dispatched_ports` in topo files. Deprecated `configureRemoteDispatcher()`.
  [#130](https://github.com/scionproto-contrib/jpan/pull/130)
- Bootstrapping: use reverse domain lookup to find NAPTR records.
  [#138](https://github.com/scionproto-contrib/jpan/pull/138)

### Changed
- Buildified PingPong test helper. [#132](https://github.com/scionproto-contrib/jpan/pull/132)
- Server to use BR addresses instead of received addresses. 
  [#133](https://github.com/scionproto-contrib/jpan/pull/133)
- MockNetwork should use topofiles. [#134](https://github.com/scionproto-contrib/jpan/pull/134)
- MockNetwork should really use topofiles. [#135](https://github.com/scionproto-contrib/jpan/pull/135)

### Fixed
- Do not start SHIM if dispatcher port range is ALL
  [#139](https://github.com/scionproto-contrib/jpan/pull/139)
- Cleanup and fixed SHIM tests and other tests
  [#140](https://github.com/scionproto-contrib/jpan/pull/140)
- Cleanup in `AbstractDatagramChannel` [#137](https://github.com/scionproto-contrib/jpan/pull/137)
  - `buildHeader()`
  - undeprecate `SCION_TRAFFIC_CLASS`
  - Cleanup `Selector.open()` usages
  - Caching for `getExternalIP()`
  - `ShowpathsDemo` output
  - Spurious failures of SCMP exception handling tests

### Removed
- Removed deprecated code, e.g. `ScmpChannel` and public `ScionAddress`
  [#141](https://github.com/scionproto-contrib/jpan/pull/141)

## [0.3.1] - 2024-10-11

### Added
- Better troubleshooting for connection problems.
  [#127](https://github.com/scionproto-contrib/jpan/pull/127)
- Auto-add port to discovery server setting + better error message.
  [#128](https://github.com/scionproto-contrib/jpan/pull/128)

### Fixed
- Do not immediately fail if discovery server is missing in topo file. 
  [#126](https://github.com/scionproto-contrib/jpan/pull/126)
  
## [0.3.0] - 2024-10-09

### Added
- Support for bootstrapper TRC metadata. [#110](https://github.com/scionproto-contrib/jpan/pull/110)
- Added `copy(...)` requestMethod for paths. [#111](https://github.com/scionproto-contrib/jpan/pull/111)
- Added Scenario builder for unit tests. [#112](https://github.com/scionproto-contrib/jpan/pull/112)
- Path construction fixes: [#104](https://github.com/scionproto-contrib/jpan/pull/104)
  - Support shortcut and on-path detection during path construction
  - Path lists are ordered by hop count
  - Path lists contain no duplicates
  - Fixed MTU calculations for link level MTU
  - Fixed some issues with IPv6 ASes
  - New option `EXPERIMENTAL_SCION_RESOLVER_MINIMIZE_REQUESTS`
- "Integration" test for scionproto "default". 
  [#114](https://github.com/scionproto-contrib/jpan/pull/114)
- Improved path duplication filtering.
  [#117](https://github.com/scionproto-contrib/jpan/pull/117)
- Added environment variable / property for DNS search domain.
  [#118](https://github.com/scionproto-contrib/jpan/pull/118)
- New SCMP API: [#119](https://github.com/scionproto-contrib/jpan/pull/119) 
  - separate ScmpSender/ScmpResponder
  - non-blocking ScmpSenderAsync
  - deprecated old ScmpChannel
  
### Changed
- Clean up TODO and deprecation info. [#100](https://github.com/scionproto-contrib/jpan/pull/100) 
- Separate topo file parser [#103](https://github.com/scionproto-contrib/jpan/pull/103)
- BREAKING CHANGE: Changed argument and return type of `setScmpErrorListener()` in 
  `ScionDatagramChannel` and `ScmpChannel` to `Scmp.ErrorMessage`. 
  [#124](https://github.com/scionproto-contrib/jpan/pull/124)
- 0.3.0 preparation. [#122](https://github.com/scionproto-contrib/jpan/pull/122)
  - Updated dependencies to latest versions

### Fixed
- Remove use of 0.0.0.0 and "::". [#103](https://github.com/scionproto-contrib/jpan/pull/103)
- Remove use of getHostName() in ScionAddress. [#106](https://github.com/scionproto-contrib/jpan/pull/106)
- SocketConcurrency test takes too long. [#108](https://github.com/scionproto-contrib/jpan/issues/108)
- Fixed useless error message when providing incorrect daemon address.
  Also: made port optional (default = 30255) [#114](https://github.com/scionproto-contrib/jpan/pull/114)
- Fixed SCMP packet loss on SCMP receive [#120](https://github.com/scionproto-contrib/jpan/pull/120)
- Fixed problem, with parsing IPv6 addresses in topo files 
  [123](https://github.com/scionproto-contrib/jpan/pull/123)

### Removed
- Removed some useless IP printing functions. 
  [#105](https://github.com/scionproto-contrib/jpan/pull/105)
- 0.3.0 preparation. [#122](https://github.com/scionproto-contrib/jpan/pull/122)
  - Removed deprecated code

## [0.2.0] - 2024-06-24

### Added
- SCMP echo responder [#78](https://github.com/scionproto-contrib/jpan/pull/78)
- Maven Java executor [#80](https://github.com/scionproto-contrib/jpan/pull/80)
- Dev environment setup hints doc [#82](https://github.com/scionproto-contrib/jpan/pull/82)
- Added SCION_GETTING_STARTED.md [#59](https://github.com/scionproto-contrib/jpan/pull/59)

### Changed
- Some API changes: [#67](https://github.com/scionproto-contrib/jpan/pull/67)
  - Rename `DatagramChannel` to `ScionDatagramChannel`
  - Rename `DatagramSocket` to `ScionDatagramSopcketl` and move it to main package
  - Rename `ScionSocketOptions`  starting with `SN_` to `SCION_`
- SCMP API changes. [#71](https://github.com/scionproto-contrib/jpan/pull/71)
- **BREAKING CHANGE**: `DatagramChannel.receive()` returns a subclass of `InetSocketAddress` 
  [#86](https://github.com/scionproto-contrib/jpan/pull/86) 
- Internal cleanup. [#88](https://github.com/scionproto-contrib/jpan/pull/88)
- Deprecated `getPaths(InetSocketAddress)` because it wasn't clear that it did a SCION lookup. 
  [#89](https://github.com/scionproto-contrib/jpan/pull/89)
- **BREAKING CHANGE**: `ScionDatagramChannel.send(buffer, path)` returns `int`.
  [#92](https://github.com/scionproto-contrib/jpan/pull/92)
- **BREAKING CHANGE**: Path metadata has been moved to `PathMetadata`.
  [#93](https://github.com/scionproto-contrib/jpan/pull/93)
- **BREAKING CHANGE**: `receive()` returns `ScionSocketAddress`; `ResponseAddress` and 
  `ResponsePath` are removed from from public API.
  [#94](https://github.com/scionproto-contrib/jpan/pull/94)
- **BREAKING CHANGE**: removed `RequestPath` and `ScionAddress` from public API.
  [#95](https://github.com/scionproto-contrib/jpan/pull/95)
- Better error message for SCMP echo in local AS 
  [#96](https://github.com/scionproto-contrib/jpan/issues/96)

### Fixed
- Fixed locking and resizing of buffers. [#68](https://github.com/scionproto-contrib/jpan/pull/68)
- Fixed unhelpful error & log message when with topo file has wrong permissions.
  [#74](https://github.com/scionproto-contrib/jpan/issues/74)
- Topology file parser support for new "local" attribute.
  [#72](https://github.com/scionproto-contrib/jpan/issues/72)
- Fixed path lookup error when destination isn't reachable.
  [#70](https://github.com/scionproto-contrib/jpan/issues/70)
- Fixed internal raw path parsing and IP parsing.
  [#77](https://github.com/scionproto-contrib/jpan/pull/77)
- Improved bootstrap logging [#83](https://github.com/scionproto-contrib/jpan/pull/83)
- Fixed SCMP meta data reporting wrong remote port.
  [#79](https://github.com/scionproto-contrib/jpan/issues/79)

## [0.1.1] - 2024-05-10

### Fixed
- Fixed spurious CI failures, esp. Windows. [#61](https://github.com/tzaeschke/phtree-cpp/pull/61) 
- Fix SCM references in pom file + clean up. [#60](https://github.com/tzaeschke/phtree-cpp/pull/60) 
- DNS lookup caused by `InetAddress.getByName()`. 
  [#63](https://github.com/scionproto-contrib/jpan/pull/63)
- DNS lookup caused by `InetAddress.getHostName()`.
  [#64](https://github.com/scionproto-contrib/jpan/pull/64)
- JPAN renaming cleanup. [#65](https://github.com/scionproto-contrib/jpan/pull/65)
- Clean up PingPong framework + spurious CI failures. 
  [#62](https://github.com/tzaeschke/phtree-cpp/pull/62)
- Missing tests for "decimal:decimal" style ISD/AS codes.
  [#66](https://github.com/tzaeschke/phtree-cpp/pull/66)

## [0.1.0] - 2024-04-29

### Added
- Code coverage. [#11](https://github.com/scionproto-contrib/jpan/pull/11)
- Global JUnit callback for initial setup. THis allows setting global properties before centrally
  before running any tests.
  [#38](https://github.com/scionproto-contrib/jpan/pull/38)
- Support for `/etc/scion/hosts` and for OS search domains (e.g. `/etc/resolv.conf`). 
  [#40](https://github.com/scionproto-contrib/jpan/pull/40)
- CI builds for Windows and MacOS. [#41](https://github.com/scionproto-contrib/jpan/pull/41)
- Added support communicating with a dispatcher-endhost in the local AS, see 
  `DatagramChannel.configureRemoteDispatcher`. 
  [#46](https://github.com/scionproto-contrib/jpan/pull/46)
- Support for comments, multiple spaces and tabs in `/etc/scion/hosts`. 
  [#47](https://github.com/scionproto-contrib/jpan/pull/47)
- Added helper methods for `ScmpChannel` and `ScionUtil.toStringPath()`.
  [#48](https://github.com/scionproto-contrib/jpan/pull/48),
- Demo cleanup an new `ScmpShowpathsDemo`.
  [#49](https://github.com/scionproto-contrib/jpan/pull/49)
- Channel demo cleanup. [#52](https://github.com/scionproto-contrib/jpan/pull/52)
- Address/ISD/AS caching. [#54](https://github.com/scionproto-contrib/jpan/pull/54)
- `DatagramSocket` [#31](https://github.com/scionproto-contrib/jpan/pull/31)
- `setOverrideSourceAddress()` [#58](https://github.com/scionproto-contrib/jpan/pull/58)
  
### Changed
- BREAKING CHANGE: Changed maven artifactId to "client"
  [#9](https://github.com/scionproto-contrib/jpan/pull/9)
- BREAKING CHANGE: SCMP refactoring, renamed several SCMP related classes.
  [#14](https://github.com/scionproto-contrib/jpan/pull/14), 
  [#15](https://github.com/scionproto-contrib/jpan/pull/15),
  [#17](https://github.com/scionproto-contrib/jpan/pull/17),
  [#19](https://github.com/scionproto-contrib/jpan/pull/19),
  [#20](https://github.com/scionproto-contrib/jpan/pull/21)
- BREAKING CHANGE:`ScionService` instances created via `Scion.newXYZ`
  will not be considered by `Scion.defaultService()`. Also, `DatagramChannel.getService()`
  does not create a service if none exists.
  [#18](https://github.com/scionproto-contrib/jpan/pull/18)
- Doc cleanup
  [#22](https://github.com/scionproto-contrib/jpan/pull/22)
- BREAKING CHANGE: `getCurrentPath()` renamed to `getConnectionPath()`
  [#30](https://github.com/scionproto-contrib/jpan/pull/30)
- Cleaned up `MultiMap` utility class 
  [#34](https://github.com/scionproto-contrib/jpan/pull/34)
- Cleaned up `DatagramChannel`: Fixed connect()/disconnect(), improved concurrency,
  fixed buffer resizing wrt MTU, general clean up.
  [#35](https://github.com/scionproto-contrib/jpan/pull/35)
- **BREAKING CHANGE**: Renamed project to `jpan`. 
  [#43](https://github.com/scionproto-contrib/jpan/pull/43),
  [#45](https://github.com/scionproto-contrib/jpan/pull/45)
- **BREAKING CHANGE**: `Path` now returns `InetAddress` instead of `byte[]`
  [#44](https://github.com/scionproto-contrib/jpan/pull/44)
- BREAKING CHANGE: Changed `Path` API: destination->remote and source->local
  [#55](https://github.com/scionproto-contrib/jpan/pull/55)

### Fixed
- Fixed: SCMP problem when pinging local AS.
  [#16](https://github.com/scionproto-contrib/jpan/pull/16),
- Fixed SCMP timeout and error handling (IOExceptions + SCMP errors).
  [#13](https://github.com/scionproto-contrib/jpan/pull/13)
- CI (only) failures on JDK 8. [#10](https://github.com/scionproto-contrib/jpan/pull/10)
- Sporadic CI (only) failures. [#12](https://github.com/scionproto-contrib/jpan/pull/12)
- Small fixes for 0.1.0 release. [#32](https://github.com/scionproto-contrib/jpan/pull/32)
- Fix NPE after 2nd send() in unconnected channel + cleanup. 
  [#33](https://github.com/scionproto-contrib/jpan/pull/33)
- Fixed traffic class not set. [#36](https://github.com/scionproto-contrib/jpan/pull/36)
- Fixed handling of channel options. [#37](https://github.com/scionproto-contrib/jpan/pull/37)
- Merged SCION_DAEMON_HOST and SCION_DAEMON_PORT into a single SCION_DAEMON property.
  [#39](https://github.com/scionproto-contrib/jpan/pull/39)
- Some cleanup on to hosts file parser. [#42](https://github.com/scionproto-contrib/jpan/pull/42)
- Added proper error when ports 30255 or 31000 are in use when running tests
  [#50](https://github.com/scionproto-contrib/jpan/pull/50)
- Fix `Unsupported platform: protoc-3.11.4-osx-aarch_64.exe.`
  [#53](https://github.com/scionproto-contrib/jpan/pull/53)
- Fixed spurious CI failure and SimpleCache packet name.
  [#55](https://github.com/scionproto-contrib/jpan/pull/55)

### Removed
- Removed all code related to DatagramSockets
  [#21](https://github.com/scionproto-contrib/jpan/pull/21)


## [0.1.0-ALPHA] - 2024-02-01

### Added
- `DatagramSocket` [#7](https://github.com/scionproto-contrib/jpan/pull/7)
- `Path`, `RequestPath`, `ResponsePath` [#7](https://github.com/scionproto-contrib/jpan/pull/7)
- `Scion`, `ScionService` [#7](https://github.com/scionproto-contrib/jpan/pull/7)
- `ScmpChannel` for SCMP [#7](https://github.com/scionproto-contrib/jpan/pull/7)

### Changed
- Nothing

### Fixed
- Nothing

### Removed
- Nothing

[Unreleased]: https://github.com/scionproto-contrib/jpan/compare/v0.8.2...HEAD
[0.8.2]: https://github.com/scionproto-contrib/jpan/compare/v0.8.1...v0.8.2
[0.8.1]: https://github.com/scionproto-contrib/jpan/compare/v0.8.0...v0.8.1
[0.8.0]: https://github.com/scionproto-contrib/jpan/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/scionproto-contrib/jpan/compare/v0.6.1...v0.7.0
[0.6.1]: https://github.com/scionproto-contrib/jpan/compare/v0.6.0...v0.6.1
[0.6.0]: https://github.com/scionproto-contrib/jpan/compare/v0.5.0...v0.6.0
[0.5.3]: https://github.com/scionproto-contrib/jpan/compare/v0.5.2...v0.5.3
[0.5.2]: https://github.com/scionproto-contrib/jpan/compare/v0.5.1...v0.5.2
[0.5.1]: https://github.com/scionproto-contrib/jpan/compare/v0.5.0...v0.5.1
[0.5.0]: https://github.com/scionproto-contrib/jpan/compare/v0.4.1...v0.5.0
[0.4.1]: https://github.com/scionproto-contrib/jpan/compare/v0.4.0...v0.4.1
[0.4.0]: https://github.com/scionproto-contrib/jpan/compare/v0.3.0...v0.4.0
[0.3.1]: https://github.com/scionproto-contrib/jpan/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/scionproto-contrib/jpan/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/scionproto-contrib/jpan/compare/v0.1.1...v0.2.0
[0.1.1]: https://github.com/scionproto-contrib/jpan/compare/v0.1.0...v0.1.1
[0.1.0]: https://github.com/scionproto-contrib/jpan/compare/v0.1.0-ALPHA...v0.1.0
[0.1.0-ALPHA]: https://github.com/scionproto-contrib/jpan/compare/init_root_commit...v0.1.0-ALPHA
