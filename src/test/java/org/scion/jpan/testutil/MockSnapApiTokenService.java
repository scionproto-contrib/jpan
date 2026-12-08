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

package org.scion.jpan.testutil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import org.scion.jpan.proto.snap.aa.AuthServiceOuterClass;

/**
 * Mock AA (Auth/AuthZ) service that issues SNAP tokens in exchange for a known API key. Used in
 * tests to exercise the full token-fetch → SNAP-handshake flow without a real AA server.
 */
public class MockSnapApiTokenService implements AutoCloseable {

  public static final String API_KEY = "aakey_test";
  public static final String SNAP_TOKEN = "snap_token_from_aa";

  private final AaAuthServer httpServer;

  private MockSnapApiTokenService(AaAuthServer server) {
    this.httpServer = server;
  }

  public static MockSnapApiTokenService start() throws IOException {
    return start(null);
  }

  /**
   * Like {@link #start()}, but the mock's {@code AuthenticateByKeyResponse} also carries {@code
   * metadata.endhost_api_discovery_url = discoveryUrl}, for testing that callers pick up a
   * user-scoped discovery URL from the AA response. Pass {@code null} for no metadata (same as
   * {@link #start()}).
   */
  public static MockSnapApiTokenService start(String discoveryUrl) throws IOException {
    AaAuthServer server = new AaAuthServer(0, discoveryUrl, -1);
    return new MockSnapApiTokenService(server);
  }

  /**
   * Like {@link #start()}, but issues a new, distinct JWT for every request. Each JWT expires
   * {@code lifetimeSeconds} after it has been issued.
   */
  public static MockSnapApiTokenService startWithJwt(int lifetimeSeconds) throws IOException {
    AaAuthServer server = new AaAuthServer(0, null, lifetimeSeconds);
    return new MockSnapApiTokenService(server);
  }

  /** Number of tokens issued so far. */
  public int getIssuedTokenCount() {
    return httpServer.issuedCount.get();
  }

  /** The most recently issued token. */
  public String getLastIssuedToken() {
    return httpServer.lastToken;
  }

  /** Number of requests received so far, including failed and delayed ones. */
  public int getRequestCount() {
    return httpServer.requestCount.get();
  }

  /** Delays every response by {@code millis}, e.g. to simulate a slow AA service. */
  public void setResponseDelayMillis(long millis) {
    httpServer.responseDelayMillis = millis;
  }

  /** Lets the next {@code n} requests fail with an internal error. */
  public void failNextRequests(int n) {
    httpServer.failCount.set(n);
  }

  /** Rejects every following request with HTTP 401, like for a revoked API key. */
  public void rejectApiKey() {
    httpServer.rejectApiKey = true;
  }

  /**
   * @return true if the token is a JWT with an 'exp' claim in the past.
   */
  public static boolean isExpiredJwt(String token) {
    if (token == null || token.split("\\.").length != 3) {
      return false;
    }
    String payload =
        new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
    long exp =
        com.google.gson.JsonParser.parseString(payload).getAsJsonObject().get("exp").getAsLong();
    return System.currentTimeMillis() >= exp * 1000;
  }

  private static String createJwt(long expSeconds, int id) {
    Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
    String header = enc.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
    String payload = "{\"exp\":" + expSeconds + ",\"jti\":\"" + id + "\"}";
    return header
        + "."
        + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8))
        + ".sig"
        + id;
  }

  /** Returns the base URL of this server, e.g. {@code http://127.0.0.1:PORT}. */
  public String getBaseUrl() {
    return "http://127.0.0.1:" + httpServer.getListeningPort();
  }

  @Override
  public void close() {
    httpServer.stop();
  }

  private static class AaAuthServer extends SimpleHttpServer {

    private final String discoveryUrl;
    private final int jwtLifetimeSeconds;
    private final AtomicInteger issuedCount = new AtomicInteger();
    private final AtomicInteger failCount = new AtomicInteger();
    private final AtomicInteger requestCount = new AtomicInteger();
    private volatile long responseDelayMillis;
    private volatile boolean rejectApiKey;
    private volatile String lastToken;

    AaAuthServer(int port, String discoveryUrl, int jwtLifetimeSeconds) throws IOException {
      super(port);
      this.discoveryUrl = discoveryUrl;
      this.jwtLifetimeSeconds = jwtLifetimeSeconds;
      super.start();
    }

    @Override
    public Response serve(Session session) {
      if (!session.getUri().endsWith("/AuthenticateByKey")) {
        return newFixedLengthResponse(
            Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Unknown endpoint: " + session.getUri());
      }
      requestCount.incrementAndGet();
      if (responseDelayMillis > 0) {
        TestUtil.sleep((int) responseDelayMillis);
      }
      if (rejectApiKey) {
        return newFixedLengthResponse(
            Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "Simulated rejected API key");
      }
      if (failCount.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
        return newFixedLengthResponse(
            Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Simulated failure");
      }
      try {
        byte[] buf = new byte[4096];
        int n = session.getInputStream().read(buf);
        AuthServiceOuterClass.AuthenticateByKeyRequest request =
            AuthServiceOuterClass.AuthenticateByKeyRequest.newBuilder()
                .mergeFrom(buf, 0, Math.max(n, 0))
                .build();
        if (!API_KEY.equals(request.getApiKey())) {
          return newFixedLengthResponse(
              Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "Invalid API key");
        }
        int id = issuedCount.incrementAndGet();
        String token = SNAP_TOKEN;
        if (jwtLifetimeSeconds >= 0) {
          long exp = System.currentTimeMillis() / 1000 + jwtLifetimeSeconds;
          token = createJwt(exp, id);
        }
        lastToken = token;
        AuthServiceOuterClass.AuthenticateByKeyResponse.Builder response =
            AuthServiceOuterClass.AuthenticateByKeyResponse.newBuilder().setSnapToken(token);
        if (discoveryUrl != null) {
          response.setMetadata(
              AuthServiceOuterClass.Metadata.newBuilder()
                  .setEndhostApiDiscoveryUrl(discoveryUrl)
                  .build());
        }
        byte[] body = response.build().toByteArray();
        return newFixedLengthResponse(
            Response.Status.OK,
            "application/proto",
            new java.io.ByteArrayInputStream(body),
            body.length);
      } catch (IOException e) {
        return newFixedLengthResponse(
            Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.getMessage());
      }
    }
  }
}
