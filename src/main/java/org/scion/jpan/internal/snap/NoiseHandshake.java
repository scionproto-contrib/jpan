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
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.digests.Blake2sDigest;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;

/**
 * The initiator side of the SNAP-specific WireGuard (Noise IK) handshake from ana-gotatun, plus the
 * WireGuard cryptographic primitives. No I/O and no mutable state, except for the timestamp source
 * of handshake initiations (see {@link #tai64nStamp()}), so every step can be tested in isolation.
 */
final class NoiseHandshake {

  private static final byte[] LABEL_MAC1 = "mac1----".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] LABEL_COOKIE = "cookie--".getBytes(StandardCharsets.US_ASCII);
  // The standard WireGuard values: Ci = HASH(CONSTRUCTION), Hi = HASH(Ci || IDENTIFIER).
  private static final byte[] INITIAL_CHAIN_KEY =
      b2sHash("Noise_IKpsk2_25519_ChaChaPoly_BLAKE2s".getBytes(StandardCharsets.US_ASCII));
  private static final byte[] INITIAL_CHAIN_HASH =
      b2sHash(
          INITIAL_CHAIN_KEY,
          "WireGuard v1 zx2c4 Jason@zx2c4.com".getBytes(StandardCharsets.US_ASCII));
  private static final int KEY_LEN = 32;

  /**
   * Like the Rust client (scion-sdk {@code snap-tun}), no PSK is used, i.e. it is all zeros. The
   * PSK share that the SNAP control plane returns on registration is ignored, as there.
   */
  private static final byte[] PRESHARED_KEY = new byte[KEY_LEN];

  /**
   * A cookie from a cookie reply is valid for 120s (the responder rotates its cookie secret every
   * two minutes); like the WireGuard reference implementation, stop using it 5s early to allow for
   * latency.
   */
  static final long COOKIE_VALID_NANOS = TimeUnit.SECONDS.toNanos(120 - 5);

  /** Offset of mac2 in a handshake init, i.e. length of the data covered by mac2. */
  private static final int HANDSHAKE_INIT_MAC2_OFFSET = WireGuardPacket.HANDSHAKE_INIT_LEN - 16;

  private NoiseHandshake() {}

  /** The initiator state of one handshake initiation. */
  static final class Initiation {
    final int localIndex;
    final X25519PrivateKeyParameters ephemeralPrivate;
    final byte[] chainingKey;
    final byte[] hash;
    final byte[] packet;
    // The AAD of the encrypted cookie in a cookie reply to this init.
    final byte[] mac1;

    private Initiation(
        int localIndex,
        X25519PrivateKeyParameters ephemeralPrivate,
        byte[] chainingKey,
        byte[] hash,
        byte[] packet,
        byte[] mac1) {
      this.localIndex = localIndex;
      this.ephemeralPrivate = ephemeralPrivate;
      this.chainingKey = chainingKey;
      this.hash = hash;
      this.packet = packet;
      this.mac1 = mac1;
    }
  }

  /** The outcome of a completed handshake. */
  static final class Keys {
    final byte[] sendKey;
    final byte[] recvKey;
    final InetSocketAddress assignedAddress;

    Keys(byte[] sendKey, byte[] recvKey, InetSocketAddress assignedAddress) {
      this.sendKey = sendKey;
      this.recvKey = recvKey;
      this.assignedAddress = assignedAddress;
    }
  }

  /**
   * Builds a fresh handshake initiation with a new ephemeral key.
   *
   * @param cookie the cookie of the last cookie reply, for mac2; {@code null} if there is none.
   */
  static Initiation createInitiation(
      int localIndex,
      byte[] peerStatic,
      X25519PrivateKeyParameters localStaticPrivate,
      byte[] localStaticPublic,
      byte[] cookie,
      SecureRandom random)
      throws InvalidCipherTextException {
    X25519PublicKeyParameters peerStaticPublic = new X25519PublicKeyParameters(peerStatic, 0);

    X25519PrivateKeyParameters ephemeralPrivate = new X25519PrivateKeyParameters(random);
    byte[] ephemeralPublic = ephemeralPrivate.generatePublicKey().getEncoded();

    byte[] chainingKey = Arrays.copyOf(INITIAL_CHAIN_KEY, KEY_LEN);
    byte[] hash = Arrays.copyOf(INITIAL_CHAIN_HASH, KEY_LEN);
    hash = b2sHash(hash, peerStatic);
    hash = b2sHash(hash, ephemeralPublic);
    chainingKey = b2sHmac(b2sHmac(chainingKey, ephemeralPublic), new byte[] {0x01});

    byte[] temp = b2sHmac(chainingKey, diffieHellman(ephemeralPrivate, peerStaticPublic));
    chainingKey = b2sHmac(temp, new byte[] {0x01});
    byte[] key = b2sHmac(temp, chainingKey, new byte[] {0x02});
    byte[] encryptedStatic = aeadChaCha20Seal(key, 0, localStaticPublic, hash);

    hash = b2sHash(hash, encryptedStatic);
    temp = b2sHmac(chainingKey, diffieHellman(localStaticPrivate, peerStaticPublic));
    chainingKey = b2sHmac(temp, new byte[] {0x01});
    key = b2sHmac(temp, chainingKey, new byte[] {0x02});
    byte[] encryptedTimestamp = aeadChaCha20Seal(key, 0, tai64nStamp(), hash);

    hash = b2sHash(hash, encryptedTimestamp);

    byte[] noisePayload = new byte[108];
    ByteBuffer.wrap(noisePayload).put(ephemeralPublic).put(encryptedStatic).put(encryptedTimestamp);
    byte[] packet = WireGuardPacket.buildHandshakeInit(localIndex, noisePayload);
    byte[] mac1 = computeMac1(packet, peerStatic);
    System.arraycopy(mac1, 0, packet, packet.length - 32, 16);
    setMac2(packet, cookie);
    return new Initiation(localIndex, ephemeralPrivate, chainingKey, hash, packet, mac1);
  }

  /**
   * Completes the handshake with the responder's response to {@code init}.
   *
   * @throws InvalidCipherTextException if the response could not be authenticated, e.g. because of
   *     a wrong server key.
   * @throws IllegalArgumentException if the (authenticated) assigned address is invalid.
   */
  static Keys complete(
      Initiation init,
      WireGuardPacket.HandshakeResponse response,
      X25519PrivateKeyParameters localStaticPrivate)
      throws InvalidCipherTextException {
    byte[] hash = init.hash;
    byte[] chainingKey = init.chainingKey;
    byte[] responseEphemeral = Arrays.copyOfRange(response.noisePayload68, 0, 32);
    byte[] responseSocketAddrCipher = Arrays.copyOfRange(response.noisePayload68, 32, 68);
    X25519PublicKeyParameters responseEphemeralPublic =
        new X25519PublicKeyParameters(responseEphemeral, 0);

    hash = b2sHash(hash, responseEphemeral);
    byte[] temp = b2sHmac(chainingKey, responseEphemeral);
    chainingKey = b2sHmac(temp, new byte[] {0x01});
    temp = b2sHmac(chainingKey, diffieHellman(init.ephemeralPrivate, responseEphemeralPublic));
    chainingKey = b2sHmac(temp, new byte[] {0x01});
    temp = b2sHmac(chainingKey, diffieHellman(localStaticPrivate, responseEphemeralPublic));
    chainingKey = b2sHmac(temp, new byte[] {0x01});
    temp = b2sHmac(chainingKey, PRESHARED_KEY);
    chainingKey = b2sHmac(temp, new byte[] {0x01});
    byte[] temp2 = b2sHmac(temp, chainingKey, new byte[] {0x02});
    byte[] key = b2sHmac(temp, temp2, new byte[] {0x03});
    hash = b2sHash(hash, temp2);

    byte[] assignedSockAddr =
        aeadChaCha20Open(
            key, 0, responseSocketAddrCipher, 0, responseSocketAddrCipher.length, hash);
    InetSocketAddress assignedAddress = WireGuardPacket.parseSocketAddress(assignedSockAddr);

    byte[] temp1 = b2sHmac(chainingKey, new byte[0]);
    byte[] sendKey = b2sHmac(temp1, new byte[] {0x01});
    byte[] recvKey = b2sHmac(temp1, sendKey, new byte[] {0x02});
    return new Keys(sendKey, recvKey, assignedAddress);
  }

  /**
   * Sets mac2 of the handshake init: MAC(cookie, init[0:offsetof(mac2)]) if a cookie is given, all
   * zeros otherwise.
   */
  static void setMac2(byte[] initPacket, byte[] cookie) {
    byte[] mac2 =
        cookie != null
            ? b2sKeyedMac16(cookie, Arrays.copyOf(initPacket, HANDSHAKE_INIT_MAC2_OFFSET))
            : new byte[16];
    System.arraycopy(mac2, 0, initPacket, HANDSHAKE_INIT_MAC2_OFFSET, 16);
  }

  /**
   * Decrypts the cookie of a cookie reply.
   *
   * @param mac1 mac1 of the handshake init that the reply answers, the AAD of the encrypted cookie
   * @throws InvalidCipherTextException if the cookie could not be decrypted
   */
  static byte[] decryptCookie(WireGuardPacket.CookieReply reply, byte[] peerStatic, byte[] mac1)
      throws InvalidCipherTextException {
    // encrypted_cookie = XAEAD(HASH(LABEL_COOKIE || responder.static_public), nonce, cookie,
    //                          last_sent_msg.mac1)
    byte[] key = b2sHash(LABEL_COOKIE, peerStatic);
    return XChaCha20Poly1305.open(key, reply.nonce, reply.encryptedCookie, mac1);
  }

  /**
   * @param message a handshake message
   * @param receiverStaticPublic the static public key of the receiver of the message
   * @return whether mac1 = MAC(HASH(LABEL_MAC1 || receiver.static_public), msg[0:offsetof(mac1)])
   */
  static boolean hasValidMac1(byte[] message, byte[] receiverStaticPublic) {
    int mac1Offset = message.length - 32;
    return MessageDigest.isEqual(
        computeMac1(message, receiverStaticPublic),
        Arrays.copyOfRange(message, mac1Offset, mac1Offset + 16));
  }

  /** mac1 = MAC(HASH(LABEL_MAC1 || receiver.static_public), msg[0:offsetof(mac1)]). */
  private static byte[] computeMac1(byte[] message, byte[] receiverStaticPublic) {
    byte[] key = b2sHash(LABEL_MAC1, receiverStaticPublic);
    return b2sKeyedMac16(key, Arrays.copyOf(message, message.length - 32));
  }

  private static byte[] diffieHellman(
      X25519PrivateKeyParameters privateKey, X25519PublicKeyParameters publicKey)
      throws InvalidCipherTextException {
    byte[] secret = new byte[32];
    try {
      privateKey.generateSecret(publicKey, secret, 0);
    } catch (IllegalStateException e) {
      // BouncyCastle rejects a low-order public key (all-zero shared secret). Report it like any
      // other key that does not authenticate.
      throw new InvalidCipherTextException("X25519 agreement failed: " + e.getMessage());
    }
    return secret;
  }

  /** Length of the Poly1305 authentication tag that the AEAD appends to the ciphertext. */
  static final int AEAD_TAG_LEN = 16;

  private static final byte[] NO_AAD = new byte[0];

  private static byte[] aeadChaCha20Seal(byte[] key, long counter, byte[] data, byte[] aad)
      throws InvalidCipherTextException {
    byte[] out = new byte[data.length + AEAD_TAG_LEN];
    aeadChaCha20Seal(key, counter, data, 0, data.length, aad, out, 0);
    return out;
  }

  /**
   * Encrypts {@code data[off, off+len)} and writes the ciphertext with its tag ({@code len +
   * AEAD_TAG_LEN} bytes) to {@code out[outOff, ...)}, without intermediate copies.
   *
   * @param aad the associated data, or {@code null} for none
   */
  static void aeadChaCha20Seal(
      byte[] key, long counter, byte[] data, int off, int len, byte[] aad, byte[] out, int outOff)
      throws InvalidCipherTextException {
    ChaCha20Poly1305 cipher = initCipher(true, key, counter, aad);
    int written = cipher.processBytes(data, off, len, out, outOff);
    cipher.doFinal(out, outOff + written);
  }

  /**
   * Decrypts and authenticates the ciphertext with its tag in {@code data[off, off+len)}.
   *
   * @param aad the associated data, or {@code null} for none
   * @return the plaintext ({@code len - AEAD_TAG_LEN} bytes)
   * @throws InvalidCipherTextException if the ciphertext could not be authenticated
   */
  static byte[] aeadChaCha20Open(
      byte[] key, long counter, byte[] data, int off, int len, byte[] aad)
      throws InvalidCipherTextException {
    if (len < AEAD_TAG_LEN) {
      throw new InvalidCipherTextException("ciphertext shorter than the tag");
    }
    byte[] out = new byte[len - AEAD_TAG_LEN];
    aeadChaCha20Open(key, counter, data, off, len, aad, out, 0);
    return out;
  }

  /**
   * Decrypts and authenticates the ciphertext with its tag in {@code data[off, off+len)} and writes
   * the plaintext ({@code len - AEAD_TAG_LEN} bytes) to {@code out[outOff, ...)}. {@code out} may
   * be {@code data} with {@code outOff == off}, i.e. the ciphertext is decrypted in place. If the
   * ciphertext cannot be authenticated, {@code out} may still have been overwritten.
   *
   * @param aad the associated data, or {@code null} for none
   * @return the length of the plaintext
   * @throws InvalidCipherTextException if the ciphertext could not be authenticated
   */
  static int aeadChaCha20Open(
      byte[] key, long counter, byte[] data, int off, int len, byte[] aad, byte[] out, int outOff)
      throws InvalidCipherTextException {
    if (len < AEAD_TAG_LEN) {
      throw new InvalidCipherTextException("ciphertext shorter than the tag");
    }
    ChaCha20Poly1305 cipher = initCipher(false, key, counter, aad);
    int written = cipher.processBytes(data, off, len, out, outOff);
    written += cipher.doFinal(out, outOff + written);
    return written;
  }

  // One cipher per thread, initialized for every message, instead of a new one per message. Each
  // use initializes, processes and finalizes it without calling anything else that uses it.
  private static final ThreadLocal<ChaCha20Poly1305> CIPHER =
      ThreadLocal.withInitial(ChaCha20Poly1305::new);

  private static ChaCha20Poly1305 initCipher(
      boolean encrypt, byte[] key, long counter, byte[] aad) {
    byte[] nonce = new byte[12];
    ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN).putLong(4, counter);
    ChaCha20Poly1305 cipher = CIPHER.get();
    cipher.init(
        encrypt, new AEADParameters(new KeyParameter(key), 128, nonce, aad != null ? aad : NO_AAD));
    return cipher;
  }

  // Like scion-sdk's TimeStamper (wgx-proto): the wall clock is read once, later timestamps are
  // derived from the monotonic clock, so a step of the wall clock cannot make them go backwards.
  private static final long WALL_CLOCK_AT_START_NANOS =
      TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());
  private static final long NANO_TIME_AT_START = System.nanoTime();
  // The last timestamp (nanoseconds since the epoch) that was issued.
  private static final AtomicLong LAST_STAMP_NANOS = new AtomicLong();

  /**
   * @return nanoseconds since the epoch, strictly increasing: the data plane rejects an init that
   *     is not newer than the last one of the same (shared) static key.
   */
  static long nextTimestampNanos() {
    long now = WALL_CLOCK_AT_START_NANOS + (System.nanoTime() - NANO_TIME_AT_START);
    return LAST_STAMP_NANOS.updateAndGet(last -> Math.max(now, last + 1));
  }

  /** The TAI64N timestamp of a handshake initiation, see {@link #nextTimestampNanos()}. */
  private static byte[] tai64nStamp() {
    final long tai64Base = (1L << 62) + 37;
    long stampNanos = nextTimestampNanos();
    long secs = Math.floorDiv(stampNanos, 1_000_000_000L);
    long nanos = Math.floorMod(stampNanos, 1_000_000_000L);
    ByteBuffer out = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
    out.putLong(secs + tai64Base);
    out.putInt((int) nanos);
    return out.array();
  }

  private static byte[] b2sHash(byte[]... data) {
    Blake2sDigest digest = new Blake2sDigest(256);
    for (byte[] d : data) {
      digest.update(d, 0, d.length);
    }
    byte[] out = new byte[32];
    digest.doFinal(out, 0);
    return out;
  }

  private static byte[] b2sHmac(byte[] key, byte[]... data) {
    HMac hmac = new HMac(new Blake2sDigest(256));
    hmac.init(new KeyParameter(key));
    for (byte[] d : data) {
      hmac.update(d, 0, d.length);
    }
    byte[] out = new byte[32];
    hmac.doFinal(out, 0);
    return out;
  }

  private static byte[] b2sKeyedMac16(byte[] key, byte[] data1) {
    Blake2sDigest digest = new Blake2sDigest(key, 16, null, null);
    digest.update(data1, 0, data1.length);
    byte[] out = new byte[16];
    digest.doFinal(out, 0);
    return out;
  }
}
