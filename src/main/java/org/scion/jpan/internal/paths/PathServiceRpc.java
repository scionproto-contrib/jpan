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
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.proto.endhost.Segments;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PathServiceRpc {

  private static final Logger LOG = LoggerFactory.getLogger(PathServiceRpc.class.getName());

  private final List<PathService> services = new ArrayList<>();
  private final LocalAS localAS;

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
    Segments.ListSegmentsRequest protoRequest =
        Segments.ListSegmentsRequest.newBuilder().setSrcIsdAs(srcIA).setDstIsdAs(dstIA).build();
    RequestBody requestBody = RequestBody.create(protoRequest.toByteArray());

    String error = "No control services found in topology";
    for (int i = 0; i < services.size(); i++) {
      PathService ps = services.get(0); // Always get the first one!
      ps.init();
      String baseUrl = HttpEndpoint.normalizeBaseUrl(ps.address, "http");
      Request.Builder requestBuilder =
          new Request.Builder()
              .url(baseUrl + "/" + Config.getNApiSegmentServiceName())
              .addHeader("Content-type", "application/proto");
      String apiAuthToken = localAS.getSnapTokenSource().getToken();
      if (apiAuthToken != null && !apiAuthToken.isEmpty()) {
        if (baseUrl.startsWith("https://")) {
          requestBuilder.addHeader("Authorization", "Bearer " + apiAuthToken);
        } else {
          // Never send the SNAP bearer token over a plaintext connection: an on-path observer
          // could capture and replay it against the control service.
          LOG.info(
              "Not sending SNAP auth token to insecure (non-https) control service: {}", baseUrl);
        }
      }
      Request request =
          requestBuilder
              //            .addHeader("User-Agent", "OkHttp Bot")
              .post(requestBody)
              .build();

      try (Response response = ps.httpClient.newCall(request).execute()) {
        ResponseBody body = response.body();
        if (!response.isSuccessful() || body == null) {
          String srcIsdAs = ScionUtil.toStringIA(srcIA);
          String dstIsdAs = ScionUtil.toStringIA(dstIA);
          String str = body != null ? body.string() : null;
          if (response.code() == 400) {
            String msg = "Error while requesting segments: " + srcIsdAs + " -> " + dstIsdAs;
            msg += " -> BAD_REQUEST: " + response.message();
            LOG.info(msg);
            throw new ScionRuntimeException(msg);
          }
          if (response.code() == 500) {
            String msg = "Error while requesting segments: " + srcIsdAs + " -> " + dstIsdAs;
            msg += " -> INTERNAL_SERVER_ERROR -> failed (AS unreachable?): " + response.message();
            LOG.info(msg);
            throw new ScionRuntimeException(msg);
          }

          LOG.warn(
              "While connecting path service {}: code={} msg={}", ps.address, response.code(), str);
          throw new IOException("Unexpected code " + response.code() + ": " + str);
        }
        return Segments.ListSegmentsResponse.newBuilder().mergeFrom(body.bytes()).build();
      } catch (IOException e) {
        error = e.getMessage();
        LOG.warn("Error connecting path service {}: {}", ps.address, error);
        ps.close();
        // Move CS to end of list
        services.add(services.remove(0));
      }
    }

    throw new ScionRuntimeException(
        "Error while connecting to SCION network, no path service available: " + error);
  }

  private static class PathService {
    private final String address;
    private OkHttpClient httpClient;

    public PathService(String address) {
      this.address = address;
    }

    void init() {
      if (httpClient != null) {
        return;
      }
      LOG.info("Bootstrapping with path service: {}", address);
      httpClient = new OkHttpClient();
    }

    void close() {
      if (httpClient != null) {
        httpClient.dispatcher().cancelAll();
        httpClient.connectionPool().evictAll();
        httpClient = null;
      }
    }
  }
}
