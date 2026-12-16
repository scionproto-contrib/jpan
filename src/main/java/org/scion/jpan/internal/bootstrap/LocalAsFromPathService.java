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
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.internal.util.ProtoHttp;
import org.scion.jpan.proto.endhost.Underlays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Get topology info from a path service. */
public class LocalAsFromPathService {

  private static final Logger LOG = LoggerFactory.getLogger(LocalAsFromPathService.class.getName());

  // TODO The endhost API does not advertise an MTU for SNAP.
  private static final int DEFAULT_MTU = 1200;

  private LocalAsFromPathService() {}

  /** Like {@link #create(String, SnapTokenSource, SnapTokenSource, TrcStore)}, without token. */
  public static List<LocalAS> create(String pathService, TrcStore trcStore) {
    return create(pathService, null, null, trcStore);
  }

  /**
   * @param pathService one or more path service addresses, separated by ';'
   * @param tokenSource source of the token for the query and the SNAP entries; {@code null} if
   *     there is none.
   * @param udpTokenSource source of the token for the UDP entry; {@code null} if there is none.
   * @param trcStore TRC store
   * @return the entries for the underlay types of the configured underlay mode, in order of
   *     preference
   * @throws ScionRuntimeException if the endhost API is unreachable or offers no usable entry
   */
  public static List<LocalAS> create(
      String pathService,
      SnapTokenSource tokenSource,
      SnapTokenSource udpTokenSource,
      TrcStore trcStore) {
    List<LocalAS.ServiceNode> snList = getServiceNodeList(pathService);
    String token = tokenSource == null ? null : tokenSource.getToken();
    QueryResult result = query(snList, pathService, token);
    Underlays.ListUnderlaysResponse u = result.response;

    List<LocalAS> localASList = new ArrayList<>();
    for (Config.UnderlayType type : Config.getUnderlayTypes()) {
      switch (type) {
        case SNAP:
          localASList.addAll(
              Config.hasSnapControlPlaneAddress()
                  ? createSnapFromExplicitConfig(u, snList, tokenSource, trcStore)
                  : createSnaps(u.getSnap(), snList, result.baseUrl, tokenSource, trcStore));
          break;
        case UDP:
          if (hasUdpRouters(u)) {
            localASList.add(createUdp(u.getUdp(), snList, udpTokenSource, trcStore));
          }
          break;
      }
    }

    // TODO port ranges
    // TODO get API version

    if (localASList.isEmpty()) {
      throw new ScionRuntimeException(
          "No usable underlay: endhost API "
              + result.baseUrl
              + " advertised no usable entry for underlay mode "
              + Config.getUnderlayMode());
    }
    return localASList;
  }

