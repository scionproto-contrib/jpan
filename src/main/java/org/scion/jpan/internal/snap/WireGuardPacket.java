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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

final class WireGuardPacket {
  static final int TYPE_HANDSHAKE_INIT = 1;
  static final int TYPE_HANDSHAKE_RESPONSE = 2;
  static final int TYPE_COOKIE_REPLY = 3;
  static final int TYPE_DATA = 4;

  static final int HANDSHAKE_INIT_LEN = 148;
  // SNAP-specific: the encrypted payload carries the assigned address (20 bytes) instead of
  // nothing.
  static final int HANDSHAKE_RESPONSE_LEN = 112;
  static final int COOKIE_REPLY_LEN = 64;

  private WireGuardPacket() {}

  static int packetType(byte[] packet) {
    return packetType(packet, packet.length);
  }

  /** The type of the datagram in {@code packet[0, length)}, or -1 if it is too short. */
  static int packetType(byte[] packet, int length) {
    if (length < 4) {
      return -1;
    }
    return ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  /** Builds a handshake init with mac1 and mac2 set to zeros. */
  static byte[] buildHandshakeInit(int senderIndex, byte[] noisePayload108) {
    ByteBuffer out = ByteBuffer.allocate(HANDSHAKE_INIT_LEN).order(ByteOrder.LITTLE_ENDIAN);
    out.putInt(TYPE_HANDSHAKE_INIT);
    out.putInt(senderIndex);
    out.put(noisePayload108);
    return out.array();
  }

  static HandshakeResponse parseHandshakeResponse(byte[] packet) {
    if (packet.length != HANDSHAKE_RESPONSE_LEN) {
      return null;
    }
    ByteBuffer in = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
    int type = in.getInt();
    if (type != TYPE_HANDSHAKE_RESPONSE) {
      return null;
    }
    int senderIndex = in.getInt();
    int receiverIndex = in.getInt();
    byte[] noisePayload68 = new byte[68];
    in.get(noisePayload68);
    return new HandshakeResponse(senderIndex, receiverIndex, noisePayload68);
  }

  /**
   * Parses a cookie reply: type(4) || receiver index(4) || nonce(24) || encrypted cookie(16+16).
   */
  static CookieReply parseCookieReply(byte[] packet) {
    if (packet.length != COOKIE_REPLY_LEN) {
      return null;
    }
    ByteBuffer in = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
    int type = in.getInt();
    if (type != TYPE_COOKIE_REPLY) {
      return null;
    }
    int receiverIndex = in.getInt();
    byte[] nonce = new byte[24];
    in.get(nonce);
    byte[] encryptedCookie = new byte[32];
    in.get(encryptedCookie);
    return new CookieReply(receiverIndex, nonce, encryptedCookie);
  }

  /** Length of the header of a data packet, i.e. the offset of the ciphertext. */
  static final int DATA_HEADER_LEN = 16;

  /**
   * @return a data packet with the header set and room for {@code ciphertextLen} bytes of
   *     ciphertext at {@link #DATA_HEADER_LEN}, so that it can be encrypted in place.
   */
  static byte[] newDataPacket(int receiverIndex, long counter, int ciphertextLen) {
    byte[] packet = new byte[DATA_HEADER_LEN + ciphertextLen];
    ByteBuffer.wrap(packet)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(TYPE_DATA)
        .putInt(receiverIndex)
        .putLong(counter);
    return packet;
  }

  /**
   * @param packet the datagram in {@code packet[0, length)}
   * @return the parsed header; the ciphertext is not copied, see {@link DataPacket#packet}.
   */
  static DataPacket parseDataPacket(byte[] packet, int length) {
    if (length < DATA_HEADER_LEN) {
      return null;
    }
    ByteBuffer in = ByteBuffer.wrap(packet, 0, length).order(ByteOrder.LITTLE_ENDIAN);
    int type = in.getInt();
    if (type != TYPE_DATA) {
      return null;
    }
    int receiverIndex = in.getInt();
    long counter = in.getLong();
    return new DataPacket(receiverIndex, counter, packet, length);
  }

  /**
   * Parses the SNAP socket address that a handshake response carries (encrypted) as the client's
   * assigned tunnel address: ipVersion(1) + reserved(1) + port(2) + ip(16), big-endian. An IPv4
   * address occupies the last 4 bytes of the ip field.
   *
   * @throws IllegalArgumentException if the encoding is invalid
   */
  static InetSocketAddress parseSocketAddress(byte[] encoded) {
    if (encoded.length != 20) {
      throw new IllegalArgumentException("SNAP socket address encoding must be 20 bytes");
    }
    ByteBuffer in = ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN);
    int ipVersion = Byte.toUnsignedInt(in.get());
    int reserved = Byte.toUnsignedInt(in.get());
    if (reserved != 0) {
      throw new IllegalArgumentException(
          "SNAP socket address reserved byte is non-zero: " + reserved);
    }
    int port = Short.toUnsignedInt(in.getShort());
    byte[] ipBytes = new byte[16];
    in.get(ipBytes);
    byte[] ip;
    if (ipVersion == 0x04) {
      ip = Arrays.copyOfRange(ipBytes, 12, 16);
    } else if (ipVersion == 0x06) {
      ip = ipBytes;
    } else {
      throw new IllegalArgumentException(
          "unsupported SNAP socket address IP version: " + ipVersion);
    }
    try {
      return new InetSocketAddress(InetAddress.getByAddress(ip), port);
    } catch (UnknownHostException e) {
      throw new IllegalStateException("cannot happen for a 4 or 16 byte address", e);
    }
  }

  static final class HandshakeResponse {
    final int senderIndex;
    final int receiverIndex;
    final byte[] noisePayload68;

    HandshakeResponse(int senderIndex, int receiverIndex, byte[] noisePayload68) {
      this.senderIndex = senderIndex;
      this.receiverIndex = receiverIndex;
      this.noisePayload68 = noisePayload68;
    }
  }

  static final class CookieReply {
    final int receiverIndex;
    final byte[] nonce;
    final byte[] encryptedCookie;

    CookieReply(int receiverIndex, byte[] nonce, byte[] encryptedCookie) {
      this.receiverIndex = receiverIndex;
      this.nonce = nonce;
      this.encryptedCookie = encryptedCookie;
    }
  }

  static final class DataPacket {
    final int receiverIndex;
    final long counter;
    // The datagram is packet[0, length); the ciphertext starts at DATA_HEADER_LEN.
    final byte[] packet;
    final int length;

    DataPacket(int receiverIndex, long counter, byte[] packet, int length) {
      this.receiverIndex = receiverIndex;
      this.counter = counter;
      this.packet = packet;
      this.length = length;
    }

    int ciphertextLength() {
      return length - DATA_HEADER_LEN;
    }
  }
}
