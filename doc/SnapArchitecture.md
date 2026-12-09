# SNAP architecture overview

SNAP tunnels SCION traffic through an encrypted UDP tunnel to a SNAP data plane. This document
describes the services involved and how JPAN bootstraps. The client-side tunnel is described in
[SnapChannelAbstraction.md](SnapChannelAbstraction.md).

## Services

| Service | RPCs | JPAN | Configuration |
|---|---|---|---|
| Authentication service (AA) | `AuthenticateByKey`: API key → SNAP token and optional discovery URL | `AAClient`, `SnapTokenSource` | `SCION_SNAP_AUTH_SERVICE`, `SCION_SNAP_AUTH_KEY` |
| Endhost API discovery | `GetEndhostApis`: list of endhost API addresses | `EndhostApiDiscoveryClient` | `SCION_SNAP_PS_DISCOVERY`, or the URL from the AA |
| Endhost API (path service) | `ListUnderlays`: UDP border routers and SNAP control nodes; `ListSegments`: path segments | `LocalAsFromPathService`, `PathServiceRpc` | `SCION_BOOTSTRAP_PATH_SERVICE` (`;`-separated, tried in order) |
| SNAP control | `GetSnapDataPlaneAddress`: data plane address, static key, snap-tun control address | `SnapControlClient` | `SCION_SNAP_CONTROL_PLANE`, or the first advertised SNAP control node |
| snap-tun control | `RegisterSnapTunIdentity`: registers the client's public key, returns a PSK share | `SnapIdentity` | from `GetSnapDataPlaneAddress` |
| SNAP data plane | UDP: Noise IK handshake (WireGuard-like), then encrypted SCION packets | `SnapTunnel` | from `GetSnapDataPlaneAddress` |

Each variable has a matching Java property, see `Constants`. The underlay mode
(`SCION_UNDERLAY_MODE`: `udp`, `snap` or `auto`) decides whether SNAP is used.

The SNAP token is sent as `Authorization: Bearer <token>` to the endhost API (`ListUnderlays`,
`ListSegments`), the SNAP control service and the snap-tun control service. The AA (which
authenticates with the API key in the request) and the endhost API discovery service get no token.
The endhost API receives the token only over https. The AA, the SNAP control and the snap-tun
control services must use https (plain http is accepted only for loopback addresses, e.g. for
tests); the control addresses may come from an unauthenticated endhost API response. HTTP
redirects are not followed.

## Bootstrap

`ScionService` uses SNAP only when bootstrapped via an endhost API. The SNAP token is either
explicit (`ScionService.Builder.snapApiToken()` or else `SCION_SNAP_AUTH_TOKEN`, never renewed) or
obtained from the AA with the API key (renewed before it expires; a rejected key is not retried).
The endhost API addresses are configured explicitly, or discovered via the configured discovery
URL, the one returned by the AA, or else (with an API key, like scion-sdk) the global discovery
service `https://discovery.scion.anapaya.net`.

```mermaid
sequenceDiagram
    participant App as JPAN
    participant AA as AA service
    participant Disc as Endhost API discovery
    participant EP as Endhost API
    participant SC as SNAP control
    participant TC as snap-tun control
    participant DP as SNAP data plane

    note over App,Disc: Once per ScionService (optional steps)
    App->>AA: AuthenticateByKey(apiKey)
    AA-->>App: token, [discovery URL]
    App->>Disc: GetEndhostApis()
    Disc-->>App: endhost API addresses

    note over App,SC: Once per ScionService
    App->>EP: ListUnderlays()
    EP-->>App: UDP routers, SNAP control nodes
    App->>SC: GetSnapDataPlaneAddress()
    SC-->>App: data plane address, static key, snap-tun control address

    note over App,TC: Before the first handshake, and after each token renewal
    App->>TC: RegisterSnapTunIdentity(public key)
    TC-->>App: PSK share

    note over App,DP: Per channel, repeated for rekeying
    App->>DP: handshake init
    DP-->>App: handshake response, assigned tunnel address

    note over App,DP: Per destination / per packet
    App->>EP: ListSegments()
    EP-->>App: path segments
    App->>DP: encrypted SCION packets
    DP--)App: encrypted SCION packets
```

The result of `GetSnapDataPlaneAddress` is a `SnapDataPlane`. It holds the client identity that all
tunnels of a SNAP underlay share. The identity is registered once, and again after each token
renewal.

Each SNAP underlay (`SnapUnderlayProvider`) groups the advertised SNAP control nodes that serve the
same ISD-ASes: they are backups of each other and are tried in order. SNAP nodes with different
ISD-ASes are separate underlays. An explicitly configured SNAP control plane replaces the
advertised nodes.

The default underlay of the service is selected when the service is created:
- Mode `snap`: the first SNAP underlay whose data plane can be retrieved. Creating the service
  fails if there is none, including when the service is bootstrapped by other means than an
  endhost API.
- Mode `auto`: like `snap`; if SNAP authentication, discovery or `GetSnapDataPlaneAddress` fails,
  the UDP underlay, with the ISD-AS of the UDP border routers.
- The data plane of another SNAP underlay is retrieved when the first channel uses it.
- A `GetSnapDataPlaneAddress` response without snap-tun control address counts as a failure, like
  in scion-sdk.

## Limitations

- A channel does not choose its SNAP underlay by destination ISD-AS: it uses the one that it was
  created with.
- The data plane is resolved once per SNAP underlay and not resolved again; a channel does not
  switch to a backup SNAP node once the data plane has been resolved.
