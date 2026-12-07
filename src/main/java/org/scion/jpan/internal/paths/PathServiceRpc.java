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

package org.scion.jpan.internal.paths;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import okhttp3.OkHttpClient;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.internal.util.ProtoHttp;
import org.scion.jpan.proto.endhost.Segments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PathServiceRpc {

  private static final Logger LOG = LoggerFactory.getLogger(PathServiceRpc.class.getName());

  private final List<PathService> services = new ArrayList<>();
  private final LocalAS localAS;
  // Shares the connection pool and dispatcher with the other control-plane clients.
  private final OkHttpClient httpClient = ProtoHttp.newClient();

  public static PathServiceRpc create(LocalAS localAS) {
    return new PathServiceRpc(localAS);
  }

  private PathServiceRpc(LocalAS localAS) {
    this.localAS = localAS;
    for (LocalAS.ServiceNode node : localAS.getControlServices()) {
      services.add(new PathService(node.getIpString()));
    }
  }

  public void close() {
    services.forEach(PathService::close);
  }

  public synchronized Segments.ListSegmentsResponse segments(long srcIA, long dstIA) {
    byte[] request =
        Segments.ListSegmentsRequest.newBuilder()
            .setSrcIsdAs(srcIA)
            .setDstIsdAs(dstIA)
            .build()
            .toByteArray();

    String error = "No control services found in topology";
    for (int i = 0; i < services.size(); i++) {
      PathService ps = services.get(0); // Always get the first one!
      ps.init();
      String baseUrl = HttpEndpoint.normalizeBaseUrl(ps.address, "http");
      String token = ProtoHttp.tokenIfSecure(baseUrl, localAS.getSnapTokenSource().getToken());
      try {
        byte[] response =
            ProtoHttp.post(
                httpClient, baseUrl + "/" + Config.getNApiSegmentServiceName(), request, token);
        return Segments.ListSegmentsResponse.newBuilder().mergeFrom(response).build();
      } catch (ProtoHttp.HttpStatusException e) {
        String msg = errorFor(e, srcIA, dstIA);
        if (msg != null) {
          LOG.info(msg);
          throw new ScionRuntimeException(msg);
        }
        error = handleError(ps, e);
      } catch (IOException e) {
        error = handleError(ps, e);
      }
    }

    throw new ScionRuntimeException(
        "Error while connecting to SCION network, no path service available: " + error);
  }

  /**
   * @return the message for an error that another path service would report as well, else null
   */
  private static String errorFor(ProtoHttp.HttpStatusException e, long srcIA, long dstIA) {
    String msg =
        "Error while requesting segments: "
            + ScionUtil.toStringIA(srcIA)
            + " -> "
            + ScionUtil.toStringIA(dstIA);
    if (e.getCode() == 400) {
      return msg + " -> BAD_REQUEST: " + e.getMessage();
    }
    if (e.getCode() == 500) {
      return msg + " -> INTERNAL_SERVER_ERROR -> failed (AS unreachable?): " + e.getMessage();
    }
    return null;
  }

  private String handleError(PathService ps, IOException e) {
    LOG.warn("Error connecting path service {}: {}", ps.address, e.getMessage());
    ps.close();
    // Move CS to end of list
    services.add(services.remove(0));
    return e.getMessage();
  }

  private static class PathService {
    private final String address;
    private boolean inUse;

    public PathService(String address) {
      this.address = address;
    }

    void init() {
      if (!inUse) {
        LOG.info("Bootstrapping with path service: {}", address);
        inUse = true;
      }
    }

    void close() {
      inUse = false;
    }
  }
}