  /**
   * SNAP control addresses from an insecure endhost API (plain http to a non-loopback address) are
   * ignored: an on-path attacker could replace them with its own server, which would receive the
   * SNAP token.
   *
   * @return one SNAP LocalAS per advertised SNAP node that has an ISD-AS
   * @throws ScionRuntimeException if the addresses are ignored, but SNAP is required
   */
  static List<LocalAS> createSnaps(
      Underlays.SnapUnderlay u,
      List<LocalAS.ServiceNode> snList,
      String baseUrl,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    if (u.getSnapsCount() > 0 && !HttpEndpoint.isSecure(baseUrl)) {
      if (Config.isUnderlaySnapOnly()) {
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
    List<LocalAS> snaps = new ArrayList<>();
    for (Underlays.Snap snap : u.getSnapsList()) {
      List<Long> isdAs = snap.getIsdAsesList().stream().distinct().collect(Collectors.toList());
      if (isdAs.isEmpty()) {
        // Without ISD-AS, no paths could be found for it.
        LOG.warn("Ignoring SNAP node without ISD-AS: {}", snap.getAddress());
        continue;
      }
      LOG.debug("ListUnderlays snap node: address={} isd_ases={}", snap.getAddress(), isdAs);
      snaps.add(
          newLocalAS(
              LocalAS.Type.SNAP,
              isdAs,
              DEFAULT_MTU,
              snList,
              Collections.emptyList(),
              snap.getAddress(),
              tokenSource,
              trcStore));
    }
    return snaps;
  }

  /**
   * @return a SNAP LocalAS for the explicitly configured SNAP control service, with the ISD-ASes of
   *     the first advertised SNAP node, or else of the UDP underlay; empty if there are none.
   */
  private static List<LocalAS> createSnapFromExplicitConfig(
      Underlays.ListUnderlaysResponse u,
      List<LocalAS.ServiceNode> snList,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    String address = Config.getSnapControlPlaneAddress();
    List<Long> isdAs =
        u.getSnap().getSnapsList().stream()
            .map(snap -> snap.getIsdAsesList().stream().distinct().collect(Collectors.toList()))
            .filter(list -> !list.isEmpty())
            .findFirst()
            .orElseGet(
                () -> hasUdpRouters(u) ? getUdpIsdAsList(u.getUdp()) : Collections.emptyList());
    if (isdAs.isEmpty()) {
      LOG.warn("Ignoring explicitly configured SNAP control service {}: ISD-AS unknown", address);
      return Collections.emptyList();
    }
    LOG.info("Using explicitly configured SNAP control service: {}", address);
    return Collections.singletonList(
        newLocalAS(
            LocalAS.Type.SNAP,
            isdAs,
            DEFAULT_MTU,
            snList,
            Collections.emptyList(),
            address,
            tokenSource,
            trcStore));
  }

  private static LocalAS createUdp(
      Underlays.UdpUnderlay udp,
      List<LocalAS.ServiceNode> snList,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    int mtu =
        udp.getLocalAsesList().stream()
            .map(Underlays.LocalAs::getMtu)
            .min(Integer::compareTo)
            .orElse(DEFAULT_MTU);
    return newLocalAS(
        LocalAS.Type.E_API_UDP,
        getUdpIsdAsList(udp),
        mtu,
        snList,
        getBorderRouterList(udp),
        null,
        tokenSource,
        trcStore);
  }

  /** A UDP underlay without routers cannot be used, e.g. an empty "udp" field. */
  private static boolean hasUdpRouters(Underlays.ListUnderlaysResponse u) {
    return u.hasUdp() && u.getUdp().getRoutersCount() > 0;
  }

  private static List<Long> getUdpIsdAsList(Underlays.UdpUnderlay udp) {
    List<Long> isdAsList =
        udp.getLocalAsesList().stream()
            .map(Underlays.LocalAs::getIsdAs)
            .distinct()
            .collect(Collectors.toList());
    if (isdAsList.isEmpty()) {
      // Fallback
      isdAsList.addAll(
          udp.getRoutersList().stream()
              .map(Underlays.Router::getIsdAs)
              .distinct()
              .collect(Collectors.toList()));
    }
    return isdAsList;
  }

  private static LocalAS newLocalAS(
      LocalAS.Type type,
      List<Long> isdAs,
      int mtu,
      List<LocalAS.ServiceNode> snList,
      List<LocalAS.BorderRouter> borderRouters,
      String snapControlAddress,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    return new LocalAS(
        type,
        isdAs,
        false, // TODO isCoreAs
        mtu,
        LocalAS.DispatcherPortRange.createAll(), // TODO port ranges
        snList,
        Collections.emptyList(),
        borderRouters,
        snapControlAddress,
        tokenSource,
        trcStore);
  }

  private static List<LocalAS.ServiceNode> getServiceNodeList(String pathServiceAddresses) {
    List<LocalAS.ServiceNode> list = new ArrayList<>();
    String[] addresses = pathServiceAddresses.split(";");
    for (String address : addresses) {
      list.add(new LocalAS.ServiceNode("path service", address));
    }
    return list;
  }

  private static List<LocalAS.BorderRouter> getBorderRouterList(Underlays.UdpUnderlay u) {
    List<LocalAS.BorderRouter> list = new ArrayList<>();
    for (Underlays.Router r : u.getRoutersList()) {
      if (r.getIsdAs() == 0) {
        // Border routers are looked up by ISD-AS and interface ID, so paths through this router
        // will not find it.
        LOG.error(
            "ListUnderlays: router {} has no ISD-AS, paths via its interfaces {} will fail",
            r.getAddress(),
            r.getInterfacesList());
      }
      LocalAS.BorderRouter br = new LocalAS.BorderRouter(r.getAddress(), r.getIsdAs());
      for (Integer i : r.getInterfacesList()) {
        br.addInterface(i);
      }
      list.add(br);
    }
    return list;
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
    ProtoHttp.ProtoResponse response =
        ProtoHttp.postWithHeaders(
            ProtoHttp.newClient(),
            baseUrl + "/scion.endhost.v1.UnderlayService/ListUnderlays",
            Underlays.ListUnderlaysRequest.getDefaultInstance().toByteArray(),
            ProtoHttp.tokenIfSecure(baseUrl, apiAuthToken));
    EndhostApiVersion version =
        EndhostApiVersion.parse(1, response.getHeader(EndhostApiVersion.HEADER));
    String serverVersion = response.getHeader(EndhostApiVersion.SERVER_VERSION_HEADER);
    LOG.info(
        "Endhost API at {}: API version {}, server version {}",
        baseUrl,
        version,
        serverVersion == null ? "unknown" : serverVersion);
    return new QueryResult(
        Underlays.ListUnderlaysResponse.newBuilder().mergeFrom(response.getBody()).build(),
        baseUrl,
        version);
  }

  private static final class QueryResult {
    final Underlays.ListUnderlaysResponse response;
    // The endhost API that sent the response.
    final String baseUrl;
    // The API version that the endhost API reported.
    final EndhostApiVersion version;

    QueryResult(
        Underlays.ListUnderlaysResponse response, String baseUrl, EndhostApiVersion version) {
      this.response = response;
      this.baseUrl = baseUrl;
      this.version = version;
    }
  }
}
