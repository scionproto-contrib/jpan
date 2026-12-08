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

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Encryption from any kind of buffer and in-place decryption of {@link SnapSession}. */
class SnapSessionTest {

  private static final InetSocketAddress ADDRESS = new InetSocketAddress("10.0.0.1", 12345);

  private final SecureRandom random = new SecureRandom();
  private final byte[] keyA = randomBytes(32);
  private final byte[] keyB = randomBytes(32);
  private final SnapSession sender =
      new SnapSession(1, 2, new NoiseHandshake.Keys(keyA, keyB, ADDRESS), 0);
  private final SnapSession receiver =
      new SnapSession(2, 1, new NoiseHandshake.Keys(keyB, keyA, ADDRESS), 0);

  @Test
  void heapBuffer_roundTrip() {
    byte[] plaintext = randomBytes(1000);
    ByteBuffer buffer = ByteBuffer.wrap(plaintext);
    assertArrayEquals(plaintext, decrypt(sender.encrypt(buffer)));
    assertEquals(0, buffer.remaining(), "the plaintext must be consumed");
  }

  @Test
  void heapBufferWithOffset_roundTrip() {
    byte[] array = randomBytes(1000);
    // A slice has an array offset, and position/limit within it.
    ByteBuffer slice = ByteBuffer.wrap(array, 100, 800).slice();
    slice.position(50).limit(700);
    byte[] expected = Arrays.copyOfRange(array, 150, 800);
    assertArrayEquals(expected, decrypt(sender.encrypt(slice)));
    assertEquals(700, slice.position());
  }

  @Test
  void directBuffer_roundTrip() {
    byte[] plaintext = randomBytes(1000);
    ByteBuffer direct = ByteBuffer.allocateDirect(1000);
    direct.put(plaintext).flip();
    assertArrayEquals(plaintext, decrypt(sender.encrypt(direct)));
    assertEquals(0, direct.remaining());
  }

  @Test
  void keepalive_roundTrip() {
    assertArrayEquals(new byte[0], decrypt(sender.encrypt(ByteBuffer.allocate(0))));
  }

  @Test
  void tamperedPacket_isRejected() {
    byte[] packet = sender.encrypt(ByteBuffer.wrap(randomBytes(100)));
    packet[packet.length - 1] ^= 1;
    WireGuardPacket.DataPacket parsed = WireGuardPacket.parseDataPacket(packet, packet.length);
    assertEquals(-1, receiver.decrypt(parsed));
  }

  @Test
  void concurrentSenders_useDistinctCounters() throws Exception {
    int threads = 4;
    int perThread = 500;
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<List<byte[]>>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        futures.add(
            executor.submit(
                () -> {
                  List<byte[]> packets = new ArrayList<>();
                  for (int i = 0; i < perThread; i++) {
                    packets.add(sender.encrypt(ByteBuffer.wrap(randomBytes(64))));
                  }
                  return packets;
                }));
      }
      Set<Long> counters = new HashSet<>();
      List<WireGuardPacket.DataPacket> all = new ArrayList<>();
      for (Future<List<byte[]>> f : futures) {
        for (byte[] packet : f.get()) {
          WireGuardPacket.DataPacket parsed =
              WireGuardPacket.parseDataPacket(packet, packet.length);
          assertTrue(counters.add(parsed.counter), "counter used twice: " + parsed.counter);
          all.add(parsed);
        }
      }
      assertEquals(threads * perThread, counters.size());
      // In counter order: the replay window only tolerates 1024 reordered packets.
      all.sort(Comparator.comparingLong(p -> p.counter));
      for (WireGuardPacket.DataPacket parsed : all) {
        assertEquals(64, receiver.decrypt(parsed));
      }
    } finally {
      executor.shutdownNow();
    }
  }

  /** Decrypts in place, in a buffer that is larger than the datagram. */
  private byte[] decrypt(byte[] packet) {
    byte[] buffer = Arrays.copyOf(packet, packet.length + 100);
    WireGuardPacket.DataPacket parsed = WireGuardPacket.parseDataPacket(buffer, packet.length);
    int len = receiver.decrypt(parsed);
    assertTrue(len >= 0, "decryption failed");
    return Arrays.copyOfRange(
        buffer, WireGuardPacket.DATA_HEADER_LEN, WireGuardPacket.DATA_HEADER_LEN + len);
  }

  private byte[] randomBytes(int n) {
    byte[] bytes = new byte[n];
    random.nextBytes(bytes);
    return bytes;
  }
}
