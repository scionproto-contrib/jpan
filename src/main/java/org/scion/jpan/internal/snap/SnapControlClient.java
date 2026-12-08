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

package org.scion.jpan.internal.snap;

import com.google.protobuf.ByteString;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import okhttp3.OkHttpClient;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.internal.util.ProtoHttp;
import org.scion.jpan.proto.snap.ControlService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** SNAP control-plane client for Connect-RPC protobuf endpoints. */
public final class SnapControlClient {

  private static final String SERVICE_PATH = "/anapaya.snap.v1.SnapControl";
  private static final String GET_DP_PATH = "/GetSnapDataPlaneAddress";
  private static final String REGISTER_ID_PATH = "/RegisterSnapTunIdentity";

  private static final Logger LOG = LoggerFactory.getLogger(SnapControlClient.class.getName());

  private final OkHttpClient httpClient;
  private final String baseUrl;
  private final SnapTokenSource tokenSource;
  // Whether requests may be sent to baseUrl: only over https, or over http to a loopback address.
  private final boolean secureEndpoint;

  /**
   * @return clients for the explicitly configured SNAP control service, or else for all that the
   *     endhost API advertised, in order of preference; empty if there are none.
   */
  public static List<SnapControlClient> create(LocalAS localAS) {
    String explicit = Config.getSnapControlPlaneAddress();
    if (explicit != null && !explicit.isEmpty()) {
      LOG.info("Using explicitly defined SNAP control service: {}", explicit);
      return Collections.singletonList(
          new SnapControlClient(explicit, localAS.getSnapTokenSource()));
    }
    List<SnapControlClient> clients = new ArrayList<>();
    for (String address : localAS.getSnapControlAddresses()) {
      clients.add(new SnapControlClient(address, localAS.getSnapTokenSource()));
    }
    return clients;
  }

  /**
   * Like a list of path services: the first control service that answers is used.
   *
   * @param clients the clients, in order of preference
   * @return the data plane of the first client that returns one, or {@code null} if none does.
   */
  public static SnapDataPlane getDataPlane(List<SnapControlClient> clients) {
    for (SnapControlClient client : clients) {
      SnapDataPlane dataPlane = client.getDataPlane();
      if (dataPlane != null) {
        LOG.info(
            "SNAP mode enabled: control={} dataplane={} snap_tun_control={}",
            client.getUrl(),
            dataPlane.getAddress(),
            dataPlane.getSnapTunControlAddress());
        return dataPlane;
      }
    }
    return null;
  }

  /**
   * @param endpoint the control endpoint; "https://" is assumed if it has no scheme
   * @param tokenSource source of the SNAP auth token; {@code null} if there is none.
   */
  SnapControlClient(String endpoint, SnapTokenSource tokenSource) {
    this.tokenSource = tokenSource != null ? tokenSource : SnapTokenSource.ofStatic(null);
    this.baseUrl = HttpEndpoint.normalizeBaseUrl(endpoint, "https");
    this.secureEndpoint = HttpEndpoint.isSecure(baseUrl);
    if (!secureEndpoint) {
      LOG.warn("Insecure (non-https) SNAP control service will not be used: {}", baseUrl);
    }
    // Like the Rust client, the host (name or IP address) must match the server certificate.
    this.httpClient = ProtoHttp.newClient();
  }

  /**
   * @return the SNAP data plane details, or {@code null} if they could not be retrieved (the reason
   *     is logged).
   */
  public SnapDataPlane getDataPlane() {
    try {
      byte[] responseBytes =
          post(
              SERVICE_PATH + GET_DP_PATH,
              ControlService.GetSnapDataPlaneAddressRequest.getDefaultInstance().toByteArray());
      ControlService.GetSnapDataPlaneAddressResponse parsed =
          ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
              .mergeFrom(responseBytes)
              .build();
      InetSocketAddress dpAddress = parseAddress(parsed.getAddress());
      String snapTunControl = parsed.getSnapTunControlAddress();
      if (snapTunControl.isEmpty()) {
        // Like scion-sdk: without it, the client identity cannot be registered.
        throw new IOException("no snap-tun control address (the SNAP needs to be updated)");
      }
      if (!parsed.hasSnapStaticX25519()) {
        // Without it, no tunnel can be established.
        throw new IOException("no server static x25519 key");
      }
      byte[] serverStaticX25519 = parsed.getSnapStaticX25519().toByteArray();
      if (serverStaticX25519.length != 32) {
        throw new IOException("server static x25519 key must be 32 bytes");
      }
      return new SnapDataPlane(dpAddress, snapTunControl, serverStaticX25519, tokenSource);
    } catch (IOException | IllegalArgumentException e) {
      // Not an error in "auto" mode (UDP is used instead); in "snap" mode the caller throws.
      LOG.warn("SNAP GetSnapDataPlaneAddress failed: {}", e.toString());
      return null;
    }
  }

  /**
   * Registers the initiator's static key. The client does not contribute a PSK share (all zeros).
   * Like the Rust client, the PSK share of the response is ignored, see {@link NoiseHandshake}.
   */
  void registerSnapTunIdentity(byte[] initiatorStaticX25519) {
    if (initiatorStaticX25519 == null || initiatorStaticX25519.length != 32) {
      throw new IllegalArgumentException("initiator static key must be 32 bytes");
    }
    try {
      byte[] responseBytes =
          post(
              SERVICE_PATH + REGISTER_ID_PATH,
              ControlService.RegisterSnapTunIdentityRequest.newBuilder()
                  .setInitiatorStaticX25519(ByteString.copyFrom(initiatorStaticX25519))
                  .setPskShare(ByteString.copyFrom(new byte[32]))
                  .build()
                  .toByteArray());
      // Only checks that the response is well-formed.
      ControlService.RegisterSnapTunIdentityResponse.parseFrom(responseBytes);
    } catch (IOException e) {
      throw new ScionRuntimeException("SNAP RegisterSnapTunIdentity failed", e);
    }
  }

  private byte[] post(String path, byte[] requestBytes) throws IOException {
    if (!secureEndpoint) {
      // The request carries the SNAP token, and the response the data plane's key: neither may go
      // over plain http. The address may come from an unauthenticated (http) endhost API response.
      throw new IOException(
          "refusing to use insecure (non-https) SNAP control service: " + baseUrl);
    }
    return ProtoHttp.post(httpClient, baseUrl + path, requestBytes, tokenSource.getToken());
  }

  /**
   * @return the resolved IPv4 address of the data plane
   * @throws IllegalArgumentException if the address is malformed, cannot be resolved, or is not
   *     IPv4: the tunnel's channel is IPv4-only, and it could not reach such an address.
   */
  static InetSocketAddress parseAddress(String hostPort) {
    int split = hostPort.lastIndexOf(':');
    if (split <= 0 || split >= hostPort.length() - 1) {
      throw new IllegalArgumentException("invalid host:port address " + hostPort);
    }
    String host = hostPort.substring(0, split);
    int port = Integer.parseInt(hostPort.substring(split + 1));
    InetSocketAddress address = new InetSocketAddress(host, port);
    if (address.isUnresolved()) {
      throw new IllegalArgumentException("cannot resolve SNAP data plane address " + hostPort);
    }
    if (!(address.getAddress() instanceof Inet4Address)) {
      throw new IllegalArgumentException("SNAP data plane address is not IPv4: " + hostPort);
    }
    return address;
  }

  SnapTokenSource getTokenSource() {
    return tokenSource;
  }

  public String getUrl() {
    return baseUrl;
  }
}
