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
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keys, counters and replay window of one established WireGuard session. Thread-safe: {@link
 * #encrypt} may be called concurrently with {@link #decrypt}.
 */
final class SnapSession {

  private static final Logger log = LoggerFactory.getLogger(SnapSession.class);

  final int localIndex;
  private final int peerIndex;
  private final byte[] sendKey;
  private final byte[] recvKey;
  final InetSocketAddress localTunnelAddress;
  final long establishedAtNanos;
  // Guarded by `this`.
  private long sendNonce;
  // Each session has its own counter space, hence its own replay window. It is guarded by its own
  // monitor, so that decrypting never waits for encrypting.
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
   * @return the WireGuard data packet carrying {@code plaintext}; an empty plaintext is a
   *     keepalive.
   */
  synchronized byte[] encrypt(byte[] plaintext) {
    try {
      long nonce = sendNonce++;
      // Encrypt directly into the packet, behind its header.
      byte[] packet =
          WireGuardPacket.newDataPacket(
              peerIndex, nonce, plaintext.length + NoiseHandshake.AEAD_TAG_LEN);
      NoiseHandshake.aeadChaCha20Seal(
          sendKey,
          nonce,
          plaintext,
          0,
          plaintext.length,
          null,
          packet,
          WireGuardPacket.DATA_HEADER_LEN);
      return packet;
    } catch (InvalidCipherTextException e) {
      throw new IllegalStateException("cannot happen when encrypting", e);
    }
  }

  /**
   * @return the plaintext, or {@code null} if the packet is a replay or could not be authenticated.
   */
  byte[] decrypt(WireGuardPacket.DataPacket packet) {
    // Cheap pre-check before the AEAD; the authoritative check+mark follows after authentication.
    if (!replayWindowWillAccept(packet.counter)) {
      log.debug("SNAP decrypt: replayed or invalid counter {}", packet.counter);
      return null;
    }
    byte[] result;
    try {
      result =
          NoiseHandshake.aeadChaCha20Open(
              recvKey,
              packet.counter,
              packet.packet,
              WireGuardPacket.DATA_HEADER_LEN,
              packet.ciphertextLength(),
              null);
    } catch (InvalidCipherTextException e) {
      log.debug("SNAP decrypt: AEAD failure (counter={})", packet.counter);
      return null;
    }
    // Only mark the counter as seen after successful authentication, otherwise forged packets
    // could advance the window.
    // markReceived() re-checks atomically, so a concurrent decrypt() of the same packet on
    // another thread cannot deliver it twice.
    if (!replayWindowMarkReceived(packet.counter)) {
      log.debug("SNAP decrypt: replayed or invalid counter {}", packet.counter);
      return null;
    }
    log.debug("SNAP decrypt: ok, plaintext {} bytes (counter={})", result.length, packet.counter);
    return result;
  }

  private boolean replayWindowWillAccept(long counter) {
    synchronized (replayWindow) {
      return replayWindow.willAccept(counter);
    }
  }

  private boolean replayWindowMarkReceived(long counter) {
    synchronized (replayWindow) {
      return replayWindow.markReceived(counter);
    }
  }
}
