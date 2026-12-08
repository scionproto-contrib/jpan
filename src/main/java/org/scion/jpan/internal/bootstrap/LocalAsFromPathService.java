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

  private LocalAsFromPathService() {}

  /**
   * @param pathService one or more path service addresses, separated by ';'
   * @param tokenSource source of the SNAP auth token; {@code null} if there is none.
   * @param trcStore TRC store
   */
  public static LocalAS create(String pathService, SnapTokenSource tokenSource, TrcStore trcStore) {
    List<LocalAS.ServiceNode> snList = getServiceNodeList(pathService);
    String token = tokenSource == null ? null : tokenSource.getToken();
    QueryResult result = query(snList, pathService, token);
    Underlays.ListUnderlaysResponse u = result.response;

    // Note that the SNAP AS may be different from the expected local AS of a local ISP.
    List<Long> udpIsdAs =
        u.hasUdp()
            ? u.getUdp().getRoutersList().stream()
                .map(Underlays.Router::getIsdAs)
                .distinct()
                .collect(Collectors.toList())
            : Collections.emptyList();
    List<Long> isdAs =
        Config.isUnderlaySnapAllowed() ? getLocalIsdAsFromSnap(u) : Collections.emptyList();
    if (isdAs.isEmpty()) {
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
        LOG.warn("SNAP underlay preferred but endhost API advertised no usable SNAP entry");
      }
      if (udpIsdAs.isEmpty()) {
        throw new ScionRuntimeException(
            "No usable underlay: endhost API returned no UDP routers and no usable SNAP entry");
      }
      isdAs = udpIsdAs;
    }
    List<LocalAS.BorderRouter> brList =
        u.hasUdp() ? getBorderRouterList(u) : Collections.emptyList();
    return new LocalAS(
        isdAs,
        false, // TODO?
        1200, // TODO
        LocalAS.DispatcherPortRange.createAll(), // TODO
        snList,
        Collections.emptyList(),
        brList,
        getSnapControlAddresses(u, result.baseUrl),
        tokenSource,
        trcStore,
        udpIsdAs);
  }

  private static List<LocalAS.ServiceNode> getServiceNodeList(String pathServiceAddresses) {
    List<LocalAS.ServiceNode> list = new ArrayList<>();
    String[] addresses = pathServiceAddresses.split(";");
    for (String address : addresses) {
      list.add(new LocalAS.ServiceNode("path service", address));
    }
    return list;
  }

  private static List<LocalAS.BorderRouter> getBorderRouterList(Underlays.ListUnderlaysResponse u) {
    List<LocalAS.BorderRouter> list = new ArrayList<>();
    for (Underlays.Router r : u.getUdp().getRoutersList()) {
      LocalAS.BorderRouter br = new LocalAS.BorderRouter(r.getAddress());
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
   * explicitly configured SNAP control address is still used, see {@code
   * SnapControlClient.create()}.
   *
   * @param baseUrl the URL of the endhost API that sent the response
   * @throws ScionRuntimeException if the addresses are ignored, but SNAP is required and no SNAP
   *     control service is configured explicitly
   */
  static List<String> getSnapControlAddresses(Underlays.ListUnderlaysResponse u, String baseUrl) {
    if (!u.hasSnap()) {
      LOG.debug("ListUnderlays response has no snap field");
      return Collections.emptyList();
    }
    List<String> snaps = new ArrayList<>();
    for (Underlays.Snap snap : u.getSnap().getSnapsList()) {
      LOG.debug(
          "ListUnderlays snap node: address={} isd_ases={}",
          snap.getAddress(),
          snap.getIsdAsesList());
      snaps.add(snap.getAddress());
    }
    if (snaps.isEmpty()) {
      LOG.debug("ListUnderlays snap field present but snap list is empty");
    } else if (!HttpEndpoint.isSecure(baseUrl)) {
      String explicit = Config.getSnapControlPlaneAddress();
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP
          && (explicit == null || explicit.isEmpty())) {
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

  private static List<Long> getLocalIsdAsFromSnap(Underlays.ListUnderlaysResponse u) {
    if (!u.hasSnap() || u.getSnap().getSnapsCount() == 0) {
      return Collections.emptyList();
    }
    Underlays.Snap snap = u.getSnap().getSnaps(0);
    if (snap.getIsdAsesCount() == 0) {
      return Collections.emptyList();
    }
    return snap.getIsdAsesList().stream().distinct().collect(Collectors.toList());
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
