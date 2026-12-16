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
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.util.Config;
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

    LocalAS localAS =
        LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(SNAP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_snapUdpMode_withSnapAndUdp_returnsSnapFirstThenUdp() throws IOException {
    // "snap;udp": SNAP is preferred, UDP follows as fallback. Whether the SNAP data plane is
    // actually available is only known later (ScionService), so both entries are returned, each
    // with its own ISD-AS.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty());

    assertEquals(2, list.size());
    LocalAS snapAS = list.get(0);
    assertTrue(snapAS.isSnap());
    assertEquals(Collections.singletonList(SNAP_ISD_AS), snapAS.getIsdAses());
    LocalAS udpAS = list.get(1);
    assertFalse(udpAS.isSnap());
    assertEquals(Collections.singletonList(UDP_ISD_AS), udpAS.getIsdAses());
    assertNull(udpAS.getSnapControlAddress());
  }

  @Test
  void create_udpSnapMode_withSnapAndUdp_returnsUdpFirstThenSnap() throws IOException {
    // The order of the underlay mode entries decides the order of the entries.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp;snap");

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty());

    assertEquals(2, list.size());
    assertFalse(list.get(0).isSnap());
    assertEquals(Collections.singletonList(UDP_ISD_AS), list.get(0).getIsdAses());
    assertTrue(list.get(1).isSnap());
    assertEquals(Collections.singletonList(SNAP_ISD_AS), list.get(1).getIsdAses());
  }

  @Test
  void create_snapRequired_noUsableSnapEntry_throws() throws IOException {
    // The "snap" field is present but its list is empty (no usable SNAP entry). "snap" mode is
    // strict: the advertised UDP routers are not used as fallback.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(Underlays.SnapUnderlay.newBuilder().build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    String url = mock.getUrl();
    TrcStore trcStore = TrcStore.createEmpty();
    Exception e =
        assertThrows(
            ScionRuntimeException.class, () -> LocalAsFromPathService.create(url, null, trcStore));
    // The message names the underlay mode that found no entry.
    assertTrue(e.getMessage().contains("[SNAP]"), e.getMessage());
  }

  @Test
  void create_explicitModes_returnsOnlyThoseModes() throws IOException {
    // The modes passed in take precedence over the configured ones.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");

    List<LocalAS> list =
        LocalAsFromPathService.create(
            mock.getUrl(),
            null,
            TrcStore.createEmpty(),
            Collections.singletonList(Config.UnderlayMode.UDP));

    assertEquals(1, list.size());
    assertFalse(list.get(0).isSnap());
  }

  @Test
  void create_explicitSnapControlService_returnsOneSnapEntry() throws IOException {
    // One SNAP entry for the explicitly configured SNAP control service, with the ISD-AS of the
    // first advertised SNAP node.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(
                        Underlays.Snap.newBuilder()
                            .setAddress("https://snap-a.example.com:5001")
                            .addIsdAses(SNAP_ISD_AS))
                    .addSnaps(
                        Underlays.Snap.newBuilder()
                            .setAddress("https://snap-b.example.com:5001")
                            .addIsdAses(ScionUtil.parseIA("64-3:0:0"))))
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
    System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, "https://snap.example.com");
    try {
      List<LocalAS> list =
          LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty());

      assertEquals(1, list.size());
      assertTrue(list.get(0).isSnap());
      assertEquals(Collections.singletonList(SNAP_ISD_AS), list.get(0).getIsdAses());
      assertEquals("https://snap.example.com", list.get(0).getSnapControlAddress());
    } finally {
      System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
    }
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

    LocalAS localAS =
        LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(UDP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_multipleSnapNodes_returnsOneLocalAsPerNode() throws IOException {
    // When the endhost API advertises more than one SNAP node -- e.g. because this host can reach
    // two tenant ASes through two different SNAP nodes -- each node becomes its own LocalAS, in
    // the advertised order, with its own control address and ISD-AS set.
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

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty());

    assertEquals(2, list.size());
    LocalAS snapA = list.get(0);
    assertTrue(snapA.isSnap());
    assertEquals("https://snap-a.example.com:5001", snapA.getSnapControlAddress());
    assertEquals(Collections.singletonList(SNAP_ISD_AS), snapA.getIsdAses());
    LocalAS snapB = list.get(1);
    assertTrue(snapB.isSnap());
    assertEquals("https://snap-b.example.com:5001", snapB.getSnapControlAddress());
    assertEquals(Collections.singletonList(secondSnapIsdAs), snapB.getIsdAses());
  }

  @Test
  void createSnaps_secureEndhostApi_usesAdvertisedAddresses() {
    // https, or plain http to a loopback address.
    for (String url : new String[] {"https://endhost.example.com", "http://127.0.0.1:8080"}) {
      List<LocalAS> snaps = createSnaps(url);
      assertEquals(1, snaps.size(), url);
      assertEquals("https://snap.example.com:5001", snaps.get(0).getSnapControlAddress(), url);
    }
  }

  @Test
  void createSnaps_insecureEndhostApi_ignoresAdvertisedAddresses() {
    // An on-path attacker could replace them: they would receive the SNAP token.
    for (String url : new String[] {"http://192.0.2.1:8080", "http://endhost.example.com"}) {
      assertTrue(createSnaps(url).isEmpty(), url);
    }
  }

  private static List<LocalAS> createSnaps(String endhostApiUrl) {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    return LocalAsFromPathService.createSnaps(
        response.getSnap(), Collections.emptyList(), endhostApiUrl, null, TrcStore.createEmpty());
  }

  @Test
  void createSnaps_snapNodeWithoutIsdAs_isIgnored() {
    // Without ISD-AS, no paths could be found through it.
    Underlays.SnapUnderlay snaps =
        Underlays.SnapUnderlay.newBuilder()
            .addSnaps(Underlays.Snap.newBuilder().setAddress("https://snap-a.example.com:5001"))
            .addSnaps(
                Underlays.Snap.newBuilder()
                    .setAddress("https://snap-b.example.com:5001")
                    .addIsdAses(SNAP_ISD_AS))
            .build();
    List<LocalAS> list =
        LocalAsFromPathService.createSnaps(
            snaps,
            Collections.emptyList(),
            "https://endhost.example.com",
            null,
            TrcStore.createEmpty());
    assertEquals(1, list.size());
    assertEquals("https://snap-b.example.com:5001", list.get(0).getSnapControlAddress());
  }

  @Test
  void create_snapUdpMode_snapNodeWithoutIsdAs_usesUdpOnly() throws IOException {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(Underlays.Snap.newBuilder().setAddress("https://snap.example.com")))
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), null, TrcStore.createEmpty());

    assertEquals(1, list.size());
    assertFalse(list.get(0).isSnap());
    assertEquals(Collections.singletonList(UDP_ISD_AS), list.get(0).getIsdAses());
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

    LocalAS localAS =
        LocalAsFromPathService.create(candidates, null, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(UDP_ISD_AS), localAS.getIsdAses());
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
