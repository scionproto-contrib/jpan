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

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.proto.snap.ControlService;
import org.scion.jpan.testutil.TestUtil;

/**
 * {@link SnapControlClient}: address parsing, error handling, the Authorization header and TLS,
 * against a {@link MockWebServer}.
 */
class SnapControlClientWhiteboxTest {

  private MockWebServer server;
  private File trustStoreFile;

  @AfterEach
  void afterEach() throws Exception {
    System.clearProperty("javax.net.ssl.trustStore");
    System.clearProperty("javax.net.ssl.trustStoreType");
    System.clearProperty("javax.net.ssl.trustStorePassword");
    if (server != null) {
      server.shutdown();
    }
    if (trustStoreFile != null) {
      trustStoreFile.delete();
    }
  }

  // -------------------------------------------------------------------------
  // parseAddress()
  // -------------------------------------------------------------------------

  @Test
  void parseAddress_valid_returnsCorrectSocketAddress() {
    InetSocketAddress addr = SnapControlClient.parseAddress("127.0.0.1:1234");
    assertEquals("127.0.0.1", addr.getHostString());
    assertEquals(1234, addr.getPort());
  }

  @ParameterizedTest
  @ValueSource(strings = {"hostonly", ":1234", "host:"})
  void parseAddress_invalidFormat_throwsIllegalArgumentException(String input) {
    assertThrows(IllegalArgumentException.class, () -> SnapControlClient.parseAddress(input));
  }

  @ParameterizedTest
  @ValueSource(strings = {"[::1]:1234", "no-such-host.invalid:1234"})
  void parseAddress_ipv6OrUnresolved_throwsIllegalArgumentException(String input) {
    // The tunnel's channel is IPv4-only and could not send to either address.
    assertThrows(IllegalArgumentException.class, () -> SnapControlClient.parseAddress(input));
  }

  // -------------------------------------------------------------------------
  // TLS: certificate chain and host verification over a genuine TLS connection
  // -------------------------------------------------------------------------

  /**
   * Starts an HTTPS server whose certificate has the given subject alternative name and is
   * installed as trusted, and returns a client that connects to it via {@code host}.
   */
  private SnapControlClient trustedServer(String certificateName, String host) throws Exception {
    HeldCertificate serverCert =
        new HeldCertificate.Builder()
            .commonName(certificateName)
            .addSubjectAlternativeName(certificateName)
            .build();
    HandshakeCertificates serverCertificates =
        new HandshakeCertificates.Builder().heldCertificate(serverCert).build();
    trustStoreFile = TestUtil.installAsDefaultTrustedCertificate(serverCert);

    server = new MockWebServer();
    server.useHttps(serverCertificates.sslSocketFactory(), false);
    server.enqueue(validGetDataPlaneAddressResponse());
    server.start();
    return new SnapControlClient("https://" + host + ":" + server.getPort(), null);
  }

  @Test
  void tls_matchingHostname_connects() throws Exception {
    assertNotNull(trustedServer("localhost", "localhost").getDataPlane());
  }

  @Test
  void tls_matchingIpAddress_connects() throws Exception {
    assertNotNull(trustedServer("127.0.0.1", "127.0.0.1").getDataPlane());
  }

  @Test
  void tls_mismatchedHostnameOnTrustedChain_fails() throws Exception {
    // Like the Rust client, a trusted certificate for another name is rejected.
    assertNull(trustedServer("not-the-name-we-connect-to", "localhost").getDataPlane());
  }

  @Test
  void tls_ipAddressNotInCertificate_fails() throws Exception {
    // An IP address is verified as well; it must be in the certificate.
    assertNull(trustedServer("localhost", "127.0.0.1").getDataPlane());
  }

  @Test
  void tls_untrustedCertificateChain_fails() throws Exception {
    HeldCertificate serverCert =
        new HeldCertificate.Builder()
            .commonName("localhost")
            .addSubjectAlternativeName("localhost")
            .build();
    HandshakeCertificates serverCertificates =
        new HandshakeCertificates.Builder().heldCertificate(serverCert).build();
    // Deliberately not installed into any truststore.

    server = new MockWebServer();
    server.useHttps(serverCertificates.sslSocketFactory(), false);
    server.start();

    SnapControlClient client = new SnapControlClient("https://localhost:" + server.getPort(), null);

    assertNull(client.getDataPlane());
  }

  // -------------------------------------------------------------------------
  // getDataPlane()
  // -------------------------------------------------------------------------

  @Test
  void getDataPlaneAddress_unreachableServer_returnsNull() throws Exception {
    SnapControlClient client = new SnapControlClient("http://127.0.0.1:" + findDeadPort(), null);

    assertNull(client.getDataPlane());
  }

