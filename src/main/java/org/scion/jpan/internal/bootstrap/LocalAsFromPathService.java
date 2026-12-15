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

  /**
   * Like {@link #create(String, SnapTokenSource, TrcStore, List)}, for the configured underlay
   * modes.
   */
  public static List<LocalAS> create(
      String pathService, SnapTokenSource tokenSource, TrcStore trcStore) {
    return create(pathService, tokenSource, trcStore, Config.getUnderlayMode());
  }

  /**
   * @param pathService one or more path service addresses, separated by ';'
   * @param tokenSource source of the SNAP auth token; {@code null} if there is none.
   * @param trcStore TRC store
   * @param modes the underlay modes to return entries for, in order of preference
   * @return the entries for the underlay modes, in the order of the modes
   * @throws ScionRuntimeException if the endhost API is unreachable or offers none of the modes
   */
  public static List<LocalAS> create(
      String pathService,
      SnapTokenSource tokenSource,
      TrcStore trcStore,
      List<Config.UnderlayMode> modes) {
    List<LocalAS.ServiceNode> snList = getServiceNodeList(pathService);
    String token = tokenSource == null ? null : tokenSource.getToken();
    QueryResult result = query(snList, pathService, token);
    Underlays.ListUnderlaysResponse u = result.response;

    List<LocalAS> localASList = new ArrayList<>();
    for (Config.UnderlayMode mode : modes) {
      switch (mode) {
        case SNAP:
          List<LocalAS> snaps =
              u.hasSnap()
                  ? createSnaps(u.getSnap(), snList, result.baseUrl, tokenSource, trcStore)
                  : Collections.emptyList();
          if (Config.hasSnapControlPlaneAddress()) {
            // SnapControlClient.create() uses the explicitly configured SNAP control service for
            // every SNAP entry, so one entry is enough. If the endhost API advertised no (usable)
            // SNAP, the ISD-AS is taken from the UDP underlay.
            snaps =
                snaps.isEmpty()
                    ? createSnapFromExplicitConfig(u, snList, tokenSource, trcStore)
                    : snaps.subList(0, 1);
          }
          localASList.addAll(snaps);
          break;
        case UDP:
          if (u.hasUdp()) {
            localASList.add(createUdp(u.getUdp(), snList, tokenSource, trcStore));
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
              + modes);
    }
    return localASList;
  }

  /**
   * The SNAP control addresses of a response that was not authenticated (plain http to a
   * non-loopback address) are not used: an on-path attacker could replace them with a server of its
   * own, which would then receive the SNAP token and could hand out its own data plane key. An
   * explicitly configured SNAP control address is still used, see {@code
   * SnapControlClient.create()}.
   *
   * @param baseUrl the URL of the endhost API that sent the response
   * @return one SNAP LocalAS per advertised SNAP node that has at least one ISD-AS
   */
  static List<LocalAS> createSnaps(
      Underlays.SnapUnderlay u,
      List<LocalAS.ServiceNode> snList,
      String baseUrl,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    if (u.getSnapsCount() > 0 && !HttpEndpoint.isSecure(baseUrl)) {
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
   * A SNAP LocalAS for an explicitly configured SNAP control service. Its control address is {@code
   * null} because SnapControlClient.create() uses the configured address. The ISD-ASes are taken
   * from the UDP underlay.
   *
   * @return the LocalAS, or an empty list if the endhost API advertised no UDP underlay, so the
   *     ISD-AS is unknown
   */
  private static List<LocalAS> createSnapFromExplicitConfig(
      Underlays.ListUnderlaysResponse u,
      List<LocalAS.ServiceNode> snList,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    List<Long> isdAs = u.hasUdp() ? getUdpIsdAsList(u.getUdp()) : Collections.emptyList();
    if (isdAs.isEmpty()) {
      LOG.warn("Ignoring explicitly configured SNAP control service: the ISD-AS is unknown");
      return Collections.emptyList();
    }
    LOG.info(
        "Endhost API advertised no usable SNAP entry, using explicitly configured SNAP control"
            + " service: {}",
        Config.getSnapControlPlaneAddress());
    return Collections.singletonList(
        newLocalAS(
            LocalAS.Type.SNAP,
            isdAs,
            DEFAULT_MTU,
            snList,
            Collections.emptyList(),
            null,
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
      LocalAS.BorderRouter br = new LocalAS.BorderRouter(r.getAddress());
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
