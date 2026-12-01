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
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.snap.SnapTokenSource;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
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
    if (tokenSource == null) {
      tokenSource = SnapTokenSource.ofStatic(null);
    }
    List<LocalAS.ServiceNode> snList = getServiceNodeList(pathService);
    Underlays.ListUnderlaysResponse u = query(snList, pathService, tokenSource.getToken());
    List<LocalAS.SnapControlNode> snapControlNodeList = getSnapControlNodes(u);

    if (Config.isUnderlaySnapAllowed()) {
      // Note that the SNAP AS may be different from the expected local AS of a local ISP.
      List<Long> snapIsdAses = getLocalIsdAsFromSnap(u);
      if (!snapIsdAses.isEmpty()) {
        List<LocalAS.BorderRouter> brList =
            u.hasUdp() ? getBorderRouterList(u) : Collections.emptyList();
        return new LocalAS(
            snapIsdAses,
            false,
            1200,
            LocalAS.DispatcherPortRange.createAll(),
            snList,
            Collections.emptyList(),
            brList,
            snapControlNodeList,
            tokenSource,
            trcStore);
      }
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
        LOG.warn("SNAP underlay preferred but endhost API advertised no usable SNAP entry");
      }
    }

    if (!u.hasUdp() || u.getUdp().getRoutersList().isEmpty()) {
      throw new ScionRuntimeException(
          "No usable underlay: endhost API returned no UDP routers and no usable SNAP entry");
    }
    List<Long> isdAs =
        u.getUdp().getRoutersList().stream()
            .map(Underlays.Router::getIsdAs)
            .distinct()
            .collect(Collectors.toList());
    List<LocalAS.BorderRouter> brList = getBorderRouterList(u);
    return new LocalAS(
        isdAs,
        false, // TODO?
        1200, // TODO
        LocalAS.DispatcherPortRange.createAll(), // TODO
        snList,
        Collections.emptyList(),
        brList,
        snapControlNodeList,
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

  private static List<LocalAS.SnapControlNode> getSnapControlNodes(
      Underlays.ListUnderlaysResponse u) {
    if (!u.hasSnap()) {
      LOG.debug("ListUnderlays response has no snap field");
      return Collections.emptyList();
    }
    List<LocalAS.SnapControlNode> snaps = new ArrayList<>();
    for (Underlays.Snap snap : u.getSnap().getSnapsList()) {
      LOG.debug(
          "ListUnderlays snap node: address={} isd_ases={}",
          snap.getAddress(),
          snap.getIsdAsesList());
      snaps.add(
          new LocalAS.SnapControlNode(snap.getAddress(), new ArrayList<>(snap.getIsdAsesList())));
    }
    if (snaps.isEmpty()) {
      LOG.debug("ListUnderlays snap field present but snap list is empty");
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

  private static Underlays.ListUnderlaysResponse query(
      List<LocalAS.ServiceNode> nodes, String in, String apiAuthToken) {
    for (LocalAS.ServiceNode node : nodes) {
      try {
        return query(node.getIpString(), apiAuthToken);
      } catch (IOException e) {
        LOG.warn("ERROR contacting path service: {}", node.getIpString());
      }
    }
    LOG.error("Path services unreachable: {}", in);
    throw new ScionRuntimeException("Path services unreachable: " + in);
  }

  private static Underlays.ListUnderlaysResponse query(String apiAddress, String apiAuthToken)
      throws IOException {
    OkHttpClient httpClient = new OkHttpClient();
    Underlays.ListUnderlaysRequest protoRequest =
        Underlays.ListUnderlaysRequest.newBuilder().build();
    RequestBody requestBody = RequestBody.create(protoRequest.toByteArray());

    String baseUrl = HttpEndpoint.normalizeBaseUrl(apiAddress, "http");
    Request.Builder requestBuilder =
        new Request.Builder()
            .url(baseUrl + "/scion.endhost.v1.UnderlayService/ListUnderlays")
            .addHeader("Content-type", "application/proto");
    if (apiAuthToken != null && !apiAuthToken.isEmpty()) {
      if (baseUrl.startsWith("https://")) {
        requestBuilder.addHeader("Authorization", "Bearer " + apiAuthToken);
      } else {
        // Never send the SNAP bearer token over a plaintext connection: an on-path observer
        // could capture and replay it against the endhost API.
        LOG.info("Not sending SNAP auth token to insecure (non-https) path service: {}", baseUrl);
      }
    }
    Request request =
        requestBuilder
            //            .addHeader("User-Agent", "OkHttp Bot")
            .post(requestBody)
            .build();

    try (Response response = httpClient.newCall(request).execute()) {
      ResponseBody body = response.body();
      if (!response.isSuccessful() || body == null) {
        throw new IOException("Unexpected code " + response.code() + ": " + response.message());
      }
      return Underlays.ListUnderlaysResponse.newBuilder().mergeFrom(body.bytes()).build();
    }
  }
}
