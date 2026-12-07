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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.scion.jpan.*;
import org.scion.jpan.internal.util.IPHelper;
import org.scion.jpan.testutil.*;

/**
 * {@link ScionDatagramChannel} with SNAP, configured via system properties ({@link
 * MockNetwork2#startSnap}). The mock SNAP data plane relays packets to a {@link MockEchoServer}, so
 * sent data comes back through the tunnel.
 */
class SnapScionDatagramChannelTest {

  // Same AS as the client: the path has an empty raw path, so the echoed packet is a valid reply.
  static final long DST_IA = ScionUtil.parseIA("1-ff00:0:112");
  static final InetSocketAddress DST_ADDRESS =
      new InetSocketAddress(InetAddress.getLoopbackAddress(), 12345);

  @AfterEach
  void afterEach() {
    Scion.closeDefault();
  }

  @Test
  void send_path_isEchoed() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      ScionService service = Scion.defaultService();
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);

      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        assertNull(channel.getOverrideSourceAddress());
        byte[] sent = {1, 2, 3};
        channel.send(ByteBuffer.wrap(sent), path);
        // The source address is the tunnel address assigned by the data plane.
        assertNotNull(channel.getOverrideSourceAddress());
        assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void bindOrConnect_performsHandshake(boolean connect) throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      ScionService service = Scion.defaultService();
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);
      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        assertEquals(0, nw.getSnapService().getHandshakeCount());
        // Before, the first handshake happened with the first send or receive.
        if (connect) {
          channel.connect(path);
        } else {
          channel.bind(null);
        }
        assertEquals(1, nw.getSnapService().getHandshakeCount());
      }
    }
  }

  @Test
  void close_abortsHandshakeInBind() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      nw.getSnapService().dropHandshakeInits(100);
      ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(Scion.defaultService()).open();
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        Future<?> bind = pool.submit(() -> channel.bind(null));
        TestUtil.waitFor(
            () -> nw.getSnapService().getHandshakeInitCount() >= 1, 5000, "handshake init");
        // Before, close() waited for the lock that bind() holds during the handshake (up to 90 s).
        Future<?> close =
            pool.submit(
                () -> {
                  channel.close();
                  return null;
                });
        assertThrows(ExecutionException.class, () -> bind.get(2, TimeUnit.SECONDS));
        close.get(2, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
        channel.close();
      }
    }
  }

  @Test
  void send_withApiKey_isEchoed() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapApiTokenService aaService = MockSnapApiTokenService.start();
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      nw.useSnapApiKey(aaService);
      ScionService service = Scion.defaultService();
      assertEquals(1, aaService.getIssuedTokenCount());
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);

      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        byte[] sent = {1, 2, 3};
        channel.send(ByteBuffer.wrap(sent), path);
        assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
      }
      assertTrue(
          nw.getSnapService().getControlRequestTokens().stream()
              .allMatch(MockSnapApiTokenService.SNAP_TOKEN::equals));
    }
  }

  @Test
  void send_address_isEchoed() throws Exception {
    // Sending to an address requires the service to look up a path.
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      ScionService service = Scion.defaultService();

      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        channel.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        ScionSocketAddress dst = PackageVisibilityHelper.toSSA("1-ff00:0:112", DST_ADDRESS);
        byte[] sent = {1, 2, 3};
        channel.send(ByteBuffer.wrap(sent), dst);
        assertNotNull(channel.getOverrideSourceAddress());
        assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
      }
    }
  }

  /**
   * Regression test: the response path of a packet with a non-empty path used to be built with the
   * local border router of the path's last interface, which a SNAP client does not know.
   */
  @Test
  void receive_withNonEmptyPath_doesNotRequireBorderRouter() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      ScionService service = Scion.defaultService();
      // Remote AS: the echoed path's last hop is an interface of 1-ff00:0:111.
      Path path = service.getPaths(ScionUtil.parseIA("1-ff00:0:111"), DST_ADDRESS).get(0);
      assertTrue(path.getRawPath().length > 0);

      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        byte[] sent = {1, 2, 3};
        channel.send(ByteBuffer.wrap(sent), path);
        assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
      }
    }
  }

  interface ChannelConsumer {
    void accept(ScionDatagramChannel channel) throws IOException;
  }

  @Test
  void open_isBlockingByDefault() throws Exception {
    // Like a DatagramChannel, and like the plain UDP underlay.
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        ScionDatagramChannel channel = ScionDatagramChannel.open()) {
      assertNotNull(nw.getSnapService());
      assertTrue(channel.isBlocking());
    }
  }

  @ParameterizedTest
  @CsvSource({"true, true", "false, true", "true, false", "false, false"})
  void isBlocking(boolean isBlocking, boolean useRead) throws Exception {
    ChannelConsumer fn =
        useRead
            ? channel -> channel.read(ByteBuffer.allocate(100))
            : channel -> channel.receive(ByteBuffer.allocate(100));
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      InetSocketAddress address =
          new InetSocketAddress(IPHelper.toInetAddress("testIP", "127.0.0.1"), 12345);
      MockDNS.install("1-ff00:0:112", address.getAddress());
      AtomicBoolean wasBlocking = new AtomicBoolean(true);
      try (ScionDatagramChannel channel = ScionDatagramChannel.open()) {
        channel.connect(address);
        channel.configureBlocking(isBlocking);
        assertEquals(isBlocking, channel.isBlocking());
        ManagedThread t = ManagedThread.newBuilder().build();
        t.submit(
            mtn -> {
              try {
                mtn.reportStarted();
                fn.accept(channel);
                // Only reached with a non-blocking channel: nothing is sent.
                wasBlocking.set(false);
              } catch (IOException e) {
                // ignore
              }
            });
        t.join(300);
        assertEquals(isBlocking, wasBlocking.get());
      }
    }
  }
}
