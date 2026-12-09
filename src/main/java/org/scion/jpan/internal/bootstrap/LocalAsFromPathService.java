// Copyright 2026 ETH Zurich
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package org.scion.jpan.internal.bootstrap;

import java.io.IOException;
import java.util.*;
import java.util.stream.Collectors;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.snap.SnapTokenSource;
import org.scion.jpan.internal.snap.SnapUnderlayProvider;
import org.scion.jpan.internal.udp.DispatcherPortRange;
import org.scion.jpan.internal.udp.UdpUnderlayProvider;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.internal.util.ProtoHttp;
import org.scion.jpan.proto.endhost.Underlays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Get topology info from a path service. */
public class LocalAsFromPathService {

  private static final Logger LOG = LoggerFactory.getLogger(LocalAsFromPathService.class.getName());

  private LocalAsFromPathService() {}

  /**
   * @param pathService one or more path service addresses, separated by ';'
   * @param tokenSource source of the SNAP auth token; {@code null} if there is none.
   * @param trcStore TRC store
   */
  public static BootstrapResult create(
      String pathService, SnapTokenSource tokenSource, TrcStore trcStore) {
    List<LocalAS.ServiceNode> snList = getServiceNodeList(pathService);
    String token = tokenSource == null ? null : tokenSource.getToken();
    QueryResult result = query(snList, pathService, token);
    Underlays.ListUnderlaysResponse u = result.response;

    UdpUnderlayProvider udp = null;
    List<Long> udpIsdAs = Collections.emptyList();
    if (u.hasUdp() && u.getUdp().getRoutersCount() > 0) {
      udpIsdAs =
          u.getUdp().getRoutersList().stream()
              .map(Underlays.Router::getIsdAs)
              .distinct()
              .collect(Collectors.toList());
      // TODO port range
      udp =
          new UdpUnderlayProvider(
              udpIsdAs, getBorderRouterList(u), DispatcherPortRange.createAll());
    }

    List<SnapUnderlayProvider> snaps =
        Config.isUnderlaySnapAllowed()
            ? getSnapUnderlays(u, result.baseUrl, udpIsdAs, tokenSource)
            : Collections.emptyList();
    if (snaps.isEmpty()) {
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
        LOG.warn("SNAP underlay preferred but endhost API advertised no usable SNAP entry");
      }
      if (udp == null) {
        throw new ScionRuntimeException(
            "No usable underlay: endhost API returned no UDP routers and no usable SNAP entry");
      }
    }

