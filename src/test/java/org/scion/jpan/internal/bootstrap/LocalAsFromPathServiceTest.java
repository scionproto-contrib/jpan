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

    LocalAS localAS = LocalAsFromPathService.create(mock.getUrl(), TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(SNAP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_autoMode_withSnapAndUdp_returnsSnapFirstThenUdp() throws IOException {
    // "auto": SNAP is preferred, UDP follows as fallback. Whether the SNAP data plane is
    // actually available is only known later (ScionService), so both entries are returned, each
    // with its own ISD-AS.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), TrcStore.createEmpty());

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
  void create_udpMode_withSnapAndUdp_returnsUdpOnly() throws IOException {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp");

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), TrcStore.createEmpty());

    assertEquals(1, list.size());
    assertFalse(list.get(0).isSnap());
    assertEquals(Collections.singletonList(UDP_ISD_AS), list.get(0).getIsdAses());
  }

  @Test
  void create_autoMode_snapNodeWithoutIsdAs_usesUdpOnly() throws IOException {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(Underlays.Snap.newBuilder().setAddress("https://snap.example.com")))
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");

    List<LocalAS> list = LocalAsFromPathService.create(mock.getUrl(), TrcStore.createEmpty());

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

    LocalAS localAS = LocalAsFromPathService.create(candidates, TrcStore.createEmpty()).get(0);

    assertEquals(Collections.singletonList(UDP_ISD_AS), localAS.getIsdAses());
  }

  @Test
  void create_emptyUdpField_isNotUsable() throws IOException {
    // An empty "udp" field (no routers) is not a usable UDP underlay.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(Underlays.UdpUnderlay.newBuilder().build())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    String url = mock.getUrl();
    TrcStore trcStore = TrcStore.createEmpty();

    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp");
    assertThrows(ScionRuntimeException.class, () -> LocalAsFromPathService.create(url, trcStore));

    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");
    List<LocalAS> list = LocalAsFromPathService.create(url, trcStore);
    assertEquals(1, list.size());
    assertTrue(list.get(0).isSnap());
  }

  @Test
  void createSnaps_insecureEndhostApi() {
    // SNAP addresses from a plain http, non-loopback endhost API are ignored; if SNAP is
    // required, that is reported with a hint.
    String url = "http://192.0.2.1:8080";
    TrcStore trcStore = TrcStore.createEmpty();
    List<LocalAS.ServiceNode> snList = Collections.emptyList();

    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");
    assertTrue(
        LocalAsFromPathService.createSnaps(snapUnderlayWithOneNode(), snList, url, null, trcStore)
            .isEmpty());

    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
    Exception e =
        assertThrows(
            ScionRuntimeException.class,
            () ->
                LocalAsFromPathService.createSnaps(
                    snapUnderlayWithOneNode(), snList, url, null, trcStore));
    assertTrue(e.getMessage().contains("https"), e.getMessage());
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
