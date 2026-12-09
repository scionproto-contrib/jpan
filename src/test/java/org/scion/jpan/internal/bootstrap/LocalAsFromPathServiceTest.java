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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.snap.SnapUnderlayProvider;
import org.scion.jpan.proto.endhost.Underlays;
import org.scion.jpan.testutil.SimpleHttpServer;

/**
 * Covers the underlay derivation in {@link LocalAsFromPathService#create}: one UDP underlay with
 * the ISD-AS of the native routers, one SNAP underlay per distinct ISD-AS set of the advertised
 * SNAP entries (entries with the same ISD-ASes are backups of each other), and failing loudly when
 * neither is usable.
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
  void create_snapPreferred_udpAndSnap_eachUnderlayHasItsOwnIsdAs() throws IOException {
    // Both a UDP router AND a usable SNAP entry are present: both underlays are available, each
    // with its own ISD-AS.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    BootstrapResult result = create(mock.getUrl());

    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getUdp().getLocalIsdAses());
    assertEquals(1, result.getSnaps().size());
    SnapUnderlayProvider snap = result.getSnaps().get(0);
    assertEquals(Collections.singletonList(SNAP_ISD_AS), snap.getLocalIsdAses());
    assertEquals(Collections.singletonList("https://snap.example.com:5001"), snap.getAddresses());
    assertEquals(Arrays.asList(UDP_ISD_AS, SNAP_ISD_AS), result.getLocalAS().getIsdAses());
  }

  @Test
  void create_autoMode_udpAndSnap() throws IOException {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");

    BootstrapResult result = create(mock.getUrl());

    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getUdp().getLocalIsdAses());
    assertEquals(1, result.getSnaps().size());
    assertEquals(
        Collections.singletonList(SNAP_ISD_AS), result.getSnaps().get(0).getLocalIsdAses());
  }

  @Test
  void create_snapPreferred_noUsableSnapEntry_onlyUdp() throws IOException {
    // Matches the real-world observation: the "snap" field is present but its list is empty (no
    // usable SNAP entry). With native UDP routers present, bootstrapping does not fail (the
    // service fails later, because SNAP is required).
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(Underlays.SnapUnderlay.newBuilder().build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    BootstrapResult result = create(mock.getUrl());

    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getUdp().getLocalIsdAses());
    assertTrue(result.getSnaps().isEmpty());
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
  void create_snapNotPreferred_ignoresSnapEntry() throws IOException {
    // SNAP mode is not enabled: even though a usable SNAP entry is advertised, it must be
    // ignored.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(snapUnderlayWithOneNode())
            .build();
    mock = MockEndhostApi.start(response);
    // PROPERTY_UNDERLAY_MODE intentionally left unset (default is "udp").

    BootstrapResult result = create(mock.getUrl());

    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getUdp().getLocalIsdAses());
    assertTrue(result.getSnaps().isEmpty());
    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getLocalAS().getIsdAses());
  }

  @Test
  void create_multipleSnapNodes_differentIsdAses_oneUnderlayEach() throws IOException {
    // The host can reach two tenant ASes through two different SNAP nodes: each becomes its own
    // underlay with its own ISD-AS.
    long secondSnapIsdAs = ScionUtil.parseIA("64-3:0:0");
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(snapNode("https://snap-a.example.com:5001", SNAP_ISD_AS))
                    .addSnaps(snapNode("https://snap-b.example.com:5001", secondSnapIsdAs))
                    .build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    BootstrapResult result = create(mock.getUrl());

    assertNull(result.getUdp());
    assertEquals(2, result.getSnaps().size());
    SnapUnderlayProvider snapA = result.getSnaps().get(0);
    SnapUnderlayProvider snapB = result.getSnaps().get(1);
    assertEquals(Collections.singletonList(SNAP_ISD_AS), snapA.getLocalIsdAses());
    assertEquals(
        Collections.singletonList("https://snap-a.example.com:5001"), snapA.getAddresses());
    assertEquals(Collections.singletonList(secondSnapIsdAs), snapB.getLocalIsdAses());
    assertEquals(
        Collections.singletonList("https://snap-b.example.com:5001"), snapB.getAddresses());
    assertEquals(Arrays.asList(SNAP_ISD_AS, secondSnapIsdAs), result.getLocalAS().getIsdAses());
  }

  @Test
  void create_multipleSnapNodes_sameIsdAses_areBackupsInOneUnderlay() throws IOException {
    long otherIsdAs = ScionUtil.parseIA("64-3:0:0");
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(snapNode("https://snap-a.example.com:5001", SNAP_ISD_AS))
                    .addSnaps(snapNode("https://snap-c.example.com:5001", otherIsdAs))
                    // Same ISD-ASes as snap-a: a backup of snap-a.
                    .addSnaps(snapNode("https://snap-b.example.com:5001", SNAP_ISD_AS))
                    .build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    BootstrapResult result = create(mock.getUrl());

    assertEquals(2, result.getSnaps().size());
    SnapUnderlayProvider snapAB = result.getSnaps().get(0);
    assertEquals(Collections.singletonList(SNAP_ISD_AS), snapAB.getLocalIsdAses());
    assertEquals(
        Arrays.asList("https://snap-a.example.com:5001", "https://snap-b.example.com:5001"),
        snapAB.getAddresses());
    SnapUnderlayProvider snapC = result.getSnaps().get(1);
    assertEquals(Collections.singletonList(otherIsdAs), snapC.getLocalIsdAses());
  }

  @Test
  void create_snapNodeWithoutIsdAs_usesUdpIsdAs() throws IOException {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder()
            .setUdp(udpUnderlayWithOneRouter())
            .setSnap(
                Underlays.SnapUnderlay.newBuilder()
                    .addSnaps(
                        Underlays.Snap.newBuilder()
                            .setAddress("https://snap.example.com:5001")
                            .build())
                    .build())
            .build();
    mock = MockEndhostApi.start(response);
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");

    BootstrapResult result = create(mock.getUrl());

    assertEquals(1, result.getSnaps().size());
    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getSnaps().get(0).getLocalIsdAses());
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

    BootstrapResult result = create(candidates);

    assertEquals(Collections.singletonList(UDP_ISD_AS), result.getUdp().getLocalIsdAses());
  }

  @Test
  void getSnapEntries_secureEndhostApi_usesAdvertisedAddresses() {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    for (String url : new String[] {"https://endhost.example.com", "http://127.0.0.1:8080"}) {
      assertEquals(
          Collections.singletonList("https://snap.example.com:5001"),
          addresses(LocalAsFromPathService.getSnapEntries(response, url)),
          url);
    }
  }

  @Test
  void getSnapEntries_insecureEndhostApi_ignoresAdvertisedAddresses() {
    // An on-path attacker could replace them: they would receive the SNAP token.
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    for (String url : new String[] {"http://192.0.2.1:8080", "http://endhost.example.com"}) {
      assertTrue(addresses(LocalAsFromPathService.getSnapEntries(response, url)).isEmpty(), url);
    }
  }

  @Test
  void getSnapEntries_insecureEndhostApi_snapRequired_explainsWhy() {
    Underlays.ListUnderlaysResponse response =
        Underlays.ListUnderlaysResponse.newBuilder().setSnap(snapUnderlayWithOneNode()).build();
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
    ScionRuntimeException e =
        assertThrows(
            ScionRuntimeException.class,
            () -> LocalAsFromPathService.getSnapEntries(response, "http://192.0.2.1:80"));
    assertTrue(e.getMessage().contains("https"), e.getMessage());
    assertTrue(e.getMessage().contains(Constants.ENV_SNAP_CONTROL_PLANE), e.getMessage());

    // With an explicit SNAP control service, the advertised ones are just ignored.
    System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, "https://snap.example.com");
    try {
      assertTrue(LocalAsFromPathService.getSnapEntries(response, "http://192.0.2.1:80").isEmpty());
    } finally {
      System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
    }
  }

  private static BootstrapResult create(String url) {
    return LocalAsFromPathService.create(url, null, TrcStore.createEmpty());
  }

  private static List<String> addresses(List<Underlays.Snap> snaps) {
    return snaps.stream().map(Underlays.Snap::getAddress).collect(Collectors.toList());
  }

  private static Underlays.Snap snapNode(String address, long isdAs) {
    return Underlays.Snap.newBuilder().setAddress(address).addIsdAses(isdAs).build();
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
