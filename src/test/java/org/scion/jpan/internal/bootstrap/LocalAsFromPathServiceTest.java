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

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.proto.endhost.Underlays;
import org.scion.jpan.testutil.SimpleHttpServer;

/**
 * Covers the local-AS derivation branches in {@link LocalAsFromPathService#create}: preferring a
 * SNAP entry's ISD-AS over the native UDP underlay's when SNAP is preferred, falling back to the
 * UDP underlay when no usable SNAP entry is advertised, and failing loudly when neither is usable.
 */
class LocalAsFromPathServiceTest {

  private static final long UDP_ISD_AS = ScionUtil.parseIA("64-2:0:9");
  private static final long SNAP_ISD_AS = ScionUtil.parseIA("64-2:0:0");

  private MockEndhostApi mock;

  @AfterEach
  void afterEach() {
    System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
    if (mock != null) {
      mock.stop();
    }
  }

  @Test
  void create_snapPreferred_usableSnapEntry_prefersSnapIsdAs() throws IOException {
    // Both a UDP router AND a usable SNAP entry are present; SNAP must win because it is
    // preferred, even though a native AS is also available.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    LocalAS localAS = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(SNAP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_autoMode_withoutSnap_usesUdpIsdAs() throws IOException {
    // "auto" mode: if the SNAP data plane turns out to be unavailable, the channels use UDP, so
    // the ISD-AS of the SNAP entry would be wrong.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");

    LocalAS localAS = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(SNAP_ISD_AS), localAS.getIsdAses());
    LocalAS udpAS = localAS;
    assertEquals(Collections.singletonList(UDP_ISD_AS), udpAS.getIsdAses());
    assertTrue(udpAS.getSnapControlAddresses().isEmpty());
  }

  @Test
  void create_snapPreferred_noUsableSnapEntry_fallsBackToUdpIsdAs() throws IOException {
    // Matches the real-world observation: the "snap" field is present but its list is empty (no
    // usable SNAP entry). With native UDP routers present, JPAN falls back to them rather than
    // failing outright.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(Underlays.SnapUnderlay.newBuilder().build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    LocalAS localAS = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(UDP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_snapPreferred_noUsableSnapOrUdp_throws() throws IOException {
    // Neither underlay is usable: must fail with a clear ScionRuntimeException.
    Underlays.ListUnderlaysResponse response = Underlays.ListUnderlaysResponse.newBuilder().build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    String url = mock.getUrl();
    TrcStore trcStore = TrcStore.createEmpty();
    assertThrows(
        ScionRuntimeException.class, () -> LocalAsFromPathService.create(url, null, trcStore));
  }

  @Test
  void create_snapNotPreferred_ignoresSnapEntry_usesUdpIsdAs() throws IOException {
    // SNAP mode is not enabled: even though a usable SNAP entry is advertised, it must be
    // ignored and the native UDP AS used.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    // PROPERTY_UNDERLAY_MODE intentionally left unset (default is "udp").

    LocalAS localAS = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(UDP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_multipleSnapNodes_onlyFirstIsdAsSetIsUsed_knownLimitation() throws IOException {
    // Known limitation: when the endhost API advertises more than one usable SNAP node -- e.g.
    // because this host can reach two tenant ASes through two different SNAP nodes -- JPAN only
    // looks at the first one (LocalAsFromPathService uses u.getSnap().getSnaps(0) exclusively).
    // The second node's ISD/AS set is silently dropped from localAS.getIsdAses(), even though both
    // nodes are preserved in localAS.getSnapControlAddresses(). A real fix needs ScionService to
    // resolve and hold a dataplane connection per SnapControlNode, keyed by reachable ISD/AS, not
    // just one.
    long secondSnapIsdAs = ScionUtil.parseIA("64-3:0:0");
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(
                        Underlays.Snap.newBuilder()
                            .setAddress("https://snap-a.example.com:5001")
                            .addIsdAses(SNAP_ISD_AS)
                            .build())
                    .addSnaps(
                        Underlays.Snap.newBuilder()
                            .setAddress("https://snap-b.example.com:5001")
                            .addIsdAses(secondSnapIsdAs)
                            .build())
                    .build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    LocalAS localAS = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    // Both SNAP nodes are preserved as raw data...
    assertEquals(2, localAS.getSnapControlAddresses().size());
    // ...but only the first one's ISD/AS actually becomes reachable. The second SNAP node's AS is
    // silently unreachable through this LocalAS/ScionService instance.
    assertEquals(Collections.singletonList(SNAP_ISD_AS), localAS.getIsdAses());
    assertFalse(localAS.getIsdAses().contains(secondSnapIsdAs));
  }

  @Test
  void create_multiCandidate_fallsThroughToSecondOnFirstFailure() throws IOException {
    // A ";"-joined candidate list (as produced by --discovery) must try the next candidate when
    // the first is unreachable, rather than failing outright.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setUdp(udpUnderlayWithOneRouter()).build();
    mock = MockEndhostApi.start(response);

    // "127.0.0.1:1" is unassigned/unroutable and should fail fast; the second candidate is the
    // real mock server.
    String candidates = "http://127.0.0.1:1;" + mock.getUrl();

    LocalAS localAS = LocalAsFromPathService.create(candidates, null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(UDP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void getSnapControlAddresses_secureEndhostApi_usesAdvertisedAddresses() {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    for (String url : new String[] {"https://endhost.example.com", "http://127.0.0.1:8080"}) {
      assertEquals(
          Collections.singletonList("https://snap.example.com:5001"),
          LocalAsFromPathService.getSnapControlAddresses(response, url),
          url);
    }
  }

  @Test
  void getSnapControlAddresses_insecureEndhostApi_ignoresAdvertisedAddresses() {
    // An on-path attacker could replace them: they would receive the SNAP token.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    for (String url : new String[] {"http://192.0.2.1:8080", "http://endhost.example.com"}) {
      assertTrue(LocalAsFromPathService.getSnapControlAddresses(response, url).isEmpty(), url);
    }
  }

  @Test
  void getSnapControlAddresses_insecureEndhostApi_snapRequired_explainsWhy() {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
    ScionRuntimeException e =
        assertThrows(
            ScionRuntimeException.class,
            () -> LocalAsFromPathService.getSnapControlAddresses(response, "http://192.0.2.1:80"));
    assertTrue(e.getMessage().contains("https"), e.getMessage());
    assertTrue(e.getMessage().contains(Constants.ENV_SNAP_CONTROL_PLANE), e.getMessage());

    // With an explicit SNAP control service, the advertised ones are just ignored.
    System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, "https://snap.example.com");
    try {
      assertTrue(
          LocalAsFromPathService.getSnapControlAddresses(response, "http://192.0.2.1:80")
              .isEmpty());
    } finally {
      System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
    }
  }

  private static Underlays.UdpUnderlay udpUnderlayWithOneRouter() {
    return Underlays.UdpUnderlay.newBuilder()
        .addRouters(
            Underlays.Router.newBuilder().setIsdAs(UDP_ISD_AS).setAddress("10.0.0.1:31000").build())
        .build();
  }

  private static Underlays.SnapUnderlay snapUnderlayWithOneNode() {
    return Underlays.SnapUnderlay.newBuilder()
        .addSnaps(
            Underlays.Snap.newBuilder()
                .setAddress("https://snap.example.com:5001")
                .addIsdAses(SNAP_ISD_AS)
                .build())
        .build();
  }

  /** Minimal mock for the {@code UnderlayService/ListUnderlays} RPC. */
  private static class MockEndhostApi extends SimpleHttpServer {
    private final Underlays.ListUnderlaysResponse response;

    private MockEndhostApi(Underlays.ListUnderlaysResponse response) {
      super(0);
      this.response = response;
    }

    static MockEndhostApi start(Underlays.ListUnderlaysResponse response) throws IOException {
      MockEndhostApi server = new MockEndhostApi(response);
      server.start();
      return server;
    }

    String getUrl() {
      return "http://127.0.0.1:" + getListeningPort();
    }

    @Override
    public Response serve(Session session) {
      byte[] body = response.toByteArray();
      return newFixedLengthResponse(
          Response.Status.OK, "application/proto", new ByteArrayInputStream(body), body.length);
    }
  }
}
