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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.scion.jpan.api.SnapScionDatagramChannelTest.DST_ADDRESS;
import static org.scion.jpan.api.SnapScionDatagramChannelTest.DST_IA;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.*;
import org.scion.jpan.testutil.MockEchoServer;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.TestUtil;

/** {@link ScionDatagramSocket} with SNAP, see {@link SnapScionDatagramChannelTest}. */
class SnapScionDatagramSocketTest {

  @AfterEach
  void afterEach() {
    Scion.closeDefault();
  }

  @Test
  void send_isEchoed() throws Exception {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112");
        MockEchoServer mirror = MockEchoServer.start()) {
      nw.getSnapService().relayTo(mirror.getAddress());
      ScionService service = Scion.defaultService();
      Path path = service.getPaths(DST_IA, DST_ADDRESS).get(0);

      try (ScionDatagramSocket socket = ScionDatagramSocket.newBuilder().service(service).open()) {
        byte[] sent = {1, 2, 3};
        socket.send(new ScionDatagramPacket(sent, 3, path));
        assertArrayEquals(sent, TestUtil.receiveWithRetry(socket));
      }
    }
  }
}
