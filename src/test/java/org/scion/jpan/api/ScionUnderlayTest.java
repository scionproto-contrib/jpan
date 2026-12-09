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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.*;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.selectors.PathSelectorWithRefresh;
import org.scion.jpan.testutil.MockEchoServer;
import org.scion.jpan.testutil.MockNetwork;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.TestUtil;

/** A service offers one or more underlays; a channel uses exactly one of them. */
class ScionUnderlayTest {

  // Same AS as the client: the path has an empty raw path.
  private static final long DST_IA = ScionUtil.parseIA("1-ff00:0:112");
  private static final InetSocketAddress DST_ADDRESS =
      new InetSocketAddress(InetAddress.getLoopbackAddress(), 12345);
  private static final String TOPO_FILE = "topologies/tiny4/ASff00_0_112/topology.json";

  @AfterEach
  void afterEach() {
    Scion.closeDefault();
  }

  @Test
  void udpOnly_singleUnderlay() throws IOException {
    try (Scion.CloseableService service = Scion.newServiceWithTopologyFile(TOPO_FILE)) {
      List<ScionUnderlay> underlays = service.getUnderlays();
      assertEquals(1, underlays.size());
      ScionUnderlay udp = underlays.get(0);
      assertSame(udp, service.getDefaultUnderlay());
      assertSame(service, udp.getService());
      assertEquals(ScionUnderlay.Type.UDP, udp.getType());
      assertTrue(udp.getAddresses().isEmpty());
      assertEquals(service.getLocalIsdAsList(), udp.getLocalIsdAses());
      assertTrue(udp.getLocalIsdAses().contains(DST_IA));

      try (ScionDatagramChannel channel = ScionDatagramChannel.open(service)) {
        assertSame(udp, channel.getUnderlay());
      }
    }
  }

  @Test
  void channelWithoutService_hasNoUnderlay() throws IOException {
    try (ScionDatagramChannel channel = ScionDatagramChannel.newBuilder().service(null).open()) {
      assertNull(channel.getService());
      assertNull(channel.getUnderlay());
    }
  }

  @Test
  void builder_underlayImpliesService() throws IOException {
    try (Scion.CloseableService service = Scion.newServiceWithTopologyFile(TOPO_FILE)) {
      ScionUnderlay udp = service.getDefaultUnderlay();
      try (ScionDatagramChannel channel = ScionDatagramChannel.newBuilder().underlay(udp).open()) {
        assertSame(service, channel.getService());
        assertSame(udp, channel.getUnderlay());
      }
    }
  }

  @Test
  void builder_rejectsUnderlayOfOtherService() throws IOException {
    try (Scion.CloseableService serviceA = Scion.newServiceWithTopologyFile(TOPO_FILE);
        Scion.CloseableService serviceB = Scion.newServiceWithTopologyFile(TOPO_FILE)) {
      ScionUnderlay underlayA = serviceA.getDefaultUnderlay();
      ScionDatagramChannel.Builder builder =
          ScionDatagramChannel.newBuilder().service(serviceB).underlay(underlayA);
      assertThrows(IllegalArgumentException.class, builder::open);

      ScionDatagramChannel.Builder builderNull =
          ScionDatagramChannel.newBuilder().service(null).underlay(underlayA);
      assertThrows(IllegalArgumentException.class, builderNull::open);

      ScionSocketAddress dst = ScionSocketAddress.from(DST_IA, DST_ADDRESS);
      assertThrows(IllegalArgumentException.class, () -> serviceB.getPaths(dst, underlayA));
    }
  }

