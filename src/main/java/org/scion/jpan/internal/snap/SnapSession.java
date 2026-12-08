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

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keys, counters and replay window of one established WireGuard session. Thread-safe: {@link
 * #encrypt} and {@link #decrypt} may be called concurrently, also by several threads each.
 */
final class SnapSession {

  private static final Logger log = LoggerFactory.getLogger(SnapSession.class);

  final int localIndex;
  private final int peerIndex;
  private final byte[] sendKey;
  private final byte[] recvKey;
  final InetSocketAddress localTunnelAddress;
  private final long establishedAtNanos;
  // The counter (nonce) of the next data packet sent. Concurrent senders may put their packets on
  // the wire in a different order than their counters, which the peer's replay window tolerates.
  private final AtomicLong sendCounter = new AtomicLong();
  // Each session has its own counter space, hence its own replay window. It has its own monitor,
  // so that decrypting never waits for encrypting.
  private final ReplayWindow replayWindow = new ReplayWindow();

  SnapSession(int localIndex, int peerIndex, NoiseHandshake.Keys keys, long establishedAtNanos) {
    this.localIndex = localIndex;
    this.peerIndex = peerIndex;
    this.sendKey = keys.sendKey;
    this.recvKey = keys.recvKey;
    this.localTunnelAddress = keys.assignedAddress;
    this.establishedAtNanos = establishedAtNanos;
  }

  /**
   * @param nowNanos the current time of the clock that {@code establishedAtNanos} is taken from
   * @return how long ago this session was established
   */
  long ageNanos(long nowNanos) {
    return nowNanos - establishedAtNanos;
  }

  /**
   * Encrypts the remaining bytes of {@code plaintext}, which is consumed.
   *
   * @return the WireGuard data packet carrying {@code plaintext}; an empty plaintext is a
   *     keepalive.
   */
  byte[] encrypt(ByteBuffer plaintext) {
    long counter = sendCounter.getAndIncrement();
    int len = plaintext.remaining();
    byte[] packet =
        WireGuardPacket.newDataPacket(peerIndex, counter, len + NoiseHandshake.AEAD_TAG_LEN);
    byte[] in;
    int inOff;
    if (plaintext.hasArray()) {
      in = plaintext.array();
      inOff = plaintext.arrayOffset() + plaintext.position();
      plaintext.position(plaintext.limit());
    } else {
      // Encrypted in place, behind the header.
      plaintext.get(packet, WireGuardPacket.DATA_HEADER_LEN, len);
      in = packet;
      inOff = WireGuardPacket.DATA_HEADER_LEN;
    }
    try {
      NoiseHandshake.aeadChaCha20Seal(
          sendKey, counter, in, inOff, len, null, packet, WireGuardPacket.DATA_HEADER_LEN);
    } catch (InvalidCipherTextException e) {
      throw new IllegalStateException("cannot happen when encrypting", e);
    }
    return packet;
  }

  /**
   * Decrypts the packet in place: the plaintext overwrites the ciphertext, i.e. it starts at {@link
   * WireGuardPacket#DATA_HEADER_LEN} of {@code packet.packet}.
   *
   * @return the length of the plaintext, or -1 if the packet is a replay or could not be
   *     authenticated (the packet may then have been overwritten).
   */
  int decrypt(WireGuardPacket.DataPacket packet) {
    // Cheap pre-check before the AEAD; the authoritative check+mark follows after authentication.
    if (!replayWindow.willAccept(packet.counter)) {
      log.debug("SNAP decrypt: replayed or invalid counter {}", packet.counter);
      return -1;
    }
    int len;
    try {
      len =
          NoiseHandshake.aeadChaCha20Open(
              recvKey,
              packet.counter,
              packet.packet,
              WireGuardPacket.DATA_HEADER_LEN,
              packet.ciphertextLength(),
              null,
              packet.packet,
              WireGuardPacket.DATA_HEADER_LEN);
    } catch (InvalidCipherTextException e) {
      log.debug("SNAP decrypt: AEAD failure (counter={})", packet.counter);
      return -1;
    }
    // Only mark the counter as seen after successful authentication, otherwise forged packets
    // could advance the window.
    // markReceived() re-checks atomically, so a concurrent decrypt() of the same packet on
    // another thread cannot deliver it twice.
    if (!replayWindow.markReceived(packet.counter)) {
      log.debug("SNAP decrypt: replayed or invalid counter {}", packet.counter);
      return -1;
    }
    return len;
  }
}
