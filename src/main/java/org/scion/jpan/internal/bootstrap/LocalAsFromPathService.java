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
  public static List<LocalAS> create(
      String pathService, SnapTokenSource tokenSource, TrcStore trcStore) {
    List<LocalAS> localASList = new ArrayList<>();

    List<LocalAS.ServiceNode> snList = getServiceNodeList(pathService);
    String token = tokenSource == null ? null : tokenSource.getToken();
    QueryResult result = query(snList, pathService, token);
    Underlays.ListUnderlaysResponse u = result.response;

     if (u.hasSnap() && Config.isUnderlaySnapAllowed()) {
      localASList.addAll(createSnaps(u.getSnap(), snList, result, tokenSource, trcStore));
      // Also add UDP as fallback if possible and if it was not added before
//      if (u.hasUdp() && (localASList.isEmpty() || localASList.get(0).isSnap())) {
//        localASList.add(createUdp(u, snList, tokenSource, trcStore));
//      }



      // TODO port ranges
      // TODO get API version

    }

    // The endhost API advertised no (usable) SNAP, but a SNAP control service is configured
    // explicitly: use that one, see SnapControlClient.create().
    if (Config.isUnderlaySnapAllowed()
        && Config.hasSnapControlPlaneAddress()
        && localASList.stream().noneMatch(LocalAS::isSnap)) {
      localASList.add(createSnapFromExplicitConfig(u, snList, tokenSource, trcStore));
    }

    if (u.hasUdp() && Config.isUnderlayUdpAllowed()) {
      localASList.add(createUdp(u, snList, tokenSource, trcStore));
    }

    if (localASList.isEmpty()) {
      throw new ScionRuntimeException(
          "No usable underlay: endhost API returned no UDP routers and no usable SNAP entry");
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
   * @throws ScionRuntimeException if the addresses are ignored, but SNAP is required and no SNAP
   *     control service is configured explicitly
   */
  static List<LocalAS> createSnaps(Underlays.SnapUnderlay u,
                                   List<LocalAS.ServiceNode> snList,
                                   QueryResult result,
                                   SnapTokenSource tokenSource,
                                   TrcStore trcStore) {
    List<LocalAS> snaps = new ArrayList<>();
    for (Underlays.Snap snap : u.getSnapsList()) {
      LOG.debug(
              "ListUnderlays snap node: address={} isd_ases={}",
              snap.getAddress(),
              snap.getIsdAsesList());
      snaps.add(createSnap(snap, snList, tokenSource, trcStore));
    }
    if (snaps.isEmpty()) {
      LOG.debug("ListUnderlays snap field present but snap list is empty");
    } else if (!HttpEndpoint.isSecure(result.baseUrl)) {
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
        LOG.warn("SNAP underlay preferred but endhost API advertised no usable SNAP entry");
      }
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP
              && !Config.hasSnapControlPlaneAddress()) {
        throw new ScionRuntimeException(
                "SNAP is required, but the SNAP control addresses of the endhost API "
                        + result.baseUrl
                        + " are ignored because it does not use https. Use an https endhost API or set the"
                        + " SNAP control service explicitly ("
                        + Constants.ENV_SNAP_CONTROL_PLANE
                        + " / "
                        + Constants.PROPERTY_SNAP_CONTROL_PLANE
                        + ").");
      }
      LOG.warn("Ignoring SNAP control addresses from insecure (non-https) endhost API {}", result.baseUrl);
      return Collections.emptyList();
    }
    return snaps;
  }

  private static LocalAS createSnap(
          Underlays.Snap snap,
          List<LocalAS.ServiceNode> snList,
          SnapTokenSource tokenSource,
          TrcStore trcStore) {
    List<Long> isdAs = snap.getIsdAsesList().stream().distinct().collect(Collectors.toList());
    if (isdAs.isEmpty()) {
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
        LOG.warn("SNAP underlay preferred but endhost API advertised no usable SNAP entry");
      }
    }
    return
            new LocalAS(
                    LocalAS.Type.SNAP,
                    isdAs,
                    false, // TODO?
                    1200, // TODO
                    LocalAS.DispatcherPortRange.createAll(), // TODO
                    snList,
                    Collections.emptyList(),
                    Collections.emptyList(),
                    //getSnapControlAddresses(u, result.baseUrl),
                    Collections.singletonList(snap.getAddress()),
                    tokenSource,
                    trcStore);
  }

  /**
   * A SNAP LocalAS for an explicitly configured SNAP control service. Its control addresses are
   * empty because SnapControlClient.create() uses the configured address. The ISD-ASes are taken
   * from the UDP underlay, if there is one.
   */
  private static LocalAS createSnapFromExplicitConfig(
      Underlays.ListUnderlaysResponse u,
      List<LocalAS.ServiceNode> snList,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    LOG.info(
        "Endhost API advertised no usable SNAP entry, using explicitly configured SNAP control"
            + " service: {}",
        Config.getSnapControlPlaneAddress());
    List<Long> isdAs = u.hasUdp() ? getUdpIsdAsList(u.getUdp()) : new ArrayList<>();
    return new LocalAS(
        LocalAS.Type.SNAP,
        isdAs,
        false, // TODO?
        1200, // TODO
        LocalAS.DispatcherPortRange.createAll(), // TODO
        snList,
        Collections.emptyList(),
        Collections.emptyList(),
        Collections.emptyList(),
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

  private static LocalAS createUdp(
      Underlays.ListUnderlaysResponse u,
      List<LocalAS.ServiceNode> snList,
      SnapTokenSource tokenSource,
      TrcStore trcStore) {
    Underlays.UdpUnderlay udp = u.getUdp();
    List<Long> isdAsList = getUdpIsdAsList(udp);
    int mtu =
        udp.getLocalAsesList().stream()
            .map(Underlays.LocalAs::getMtu)
            .min(Integer::compareTo)
            .orElse(1200); // TODO

    List<LocalAS.BorderRouter> brList = getBorderRouterList(udp);
    return new LocalAS(
        LocalAS.Type.E_API_UDP,
        isdAsList,
        false, // TODO?
        mtu, // TODO
        LocalAS.DispatcherPortRange.createAll(), // TODO
        snList,
        Collections.emptyList(),
        brList,
        Collections.emptyList(), // TODO remove "",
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
   * @deprecated
   */
  @Deprecated // TODO remove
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