  @Test
  void getDataPlaneAddress_malformedStaticKeyLength_returnsNull() throws Exception {
    ControlService.GetSnapDataPlaneAddressResponse malformed =
        ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
            .setAddress("127.0.0.1:12345")
            .setSnapTunControlAddress("https://127.0.0.1:1")
            .setSnapStaticX25519(ByteString.copyFrom(new byte[16])) // must be 32 bytes
            .build();
    String url = startServer(protoResponse(malformed.toByteArray()));

    SnapControlClient client = new SnapControlClient(url, null);

    assertNull(client.getDataPlane());
  }

  @Test
  void getDataPlaneAddress_missingSnapTunControlAddress_returnsNull() throws Exception {
    // Like scion-sdk: without it, the client identity cannot be registered.
    ControlService.GetSnapDataPlaneAddressResponse noTunControl =
        ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
            .setAddress("127.0.0.1:12345")
            .setSnapStaticX25519(ByteString.copyFrom(new byte[32]))
            .build();
    String url = startServer(protoResponse(noTunControl.toByteArray()));

    assertNull(new SnapControlClient(url, null).getDataPlane());
  }

  @Test
  void getDataPlaneAddress_missingStaticKey_returnsNull() throws Exception {
    // Without the data plane's static key, no tunnel can be established.
    ControlService.GetSnapDataPlaneAddressResponse noKey =
        ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
            .setAddress("127.0.0.1:12345")
            .setSnapTunControlAddress("https://127.0.0.1:1")
            .build();
    String url = startServer(protoResponse(noKey.toByteArray()));

    SnapControlClient client = new SnapControlClient(url, null);

    assertNull(client.getDataPlane());
  }

  @Test
  void underlayProvider_backups_fallsBackToNextControlService() throws Exception {
    ControlService.GetSnapDataPlaneAddressResponse valid =
        ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
            .setAddress("127.0.0.1:12345")
            .setSnapTunControlAddress("https://127.0.0.1:1")
            .setSnapStaticX25519(ByteString.copyFrom(new byte[32]))
            .build();
    String url = startServer(protoResponse(valid.toByteArray()));
    String dead = "http://127.0.0.1:" + findDeadPort();
    List<Long> isdAses = Collections.singletonList(42L);

    SnapUnderlayProvider provider =
        new SnapUnderlayProvider(Arrays.asList(dead, url), isdAses, null);
    try {
      assertEquals(Arrays.asList(dead, url), provider.getAddresses());
      assertNull(provider.getDataPlaneIfResolved());
      SnapDataPlane dataPlane = provider.resolve();
      assertNotNull(dataPlane);
      assertEquals(new InetSocketAddress("127.0.0.1", 12345), dataPlane.getAddress());
      assertSame(dataPlane, provider.getDataPlaneIfResolved());
    } finally {
      provider.close();
    }
    assertThrows(IllegalStateException.class, provider::resolve);
    assertThrows(IOException.class, () -> provider.createUnderlay(null));
  }

  @Test
  void underlayProvider_unreachable_createUnderlayThrows() throws Exception {
    String dead = "http://127.0.0.1:" + findDeadPort();
    SnapUnderlayProvider provider =
        new SnapUnderlayProvider(
            Collections.singletonList(dead), Collections.singletonList(42L), null);
    try {
      assertNull(provider.resolve());
      IOException e = assertThrows(IOException.class, () -> provider.createUnderlay(null));
      assertTrue(e.getMessage().contains(dead), e.getMessage());
    } finally {
      provider.close();
    }
  }

  // -------------------------------------------------------------------------
  // registerSnapTunIdentity()
  // -------------------------------------------------------------------------

  @Test
  void registerSnapTunIdentity_nullKey_throwsIllegalArgumentException() {
    SnapControlClient client = new SnapControlClient("http://127.0.0.1:1", null);
    assertThrows(IllegalArgumentException.class, () -> client.registerSnapTunIdentity(null));
  }

  @Test
  void registerSnapTunIdentity_wrongKeyLength_throwsIllegalArgumentException() {
    SnapControlClient client = new SnapControlClient("http://127.0.0.1:1", null);
    assertThrows(
        IllegalArgumentException.class, () -> client.registerSnapTunIdentity(new byte[16]));
  }

  @Test
  void registerSnapTunIdentity_unreachableServer_throws() throws Exception {
    SnapControlClient client = new SnapControlClient("http://127.0.0.1:" + findDeadPort(), null);

    assertThrows(ScionRuntimeException.class, () -> client.registerSnapTunIdentity(new byte[32]));
  }

