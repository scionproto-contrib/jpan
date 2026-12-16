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

package org.scion.jpan.internal.util;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Protobuf requests over HTTP(S) (Connect-RPC style unary calls), as used by the endhost API, the
 * endhost API discovery, the SNAP control plane and the SNAP AA service.
 */
public final class ProtoHttp {

  private static final Logger LOG = LoggerFactory.getLogger(ProtoHttp.class);

  // Shared by all clients from newClientBuilder(): the connection pool and the dispatcher hold the
  // threads and idle connections, so they should not be created per client. The clients
  // themselves are built per use, so that they use the trust store that is configured at that
  // time.
  private static final ConnectionPool CONNECTION_POOL = new ConnectionPool();
  private static final Dispatcher DISPATCHER = new Dispatcher();

  private ProtoHttp() {}

  /**
   * @return a builder for a client that uses the shared connection pool and dispatcher.
   */
  public static OkHttpClient.Builder newClientBuilder() {
    // OkHttp has no overall call timeout by default; a stalled server would block forever.
    return new OkHttpClient.Builder()
        .connectionPool(CONNECTION_POOL)
        .dispatcher(DISPATCHER)
        .callTimeout(Config.getControlPlaneTimeoutMs(), TimeUnit.MILLISECONDS)
        // Like scion-sdk: RPC endpoints do not redirect, and a redirect could carry the request
        // (e.g. the API key) to another (possibly http) endpoint.
        .followRedirects(false)
        .followSslRedirects(false);
  }

  /**
   * @return a client that uses the shared connection pool and dispatcher.
   */
  public static OkHttpClient newClient() {
    return newClientBuilder().build();
  }

  /**
   * Sends a protobuf request and returns the protobuf response.
   *
   * @param client the client, e.g. from {@link #newClient()}
   * @param url the full URL of the RPC
   * @param request the serialized request
   * @param bearerToken the token for the "Authorization" header; omitted if {@code null} or empty
   * @return the serialized response
   * @throws IOException if the request failed or the response code is not 2xx
   */
  public static byte[] post(OkHttpClient client, String url, byte[] request, String bearerToken)
      throws IOException {
    return postWithHeaders(client, url, request, bearerToken).getBody();
  }

  /**
   * Like {@link #post(OkHttpClient, String, byte[], String)}, but also returns the response
   * headers, e.g. the endhost API version.
   *
   * @param client the client, e.g. from {@link #newClient()}
   * @param url the full URL of the RPC
   * @param request the serialized request
   * @param bearerToken the token for the "Authorization" header; omitted if {@code null} or empty
   * @return the serialized response and the response headers
   * @throws IOException if the request failed or the response code is not 2xx
   */
  public static ProtoResponse postWithHeaders(
      OkHttpClient client, String url, byte[] request, String bearerToken) throws IOException {
    Request.Builder builder =
        new Request.Builder()
            .url(url)
            .addHeader("Content-type", "application/proto")
            .post(RequestBody.create(request));
    if (bearerToken != null && !bearerToken.isEmpty()) {
      builder.addHeader("Authorization", "Bearer " + bearerToken);
    }
    try (Response response = client.newCall(builder.build()).execute()) {
      ResponseBody body = response.body();
      if (!response.isSuccessful() || body == null) {
        throw new HttpStatusException(response.code(), response.message());
      }
      return new ProtoResponse(body.bytes(), response.headers());
    }
  }

  /** The body and the headers of a successful response. */
  public static final class ProtoResponse {
    private final byte[] body;
    private final Headers headers;

    ProtoResponse(byte[] body, Headers headers) {
      this.body = body;
      this.headers = headers;
    }

    public byte[] getBody() {
      return body;
    }

    /**
     * @param name the header name, case-insensitive
     * @return the last value of the header, or {@code null} if the response does not have it
     */
    public String getHeader(String name) {
      return headers.get(name);
    }
  }

  /** A response with a status code other than 2xx. */
  public static final class HttpStatusException extends IOException {
    private final int code;

    HttpStatusException(int code, String message) {
      super("Unexpected code " + code + ": " + message);
      this.code = code;
    }

    public int getCode() {
      return code;
    }
  }

  /**
   * Never send the SNAP bearer token over a plaintext connection: an on-path observer could capture
   * and replay it.
   *
   * @param baseUrl the URL that the token would be sent to
   * @param token the token, may be {@code null}
   * @return {@code token} if {@code baseUrl} is secure (see {@link HttpEndpoint#isSecure}),
   *     otherwise {@code null}.
   */
  public static String tokenIfSecure(String baseUrl, String token) {
    if (token == null || token.isEmpty() || HttpEndpoint.isSecure(baseUrl)) {
      return token;
    }
    LOG.info("Not sending SNAP auth token to insecure (non-https) endpoint: {}", baseUrl);
    return null;
  }
}
