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

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.PackageVisibilityHelper;
import org.scion.jpan.Path;
import org.scion.jpan.Scion;
import org.scion.jpan.ScionDatagramChannel;
import org.scion.jpan.testutil.MockEchoServer;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.TestUtil;

/**
 * Two services with different SNAP data planes, used concurrently by two channels. No state may
 * leak between the tunnels.
 */
class SnapScionDatagramChannelMultiServiceTest {

  private static final long DST_IA = SnapScionDatagramChannelTest.DST_IA;
  private static final InetSocketAddress DST_ADDRESS = SnapScionDatagramChannelTest.DST_ADDRESS;

  @Test
  void twoChannels_withDifferentSnapServices_handshakeConcurrentlyAndStayIndependent()
      throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapService snapA = MockSnapService.start("127.0.0.1:0");
        MockSnapService snapB = MockSnapService.start("127.0.0.1:0");
        MockEchoServer mirrorA = MockEchoServer.start();
        MockEchoServer mirrorB = MockEchoServer.start()) {
      assertNotEquals(snapA.getDataplaneAddress(), snapB.getDataplaneAddress());
      // Each data plane relays to its own mirror, so a round trip shows the right tunnel was used.
      snapA.relayTo(mirrorA.getAddress());
      snapB.relayTo(mirrorB.getAddress());

      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
      String pathServiceAddress = System.getProperty(Constants.PROPERTY_BOOTSTRAP_PATH_SERVICE);

      // Each service resolves its data plane when it is created, from the current property.
      System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, snapA.getControlUrl());
      try (Scion.CloseableService serviceA = Scion.newServiceWithEndhostApi(pathServiceAddress)) {
        System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, snapB.getControlUrl());
        try (Scion.CloseableService serviceB = Scion.newServiceWithEndhostApi(pathServiceAddress)) {

          assertEquals(
              snapA.getDataplaneAddress(),
              PackageVisibilityHelper.getSnapDataPlaneAddress(serviceA));
          assertEquals(
              snapB.getDataplaneAddress(),
              PackageVisibilityHelper.getSnapDataPlaneAddress(serviceB));
          assertNotEquals(
              PackageVisibilityHelper.getSnapDataPlaneAddress(serviceA),
              PackageVisibilityHelper.getSnapDataPlaneAddress(serviceB));

          Path pathA = serviceA.getPaths(DST_IA, DST_ADDRESS).get(0);
          Path pathB = serviceB.getPaths(DST_IA, DST_ADDRESS).get(0);

          try (ScionDatagramChannel channelA =
                  ScionDatagramChannel.newBuilder().service(serviceA).open();
              ScionDatagramChannel channelB =
                  ScionDatagramChannel.newBuilder().service(serviceB).open()) {
            assertNull(channelA.getOverrideSourceAddress());
            assertNull(channelB.getOverrideSourceAddress());

            // Both threads start their handshake at the same time.
            byte[] sentA = {1, 2, 3};
            byte[] sentB = {4, 5, 6};
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
              Future<byte[]> sendA =
                  pool.submit(
                      () -> {
                        awaitLatch(start);
                        channelA.send(ByteBuffer.wrap(sentA), pathA);
                        return TestUtil.receiveWithRetry(channelA);
                      });
              Future<byte[]> sendB =
                  pool.submit(
                      () -> {
                        awaitLatch(start);
                        channelB.send(ByteBuffer.wrap(sentB), pathB);
                        return TestUtil.receiveWithRetry(channelB);
                      });
              start.countDown();
              byte[] receivedA = sendA.get(10, TimeUnit.SECONDS);
              byte[] receivedB = sendB.get(10, TimeUnit.SECONDS);

              assertArrayEquals(sentA, receivedA);
              assertArrayEquals(sentB, receivedB);
            } finally {
              pool.shutdownNow();
            }

            assertNotNull(channelA.getOverrideSourceAddress());
            assertNotNull(channelB.getOverrideSourceAddress());
          }
        }
      } finally {
        System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
        System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
      }
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