  @ParameterizedTest
  @ValueSource(ints = {32, 10})
  void registerSnapTunIdentity_serverReturnsPskShare_isIgnored(int pskLength) throws Exception {
    // Like the Rust client, the PSK share is ignored (no PSK is used), also a malformed one.
    // MockSnapService (used by every other SNAP test) always returns an all-zero PSK share.
    byte[] serverPsk = new byte[pskLength];
    Arrays.fill(serverPsk, (byte) 0x42);
    ControlService.RegisterSnapTunIdentityResponse response =
        ControlService.RegisterSnapTunIdentityResponse.newBuilder()
            .setPskShare(ByteString.copyFrom(serverPsk))
            .build();
    String url = startServer(protoResponse(response.toByteArray()));

    SnapControlClient client = new SnapControlClient(url, null);

    assertDoesNotThrow(() -> client.registerSnapTunIdentity(new byte[32]));
  }

  // -------------------------------------------------------------------------
  // Authorization header
  // -------------------------------------------------------------------------

  @Test
  void post_withAuthTokenConfigured_attachesAuthorizationHeader() throws Exception {
    String token = "s3cr3t";
    String url = startServer(validGetDataPlaneAddressResponse());

    SnapControlClient client = new SnapControlClient(url, SnapTokenSource.ofStatic(token));
    client.getDataPlane();

    RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
    assertNotNull(recorded);
    assertEquals("Bearer s3cr3t", recorded.getHeader("Authorization"));
  }

  @Test
  void post_withoutAuthTokenConfigured_omitsAuthorizationHeader() throws Exception {
    String url = startServer(validGetDataPlaneAddressResponse());

    SnapControlClient client = new SnapControlClient(url, null);
    client.getDataPlane();

    RecordedRequest recorded = server.takeRequest(2, TimeUnit.SECONDS);
    assertNotNull(recorded);
    assertNull(recorded.getHeader("Authorization"));
  }

  // -------------------------------------------------------------------------
  // Insecure (http) endpoints
  // -------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://192.0.2.1:443",
        "https://example.com",
        "example.com:443", // no scheme: https is assumed
        "http://localhost:8080",
        "http://LOCALHOST:8080",
        "http://127.0.0.1:8080",
        "http://127.1.2.3:8080",
        "http://[::1]:8080"
      })
  void isSecureEndpoint_httpsOrLoopback_true(String endpoint) {
    assertTrue(HttpEndpoint.isSecure(HttpEndpoint.normalizeBaseUrl(endpoint, "https")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://192.0.2.1:8080",
        "http://example.com",
        "http://localhost.example.com",
        "http://127.0.0.1.example.com",
        "http://[2001:db8::1]:8080",
        "http://0.0.0.0:8080"
      })
  void isSecureEndpoint_httpNotLoopback_false(String endpoint) {
    assertFalse(HttpEndpoint.isSecure(endpoint));
  }

  @Test
  void post_httpNonLoopback_isRefused() {
    // A TEST-NET-1 address: nothing listens there. The request is refused before connecting, so the
    // token is never sent in cleartext.
    SnapControlClient client =
        new SnapControlClient("http://192.0.2.1:8080", SnapTokenSource.ofStatic("s3cr3t"));

    assertNull(client.getDataPlane());
    ScionRuntimeException e =
        assertThrows(
            ScionRuntimeException.class, () -> client.registerSnapTunIdentity(new byte[32]));
    assertInstanceOf(IOException.class, e.getCause());
    assertTrue(e.getCause().getMessage().contains("insecure"), e.getCause().getMessage());
  }

  // -------------------------------------------------------------------------
  // Helpers
  // -------------------------------------------------------------------------

  /** Starts a plain HTTP server with one queued response and returns its URL. */
  private String startServer(MockResponse response) throws Exception {
    server = new MockWebServer();
    server.enqueue(response);
    // An IP literal: http is only accepted for loopback addresses, and getHostName() may return a
    // name other than "localhost".
    server.start(InetAddress.getByName("127.0.0.1"), 0);
    return "http://127.0.0.1:" + server.getPort();
  }

  private static MockResponse protoResponse(byte[] body) {
    return new MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "application/proto")
        .setBody(new Buffer().write(body));
  }

  private static MockResponse validGetDataPlaneAddressResponse() {
    ControlService.GetSnapDataPlaneAddressResponse response =
        ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
            .setAddress("127.0.0.1:12345")
            .setSnapTunControlAddress("https://127.0.0.1:1")
            .setSnapStaticX25519(ByteString.copyFrom(new byte[32]))
            .build();
    return protoResponse(response.toByteArray());
  }

  /** A TCP port that was free at the time of the call, for a guaranteed-unreachable target. */
  private static int findDeadPort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }
}
