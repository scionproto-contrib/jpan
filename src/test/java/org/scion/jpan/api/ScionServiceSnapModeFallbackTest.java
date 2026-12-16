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

package org.scion.jpan.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.PackageVisibilityHelper;
import org.scion.jpan.Scion;
import org.scion.jpan.ScionDatagramChannel;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionService;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.proto.endhost.Underlays;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.MockPathService;
import org.scion.jpan.testutil.MockSnapApiTokenService;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.SimpleHttpServer;

/**
 * Covers the fallback between the underlay modes ({@code org.scion.underlay.mode}):
 *
 * <ul>
 *   <li>{@code snap;udp}: SNAP should be used opportunistically, but a missing or unreachable SNAP
 *       control endpoint must fall back to plain UDP rather than failing {@code
 *       ScionService}/channel construction.
 *   <li>{@code udp;snap}: UDP if advertised (without contacting the auth service), otherwise SNAP.
 *   <li>{@code snap}: SNAP is required, failures are reported, but all SNAP nodes are tried.
 * </ul>
 *
 * <p>The tests use {@link MockNetwork2#startPS}, whose endhost API advertises only UDP routers,
 * unless a test replaces the ListUnderlays response.
 */
class ScionServiceSnapModeFallbackTest {

  @AfterEach
  void afterEach() {
    Scion.closeDefault();
    System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
    System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_KEY);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN);
  }

  @Test
  void snapUdpMode_noSnapControlEndpointAdvertised_fallsBackToPlainUdp() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");

      // Must not throw: with "snap;udp", ScionService.create() should
      // treat "no SNAP control endpoint available" as "use plain UDP" rather than a hard failure.
      ScionService service = Scion.defaultService();
      assertNull(PackageVisibilityHelper.getSnapDataPlaneAddress(service));

      // Opening a channel must also not throw: without a SNAP data plane, the channel uses UDP.
      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        assertNull(channel.getOverrideSourceAddress());
      }
    }
  }

  @Test
  void snapUdpMode_snapControlEndpointUnreachable_fallsBackToPlainUdp() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      // A concrete, momentarily-bound-then-released port: guaranteed free, so the SNAP control
      // request fails with connection-refused (as opposed to "no control node advertised" above,
      // which never even attempts a network call).
      int deadPort;
      try (ServerSocket socket = new ServerSocket(0)) {
        deadPort = socket.getLocalPort();
      }
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");
      System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, "http://127.0.0.1:" + deadPort);

      ScionService service = Scion.defaultService();
      assertNull(PackageVisibilityHelper.getSnapDataPlaneAddress(service));
      // The SNAP entry was skipped: the service uses the UDP underlay with its border routers.
      LocalAS underlay = PackageVisibilityHelper.getLocalAS(service);
      assertFalse(underlay.isSnap());
      assertFalse(underlay.getBorderRouters().isEmpty());

      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        assertNull(channel.getOverrideSourceAddress());
      }
    }
  }

  @Test
  void snapUdpMode_onlySnapAdvertised_snapUnreachable_throws() throws Exception {
    // The endhost API advertises only SNAP, and its data plane is unreachable. There is no UDP
    // underlay to fall back to, so service creation fails instead of returning a service that
    // cannot send anything.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      int deadPort;
      try (ServerSocket socket = new ServerSocket(0)) {
        deadPort = socket.getLocalPort();
      }
      Underlays.ListUnderlaysResponse snapOnly =
          Underlays.ListUnderlaysResponse.newBuilder()
              .setSnap(
                  Underlays.SnapUnderlay.newBuilder()
                      .addSnaps(
                          Underlays.Snap.newBuilder()
                              .setAddress("http://127.0.0.1:" + deadPort)
                              .addIsdAses(ScionUtil.parseIA("1-ff00:0:112"))))
              .build();
      for (MockPathService ps : nw.getPathServices()) {
        ps.setUnderlaysResponse(snapOnly);
      }
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");

      Exception e = assertThrows(ScionRuntimeException.class, Scion::defaultService);
      assertTrue(e.getMessage().contains("no SNAP data plane available"), e.getMessage());
    }
  }

  @Test
  void snapMode_firstSnapUnreachable_usesSecondSnap() throws Exception {
    // With several SNAP nodes, an unreachable one must not stop the others from being tried, also
    // when SNAP is required.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapService snap = MockSnapService.start("127.0.0.1:0")) {
      int deadPort;
      try (ServerSocket socket = new ServerSocket(0)) {
        deadPort = socket.getLocalPort();
      }
      long isdAs = ScionUtil.parseIA("1-ff00:0:112");
      Underlays.ListUnderlaysResponse twoSnaps =
          Underlays.ListUnderlaysResponse.newBuilder()
              .setSnap(
                  Underlays.SnapUnderlay.newBuilder()
                      .addSnaps(
                          Underlays.Snap.newBuilder()
                              .setAddress("http://127.0.0.1:" + deadPort)
                              .addIsdAses(isdAs))
                      .addSnaps(
                          Underlays.Snap.newBuilder()
                              .setAddress(snap.getControlUrl())
                              .addIsdAses(isdAs)))
              .build();
      for (MockPathService ps : nw.getPathServices()) {
        ps.setUnderlaysResponse(twoSnaps);
      }
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

      String pathServices = System.getProperty(Constants.PROPERTY_BOOTSTRAP_PATH_SERVICE);
      try (Scion.CloseableService service = Scion.newServiceWithEndhostApi(pathServices)) {
        assertEquals(
            snap.getDataplaneAddress(), PackageVisibilityHelper.getSnapDataPlaneAddress(service));
      }
    }
  }

  @Test
  void udpSnapMode_withApiKey_udpAdvertised_doesNotContactAuthService() throws Exception {
    // "udp;snap": UDP must not depend on the auth service.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapApiTokenService aa = MockSnapApiTokenService.start()) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp;snap");
      nw.useSnapApiKey(aa);

      ScionService service = Scion.defaultService();
      assertFalse(PackageVisibilityHelper.getLocalAS(service).isSnap());
      assertEquals(0, aa.getRequestCount());
    }
  }

  @Test
  void snapUdpMode_withApiKey_fallbackToUdp_udpHasNoToken() throws Exception {
    // UDP never uses the token from the auth service.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapApiTokenService aa = MockSnapApiTokenService.start()) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");
      nw.useSnapApiKey(aa);

      ScionService service = Scion.defaultService();
      assertFalse(PackageVisibilityHelper.getLocalAS(service).isSnap());
      assertEquals(1, aa.getRequestCount());
      assertNull(PackageVisibilityHelper.getSnapToken(service));
    }
  }

  @Test
  void explicitToken_isUsedByUdp() throws Exception {
    // UDP uses the token if it is explicitly configured, in every underlay mode.
    for (String mode : new String[] {"udp", "udp;snap", "snap;udp"}) {
      try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
        System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, mode);
        System.setProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN, "some-token");

        ScionService service = Scion.defaultService();
        assertFalse(PackageVisibilityHelper.getLocalAS(service).isSnap(), mode);
        assertEquals("some-token", PackageVisibilityHelper.getSnapToken(service), mode);
      } finally {
        Scion.closeDefault();
      }
    }
  }

  @Test
  void udpSnapMode_withApiKey_onlySnapAdvertised_usesSnapWithToken() throws Exception {
    // "udp;snap" with an API key and no UDP underlay advertised: SNAP is used, with the token
    // from the auth service.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapApiTokenService aa = MockSnapApiTokenService.start();
        MockSnapService snap = MockSnapService.start("127.0.0.1:0")) {
      Underlays.ListUnderlaysResponse snapOnly =
          Underlays.ListUnderlaysResponse.newBuilder()
              .setSnap(
                  Underlays.SnapUnderlay.newBuilder()
                      .addSnaps(
                          Underlays.Snap.newBuilder()
                              .setAddress(snap.getControlUrl())
                              .addIsdAses(ScionUtil.parseIA("1-ff00:0:112"))))
              .build();
      for (MockPathService ps : nw.getPathServices()) {
        ps.setUnderlaysResponse(snapOnly);
      }
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp;snap");
      nw.useSnapApiKey(aa);

      ScionService service = Scion.defaultService();
      assertEquals(
          snap.getDataplaneAddress(), PackageVisibilityHelper.getSnapDataPlaneAddress(service));
      assertNotNull(PackageVisibilityHelper.getSnapToken(service));
    }
  }

  @Test
  void snapUdpMode_snapAuthServiceUnreachable_fallsBackToOtherBootstrap() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");
      setUnreachableAuthService();

      // Before, the AA failure made service creation throw, also in "snap;udp" mode.
      ScionService service = Scion.defaultService();
      assertNull(PackageVisibilityHelper.getSnapDataPlaneAddress(service));
    }
  }

  @Test
  void snapMode_snapAuthServiceUnreachable_stillThrows() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
      setUnreachableAuthService();

      assertThrows(ScionRuntimeException.class, Scion::defaultService);
    }
  }

  @Test
  void snapUdpMode_configuredEndhostApiFails_throws() throws Exception {
    // The configured endhost API is queried once, for all underlay modes. If that fails, the error
    // is reported; there is no second query without token.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapApiTokenService aa = MockSnapApiTokenService.start()) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");
      nw.useSnapApiKey(aa);
      for (MockPathService ps : nw.getPathServices()) {
        ps.reportError(SimpleHttpServer.Response.Status.INTERNAL_ERROR);
      }

      assertThrows(ScionRuntimeException.class, Scion::defaultService);
    }
  }

  @Test
  void snapMode_noSnapTunControlAddress_throws() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      nw.getSnapService().disableSnapTunControlAddress();
      // Before, the client skipped the identity registration and failed later, in the handshake.
      assertThrows(ScionRuntimeException.class, Scion::defaultService);
    }
  }

  @Test
  void apiKeyWithoutDiscoveryUrl_usesGlobalDiscovery() {
    assertEquals(
        Constants.DEFAULT_SNAP_PATH_SERVICE_DISCOVERY, PackageVisibilityHelper.discoveryUrl(null));
    assertEquals("https://x.y", PackageVisibilityHelper.discoveryUrl("https://x.y"));
  }

  @Test
  void snapUdpMode_snapConfigError_stillThrows() {
    // A configuration error is not a reason to fall back.
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_KEY, MockSnapApiTokenService.API_KEY);
    Exception e = assertThrows(ScionRuntimeException.class, Scion::defaultService);
    assertTrue(e.getMessage().contains("no auth service"), e.getMessage());

    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_KEY);
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE, "https://127.0.0.1:1");
    e = assertThrows(ScionRuntimeException.class, Scion::defaultService);
    assertTrue(e.getMessage().contains("no auth key"), e.getMessage());
  }

  @Test
  void unknownUnderlayMode_messageNamesProperty() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snapp");
    Exception e = assertThrows(UnsupportedOperationException.class, Scion::defaultService);
    assertTrue(e.getMessage().contains(Constants.PROPERTY_UNDERLAY_MODE), e.getMessage());
  }

  private static void setUnreachableAuthService() throws IOException {
    int deadPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      deadPort = socket.getLocalPort();
    }
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE, "http://127.0.0.1:" + deadPort);
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_KEY, MockSnapApiTokenService.API_KEY);
  }

  @Test
  void snapMode_noSnapControlEndpointAdvertised_stillThrows() throws Exception {
    // Regression guard: the "snap;udp" fallback above must not weaken strict "snap" mode, which
    // should keep failing loudly when SNAP is unavailable rather than silently using plain UDP.
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
      // With a token, the endhost API is queried; it advertises only UDP routers.
      System.setProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN, "some-token");

      Exception e = assertThrows(ScionRuntimeException.class, Scion::defaultService);
      assertTrue(e.getMessage().contains("No usable underlay"), e.getMessage());
    }
  }

  @Test
  void snapMode_noSnapCredentials_throwsWithHint() throws Exception {
    // Without credentials, SNAP cannot work with any bootstrap method: fail right away and say
    // what is missing, instead of trying the other bootstrap methods (DNS, daemon, ...).
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
      nw.getPathServices().forEach(MockPathService::getAndResetCallCount);

      Exception e = assertThrows(ScionRuntimeException.class, Scion::defaultService);
      assertTrue(e.getMessage().contains("no SNAP credentials"), e.getMessage());
      for (MockPathService ps : nw.getPathServices()) {
        assertEquals(0, ps.getAndResetCallCount());
      }
    }
  }
}
