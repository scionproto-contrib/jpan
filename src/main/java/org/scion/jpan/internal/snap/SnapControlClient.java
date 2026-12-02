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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.regex.Pattern;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSession;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.proto.snap.ControlService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** SNAP control-plane client for Connect-RPC protobuf endpoints. */
public class SnapControlClient {

  private static final String SERVICE_PATH = "/anapaya.snap.v1.SnapControl";
  private static final String GET_DP_PATH = "/GetSnapDataPlaneAddress";
  private static final String REGISTER_ID_PATH = "/RegisterSnapTunIdentity";

  private static final Logger LOG = LoggerFactory.getLogger(SnapControlClient.class.getName());
  private static final HostnameVerifier DEFAULT_VERIFIER =
      HttpsURLConnection.getDefaultHostnameVerifier();
  private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

  // Shared by all SNAP HTTP clients (one per SNAP tunnel, plus AAClient): the connection pool and
  // the dispatcher hold the threads and idle connections, so they should not be created per
  // client. The clients themselves are built per use, so that they use the trust store that is
  // configured at that time.
  static final ConnectionPool CONNECTION_POOL = new ConnectionPool();
  static final Dispatcher DISPATCHER = new Dispatcher();

  private final OkHttpClient httpClient;
  private final String baseUrl;
  private final SnapTokenSource tokenSource;

  public static SnapControlClient create(LocalAS localAS) {
    String explicit = Config.getSnapControlPlaneAddress();
    if (explicit != null && !explicit.isEmpty()) {
      LOG.warn("Using explicitly defined control service: {}", explicit);
      return new SnapControlClient(explicit, localAS.getSnapTokenSource());
    }

    List<LocalAS.SnapControlNode> snapControlNodes = localAS.getSnapControlNodes();
    if (snapControlNodes.isEmpty()) {
      return null;
    }
    // TODO Only the first node is used; the others could serve as fallbacks.
    String address = snapControlNodes.get(0).getAddress();
    return new SnapControlClient(address, localAS.getSnapTokenSource());
  }

  /**
   * @param endpoint the control endpoint; "https://" is assumed if it has no scheme
   * @param tokenSource source of the SNAP auth token; {@code null} if there is none.
   */
  public SnapControlClient(String endpoint, SnapTokenSource tokenSource) {
    this.tokenSource = tokenSource != null ? tokenSource : SnapTokenSource.ofStatic(null);
    this.baseUrl = HttpEndpoint.normalizeBaseUrl(endpoint, "https");
    // If the snap address ia a hostname (not just a bare IP:port), we attempt
    // to check the hostname against a server certificate.
    // If that fails we issue a warning but still allow the connection.
    this.httpClient =
        new OkHttpClient.Builder()
            .connectionPool(CONNECTION_POOL)
            .dispatcher(DISPATCHER)
            .hostnameVerifier(SnapControlClient::verifyHostname)
            .build();
  }

  // Package-private (rather than private) so SnapControlClientWhiteboxTest can exercise these
  // branches directly.

  static boolean verifyHostname(String hostname, SSLSession session) {
    if (!isIpLiteral(hostname) && !DEFAULT_VERIFIER.verify(hostname, session)) {
      LOG.warn("Hostname \"{}\" could not be verified.", hostname);
    }
    return true;
  }

  static boolean isIpLiteral(String host) {
    // IPv6 literals always contain ':', which is never valid in a DNS hostname.
    return host.indexOf(':') >= 0 || IPV4_LITERAL.matcher(host).matches();
  }

  /**
   * @return the SNAP data plane details, or {@code null} if they could not be retrieved (the reason
   *     is logged).
   */
  public SnapDataplaneDetails getDataPlaneAddress() {
    try {
      byte[] responseBytes =
          post(
              SERVICE_PATH + GET_DP_PATH,
              ControlService.GetSnapDataPlaneAddressRequest.getDefaultInstance().toByteArray());
      ControlService.GetSnapDataPlaneAddressResponse parsed =
          ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
              .mergeFrom(responseBytes)
              .build();
      SocketAddress dpAddress = parseAddress(parsed.getAddress());
      String snapTunControl =
          parsed.hasSnapTunControlAddress() ? parsed.getSnapTunControlAddress() : null;
      byte[] serverStaticX25519 =
          parsed.hasSnapStaticX25519() ? parsed.getSnapStaticX25519().toByteArray() : null;
      if (serverStaticX25519 != null && serverStaticX25519.length != 32) {
        throw new IOException("server static x25519 key must be 32 bytes");
      }
      return new SnapDataplaneDetails(
          (InetSocketAddress) dpAddress, snapTunControl, serverStaticX25519, tokenSource);
    } catch (IOException | IllegalArgumentException e) {
      LOG.error("SNAP GetSnapDataPlaneAddress failed: {}", e.toString());
      return null;
    }
  }

  /**
   * Registers the initiator's static key. The client does not contribute a PSK share (all zeros).
   *
   * @return the server's 32-byte PSK share; all zeros if the server does not use a PSK.
   */
  public byte[] registerSnapTunIdentity(byte[] initiatorStaticX25519) {
    if (initiatorStaticX25519 == null || initiatorStaticX25519.length != 32) {
      throw new IllegalArgumentException("initiator static key must be 32 bytes");
    }
    try {
      byte[] responseBytes =
          post(
              SERVICE_PATH + REGISTER_ID_PATH,
              ControlService.RegisterSnapTunIdentityRequest.newBuilder()
                  .setInitiatorStaticX25519(
                      com.google.protobuf.ByteString.copyFrom(initiatorStaticX25519))
                  .setPskShare(com.google.protobuf.ByteString.copyFrom(new byte[32]))
                  .build()
                  .toByteArray());
      ControlService.RegisterSnapTunIdentityResponse parsed =
          ControlService.RegisterSnapTunIdentityResponse.newBuilder()
              .mergeFrom(responseBytes)
              .build();
      byte[] serverPsk = parsed.getPskShare().toByteArray();
      if (serverPsk.length != 32) {
        throw new IOException("server psk must be 32 bytes");
      }
      return serverPsk;
    } catch (IOException e) {
      throw new ScionRuntimeException("SNAP RegisterSnapTunIdentity failed", e);
    }
  }

  private byte[] post(String path, byte[] requestBytes) throws IOException {
    Request httpRequest =
        withAuth(
                new Request.Builder()
                    .url(baseUrl + path)
                    .addHeader("Content-type", "application/proto"))
            .post(RequestBody.create(requestBytes))
            .build();
    try (Response response = httpClient.newCall(httpRequest).execute()) {
      ResponseBody body = response.body();
      if (!response.isSuccessful() || body == null) {
        throw new IOException("Unexpected code " + response.code() + ": " + response.message());
      }
      return body.bytes();
    }
  }

  private Request.Builder withAuth(Request.Builder builder) {
    String authToken = tokenSource.getToken();
    if (authToken != null && !authToken.isEmpty()) {
      builder.addHeader("Authorization", "Bearer " + authToken);
    }
    return builder;
  }

  static SocketAddress parseAddress(String hostPort) {
    int split = hostPort.lastIndexOf(':');
    if (split <= 0 || split >= hostPort.length() - 1) {
      throw new IllegalArgumentException("invalid host:port address " + hostPort);
    }
    String host = hostPort.substring(0, split);
    int port = Integer.parseInt(hostPort.substring(split + 1));
    return new InetSocketAddress(host, port);
  }

  public SnapTokenSource getTokenSource() {
    return tokenSource;
  }

  public String getUrl() {
    return baseUrl;
  }
}