    // The control plane serves all ISD/ASes of all underlays. Note that the SNAP AS may be
    // different from the expected local AS of a local ISP.
    Set<Long> allIsdAses = new LinkedHashSet<>(udpIsdAs);
    snaps.forEach(snap -> allIsdAses.addAll(snap.getLocalIsdAses()));
    LocalAS localAS =
        new LocalAS(
            new ArrayList<>(allIsdAses),
            false, // TODO?
            1200, // TODO
            snList,
            Collections.emptyList(),
            tokenSource,
            trcStore);
    return new BootstrapResult(localAS, udp, snaps);
  }

  /**
   * @return one underlay for the explicitly configured SNAP control service, or else one for each
   *     SNAP that the endhost API advertised, in order of preference.
   */
  private static List<SnapUnderlayProvider> getSnapUnderlays(
      Underlays.ListUnderlaysResponse u,
      String baseUrl,
      List<Long> udpIsdAs,
      SnapTokenSource tokenSource) {
    List<SnapUnderlayProvider> snaps = new ArrayList<>();
    if (Config.hasSnapControlPlaneAddress()) {
      String explicit = Config.getSnapControlPlaneAddress();
      LOG.info("Using explicitly defined SNAP control service: {}", explicit);
      // We don't know which ISD/ASes it serves. Use those of the first advertised SNAP.
      List<Long> isdAses =
          u.hasSnap() && u.getSnap().getSnapsCount() > 0
              ? getIsdAses(u.getSnap().getSnaps(0), udpIsdAs)
              : udpIsdAs;
      if (isdAses.isEmpty()) {
        LOG.warn("Ignoring SNAP control service {}: no ISD/AS is known for it", explicit);
      } else {
        snaps.add(
            new SnapUnderlayProvider(Collections.singletonList(explicit), isdAses, tokenSource));
      }
      return snaps;
    }
    // Entries that serve the same ISD/ASes are backups of each other: they form one underlay, and
    // its control services are tried in order.
    Map<Set<Long>, List<String>> groups = new LinkedHashMap<>();
    for (Underlays.Snap snap : getSnapEntries(u, baseUrl)) {
      List<Long> isdAses = getIsdAses(snap, udpIsdAs);
      if (isdAses.isEmpty()) {
        LOG.warn("Ignoring SNAP {}: it advertises no ISD/AS", snap.getAddress());
      } else {
        Set<Long> key = new LinkedHashSet<>(isdAses);
        groups.computeIfAbsent(key, k -> new ArrayList<>()).add(snap.getAddress());
      }
    }
    for (Map.Entry<Set<Long>, List<String>> e : groups.entrySet()) {
      snaps.add(new SnapUnderlayProvider(e.getValue(), new ArrayList<>(e.getKey()), tokenSource));
    }
    return snaps;
  }

  /** The ISD/ASes of a SNAP, or those of the UDP underlay if the SNAP advertises none. */
  private static List<Long> getIsdAses(Underlays.Snap snap, List<Long> udpIsdAs) {
    if (snap.getIsdAsesCount() == 0) {
      return udpIsdAs;
    }
    return snap.getIsdAsesList().stream().distinct().collect(Collectors.toList());
  }

  private static List<LocalAS.ServiceNode> getServiceNodeList(String pathServiceAddresses) {
    List<LocalAS.ServiceNode> list = new ArrayList<>();
    String[] addresses = pathServiceAddresses.split(";");
    for (String address : addresses) {
      list.add(new LocalAS.ServiceNode("path service", address));
    }
    return list;
  }

  private static List<UdpUnderlayProvider.BorderRouter> getBorderRouterList(
      Underlays.ListUnderlaysResponse u) {
    List<UdpUnderlayProvider.BorderRouter> list = new ArrayList<>();
    for (Underlays.Router r : u.getUdp().getRoutersList()) {
      UdpUnderlayProvider.BorderRouter br = new UdpUnderlayProvider.BorderRouter(r.getAddress());
      for (Integer i : r.getInterfacesList()) {
        br.addInterface(i);
      }
      list.add(br);
    }
    return list;
  }

  /**
   * The SNAP control addresses of a response that was not authenticated (plain http to a
   * non-loopback address) are not used: an on-path attacker could replace them with a server of its
   * own, which would then receive the SNAP token and could hand out its own data plane key. An
   * explicitly configured SNAP control address is still used, see {@code getSnapUnderlays()}.
   *
   * @param baseUrl the URL of the endhost API that sent the response
   * @throws ScionRuntimeException if the addresses are ignored, but SNAP is required and no SNAP
   *     control service is configured explicitly
   */
  static List<Underlays.Snap> getSnapEntries(Underlays.ListUnderlaysResponse u, String baseUrl) {
    if (!u.hasSnap()) {
      LOG.debug("ListUnderlays response has no snap field");
      return Collections.emptyList();
    }
    List<Underlays.Snap> snaps = new ArrayList<>();
    for (Underlays.Snap snap : u.getSnap().getSnapsList()) {
      LOG.debug(
          "ListUnderlays snap node: address={} isd_ases={}",
          snap.getAddress(),
          snap.getIsdAsesList());
      snaps.add(snap);
    }
    if (snaps.isEmpty()) {
      LOG.debug("ListUnderlays snap field present but snap list is empty");
    } else if (!HttpEndpoint.isSecure(baseUrl)) {
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP
          && !Config.hasSnapControlPlaneAddress()) {
        throw new ScionRuntimeException(
            "SNAP is required, but the SNAP control addresses of the endhost API "
                + baseUrl
                + " are ignored because it does not use https. Use an https endhost API or set the"
                + " SNAP control service explicitly ("
                + Constants.ENV_SNAP_CONTROL_PLANE
                + " / "
                + Constants.PROPERTY_SNAP_CONTROL_PLANE
                + ").");
      }
      LOG.warn("Ignoring SNAP control addresses from insecure (non-https) endhost API {}", baseUrl);
      return Collections.emptyList();
    }
    return snaps;
  }

  private static QueryResult query(
      List<LocalAS.ServiceNode> nodes, String in, String apiAuthToken) {
    for (LocalAS.ServiceNode node : nodes) {
      try {
        return query(node.getIpString(), apiAuthToken);
      } catch (IOException | IllegalArgumentException e) {
        LOG.warn("Error contacting path service {}: {}", node.getIpString(), e.toString());
      }
    }
    LOG.error("Path services unreachable: {}", in);
    throw new ScionRuntimeException("Path services unreachable: " + in);
  }

  private static QueryResult query(String apiAddress, String apiAuthToken) throws IOException {
    String baseUrl = HttpEndpoint.normalizeBaseUrl(apiAddress, "http");
    byte[] response =
        ProtoHttp.post(
            ProtoHttp.newClient(),
            baseUrl + "/scion.endhost.v1.UnderlayService/ListUnderlays",
            Underlays.ListUnderlaysRequest.getDefaultInstance().toByteArray(),
            ProtoHttp.tokenIfSecure(baseUrl, apiAuthToken));
    return new QueryResult(
        Underlays.ListUnderlaysResponse.newBuilder().mergeFrom(response).build(), baseUrl);
  }

  private static final class QueryResult {
    final Underlays.ListUnderlaysResponse response;
    // The endhost API that sent the response.
    final String baseUrl;

    QueryResult(Underlays.ListUnderlaysResponse response, String baseUrl) {
      this.response = response;
      this.baseUrl = baseUrl;
    }
  }
}