  @Test
  void scmpResponder_rejectsSnapUnderlay() {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      ScionUnderlay snap = Scion.defaultService().getDefaultUnderlay();
      assertEquals(ScionUnderlay.Type.SNAP, snap.getType());
      ScmpResponder.Builder builder = Scmp.newResponderBuilder();
      assertThrows(IllegalArgumentException.class, () -> builder.setUnderlay(snap));
    }
  }

  @Test
  void snap_udpAndSnapUnderlays() throws IOException {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      ScionService service = Scion.defaultService();
      List<ScionUnderlay> underlays = service.getUnderlays();
      assertEquals(2, underlays.size());
      ScionUnderlay udp = underlays.get(0);
      ScionUnderlay snap = underlays.get(1);
      assertEquals(ScionUnderlay.Type.UDP, udp.getType());
      assertEquals(ScionUnderlay.Type.SNAP, snap.getType());
      // SNAP mode: SNAP is the default.
      assertSame(snap, service.getDefaultUnderlay());
      assertEquals(1, snap.getAddresses().size());

      // Paths of the SNAP underlay have no first hop, paths of the UDP underlay do.
      ScionSocketAddress dst = ScionSocketAddress.from(DST_IA, DST_ADDRESS);
      Path snapPath = service.getPaths(dst).get(0);
      assertSame(snap, snapPath.getUnderlay());
      assertNull(snapPath.getFirstHopAddress());
      Path udpPath = service.getPaths(dst, udp).get(0);
      assertSame(udp, udpPath.getUnderlay());
      assertNotNull(udpPath.getFirstHopAddress());
      assertSame(udp, udpPath.copy(DST_ADDRESS.getAddress(), 4321).getUnderlay());

      try (ScionDatagramChannel snapChannel = service.openChannel();
          ScionDatagramChannel udpChannel =
              ScionDatagramChannel.newBuilder().underlay(udp).open()) {
        assertSame(snap, snapChannel.getUnderlay());
        assertSame(udp, udpChannel.getUnderlay());
      }
    }
  }

  @Test
  void snap_sendWithPathOfOtherUnderlay_isRejected() throws IOException {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      ScionService service = Scion.defaultService();
      ScionUnderlay udp = service.getUnderlays().get(0);
      ScionSocketAddress dst = ScionSocketAddress.from(DST_IA, DST_ADDRESS);
      Path snapPath = service.getPaths(dst).get(0);
      Path udpPath = service.getPaths(dst, udp).get(0);
      ByteBuffer data = ByteBuffer.wrap(new byte[] {1, 2, 3});

      try (ScionDatagramChannel udpChannel =
          ScionDatagramChannel.newBuilder().underlay(udp).open()) {
        assertThrows(IllegalArgumentException.class, () -> udpChannel.send(data, snapPath));
        assertThrows(IllegalArgumentException.class, () -> udpChannel.connect(snapPath));
      }

      try (ScionDatagramChannel snapChannel = service.openChannel()) {
        assertThrows(IllegalArgumentException.class, () -> snapChannel.send(data, udpPath));
        // The path of its own underlay works.
        byte[] sent = {1, 2, 3};
        snapChannel.send(ByteBuffer.wrap(sent), snapPath);
        assertArrayEquals(sent, TestUtil.receiveWithRetry(snapChannel));
      }
    }
  }

  @Test
  void pathSelector_usesUnderlayOfChannel() throws IOException {
    MockNetwork.startTiny();
    try {
      ScionService service = Scion.defaultService();
      ScionUnderlay udp = service.getDefaultUnderlay();
      try (ScionDatagramChannel channel = ScionDatagramChannel.newBuilder().underlay(udp).open()) {
        channel.connect(MockNetwork.getTinyServerAddress());
        assertSame(udp, channel.getConnectionPath().getUnderlay());
      }
    } finally {
      MockNetwork.stopTiny();
    }
  }

  @Test
  void builder_isReusable() throws IOException {
    try (Scion.CloseableService serviceA = Scion.newServiceWithTopologyFile(TOPO_FILE);
        Scion.CloseableService serviceB = Scion.newServiceWithTopologyFile(TOPO_FILE)) {
      ScionDatagramChannel.Builder builder = ScionDatagramChannel.newBuilder();
      try (ScionDatagramChannel channel = builder.service(serviceA).open()) {
        assertSame(serviceA.getDefaultUnderlay(), channel.getUnderlay());
      }
      try (ScionDatagramChannel channel = builder.service(serviceB).open()) {
        assertSame(serviceB.getDefaultUnderlay(), channel.getUnderlay());
      }
      try (ScionDatagramChannel channel = builder.service(null).open()) {
        assertNull(channel.getUnderlay());
      }
    }
  }

  @Test
  void getPaths_nullUnderlay_isRejected() throws IOException {
    try (Scion.CloseableService service = Scion.newServiceWithTopologyFile(TOPO_FILE)) {
      ScionSocketAddress dst = ScionSocketAddress.from(DST_IA, DST_ADDRESS);
      assertThrows(IllegalArgumentException.class, () -> service.getPaths(dst, null));
      assertThrows(
          IllegalArgumentException.class, () -> service.lookupPaths("localhost", 12345, null));
    }
  }

  @Test
  void sendWithPathOfOtherServiceInSameAs_isAccepted() throws IOException {
    try (Scion.CloseableService serviceA = Scion.newServiceWithTopologyFile(TOPO_FILE);
        Scion.CloseableService serviceB = Scion.newServiceWithTopologyFile(TOPO_FILE)) {
      ScionSocketAddress dst = ScionSocketAddress.from(DST_IA, DST_ADDRESS);
      Path pathA = serviceA.getPaths(dst).get(0);
      assertSame(serviceA.getDefaultUnderlay(), pathA.getUnderlay());
      try (ScionDatagramChannel channelB = ScionDatagramChannel.open(serviceB)) {
        assertDoesNotThrow(() -> channelB.send(ByteBuffer.wrap(new byte[] {1}), pathA));
      }
    }
  }

  @Test
  void pathSelectorFactory_defaultMethod_rejectsNonDefaultUnderlay() {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      ScionService service = Scion.defaultService();
      ScionUnderlay udp = service.getUnderlays().get(0);
      ScionUnderlay snap = service.getDefaultUnderlay();
      assertNotSame(udp, snap);
      PathSelectorFactory factory = s -> PathSelectorWithRefresh.create(s, PathPolicy.DEFAULT);
      assertThrows(UnsupportedOperationException.class, () -> factory.createPathSelector(udp));
      assertNotNull(factory.createPathSelector(snap));
    }
  }
}
