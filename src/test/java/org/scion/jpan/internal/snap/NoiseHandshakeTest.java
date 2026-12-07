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

package org.scion.jpan.internal.snap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.junit.jupiter.api.Test;

/** NoiseHandshake does no I/O, so the init can be checked without a SNAP server. */
class NoiseHandshakeTest {

  private static final int MAC1_OFFSET = WireGuardPacket.HANDSHAKE_INIT_LEN - 32;
  private static final int MAC2_OFFSET = WireGuardPacket.HANDSHAKE_INIT_LEN - 16;

  private final SecureRandom random = new SecureRandom();

  private NoiseHandshake.Initiation newInitiation(int localIndex, byte[] cookie) throws Exception {
    X25519PrivateKeyParameters localStatic = new X25519PrivateKeyParameters(random);
    byte[] peerStatic = new X25519PrivateKeyParameters(random).generatePublicKey().getEncoded();
    return NoiseHandshake.createInitiation(
        localIndex,
        peerStatic,
        localStatic,
        localStatic.generatePublicKey().getEncoded(),
        new byte[32],
        cookie,
        random);
  }

  @Test
  void createInitiation_withoutCookie_hasInitLayoutAndZeroMac2() throws Exception {
    NoiseHandshake.Initiation init = newInitiation(42, null);

    assertEquals(WireGuardPacket.HANDSHAKE_INIT_LEN, init.packet.length);
    ByteBuffer header = ByteBuffer.wrap(init.packet).order(ByteOrder.LITTLE_ENDIAN);
    assertEquals(WireGuardPacket.TYPE_HANDSHAKE_INIT, header.getInt());
    assertEquals(42, header.getInt());
    assertArrayEquals(init.mac1, Arrays.copyOfRange(init.packet, MAC1_OFFSET, MAC2_OFFSET));
    assertArrayEquals(new byte[16], mac2(init.packet));
  }

  @Test
  void setMac2_withCookie_setsMac2AndNullCookieClearsIt() throws Exception {
    byte[] cookie = new byte[16];
    random.nextBytes(cookie);
    NoiseHandshake.Initiation init = newInitiation(7, cookie);
    byte[] mac2 = mac2(init.packet);
    assertFalse(Arrays.equals(new byte[16], mac2));

    // mac2 depends only on the cookie and the packet before mac2, so it can be recomputed.
    NoiseHandshake.setMac2(init.packet, null);
    assertArrayEquals(new byte[16], mac2(init.packet));
    NoiseHandshake.setMac2(init.packet, cookie);
    assertArrayEquals(mac2, mac2(init.packet));
  }

  private static byte[] mac2(byte[] initPacket) {
    return Arrays.copyOfRange(initPacket, MAC2_OFFSET, WireGuardPacket.HANDSHAKE_INIT_LEN);
  }

  @Test
  void timestamps_areStrictlyIncreasing_acrossThreads() throws Exception {
    // All tunnels of a service share one static key; the data plane rejects an initiation whose
    // timestamp is not later than the last one for that key.
    int threads = 4;
    int perThread = 10_000;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<long[]>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        futures.add(
            pool.submit(
                () -> {
                  long[] stamps = new long[perThread];
                  for (int i = 0; i < perThread; i++) {
                    stamps[i] = NoiseHandshake.nextTimestampNanos();
                  }
                  return stamps;
                }));
      }
      Set<Long> all = new HashSet<>();
      for (Future<long[]> f : futures) {
        long[] stamps = f.get(10, TimeUnit.SECONDS);
        for (int i = 1; i < stamps.length; i++) {
          assertTrue(stamps[i] > stamps[i - 1]);
        }
        for (long stamp : stamps) {
          assertTrue(all.add(stamp), "duplicate timestamp");
        }
      }
    } finally {
      pool.shutdownNow();
    }
    // Close to the wall clock.
    long diffMillis =
        TimeUnit.NANOSECONDS.toMillis(NoiseHandshake.nextTimestampNanos())
            - System.currentTimeMillis();
    assertTrue(Math.abs(diffMillis) < 5000, "diff=" + diffMillis);
  }
}
