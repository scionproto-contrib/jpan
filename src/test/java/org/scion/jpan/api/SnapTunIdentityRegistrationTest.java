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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Path;
import org.scion.jpan.Scion;
import org.scion.jpan.ScionDatagramChannel;
import org.scion.jpan.ScionService;
import org.scion.jpan.testutil.MockEchoServer;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.MockSnapApiTokenService;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.TestUtil;

/**
 * Registration of the client identity ({@code RegisterSnapTunIdentity}) via the channel API. The
 * identity is only registered if the data plane advertises a snap-tun control address, see {@link
 * MockSnapService#enableSnapTunControlAddress()}.
 */
class SnapTunIdentityRegistrationTest {

  private static final long DST_IA = SnapScionDatagramChannelTest.DST_IA;
  private static final InetSocketAddress DST_ADDRESS = SnapScionDatagramChannelTest.DST_ADDRESS;

  @AfterEach
  void afterEach() {
    Scion.closeDefault();
  }

  @Test
  void send_withSnapTunControlAdvertised_registersTunIdentityAndCompletesHandshake()
      throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      MockSnapService snap = nw.getSnapService();
      snap.relayTo(mirror.getAddress());
      snap.enableSnapTunControlAddress();
      assertEquals(0, snap.getRegisterIdentityCallCount());

      ScionService service = Scion.defaultService();
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);
      assertNotNull(path);

      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        byte[] sent = {1, 2, 3};
        channel.send(ByteBuffer.wrap(sent), path);

        assertEquals(1, snap.getRegisterIdentityCallCount());
        assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
      }
    }
  }

  @Test
  void twoChannels_shareTunIdentity_registeredOnce() throws Exception {
    // Like the Rust client, all SNAP tunnels of a service share one identity.
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      MockSnapService snap = nw.getSnapService();
      snap.relayTo(mirror.getAddress());
      snap.enableSnapTunControlAddress();

      ScionService service = Scion.defaultService();
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);
      for (int i = 0; i < 2; i++) {
        try (ScionDatagramChannel channel =
            ScionDatagramChannel.newBuilder().service(service).open()) {
          byte[] sent = {(byte) i};
          channel.send(ByteBuffer.wrap(sent), path);
          assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
        }
      }
      assertEquals(2, snap.getHandshakeCount());
      assertEquals(1, snap.getRegisterIdentityCallCount());
    }
  }

  @Test
  void tokenRenewal_reRegistersTunIdentityWithNewToken() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockSnapApiTokenService aaService = MockSnapApiTokenService.startWithJwt(3);
        MockEchoServer mirror = MockEchoServer.start()) {
      MockSnapService snap = nw.getSnapService();
      snap.relayTo(mirror.getAddress());
      snap.enableSnapTunControlAddress();
      snap.rejectExpiredJwt();
      nw.useSnapApiKey(aaService);

      ScionService service = Scion.defaultService();
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);
      try (ScionDatagramChannel channel =
          ScionDatagramChannel.newBuilder().service(service).open()) {
        channel.send(ByteBuffer.wrap(new byte[] {1, 2, 3}), path);
        assertNotNull(TestUtil.receiveWithRetry(channel));
        assertEquals(1, snap.getRegisterIdentityCallCount());
        String firstToken = snap.getRegisterIdentityTokens().get(0);
        assertEquals(1, aaService.getIssuedTokenCount());

        // The token is renewed before it expires and the identity is re-registered with it.
        TestUtil.waitFor(() -> snap.getRegisterIdentityCallCount() >= 2, 5000, "re-registration");
        assertTrue(aaService.getIssuedTokenCount() >= 2);
        assertNotEquals(firstToken, snap.getRegisterIdentityTokens().get(1));

        // The tunnel still works after the first token has expired.
        TestUtil.waitFor(
            () -> MockSnapApiTokenService.isExpiredJwt(firstToken), 5000, "token expiry");
        byte[] sent = {4, 5, 6};
        channel.send(ByteBuffer.wrap(sent), path);
        assertArrayEquals(sent, TestUtil.receiveWithRetry(channel));
      }
    }
  }
}
