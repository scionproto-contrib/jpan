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

package org.scion.jpan.internal.header;

import java.nio.ByteBuffer;

/**
 * The upper-layer checksum of UDP and SCMP over SCION: the 16-bit one's complement of the one's
 * complement sum over a pseudo header and the upper-layer message.
 *
 * <p>The pseudo header consists of the destination and source ISD-AS, the destination and source
 * host addresses, the upper-layer length (32 bit) and the upper-layer protocol number (17 for UDP,
 * 202 for SCMP). See "Pseudo Header for Upper-Layer Checksum" in scionproto's
 * doc/protocols/scion-header.rst and computeChecksum() in scionproto's pkg/slayers/scion.go.
 *
 * <p>A checksum of 0 means "not computed": JPAN versions before checksum support send 0, so
 * receivers accept it. A computed checksum of 0 is sent as 0xFFFF (as in UDP over IPv4); this is
 * equivalent in one's complement arithmetic.
 *
 * <p>All methods use absolute positions and do not change the buffer's position.
 */
public final class ScionChecksum {

  /** Position of the checksum in the UDP header. */
  static final int UDP_CHECKSUM_OFFSET = 6;

  /** Position of the checksum in the SCMP header. */
  static final int SCMP_CHECKSUM_OFFSET = 2;

  private ScionChecksum() {}

  /**
   * Computes the checksum of an upper-layer message. The checksum field of the message counts as 0,
   * whatever it contains.
   *
   * @param packet the packet
   * @param start the position of the SCION common header
   * @param l4Start the position of the upper-layer (UDP or SCMP) header
   * @param l4Length the length of the upper-layer header and data
   * @param protocol the upper-layer protocol number, e.g. 17 for UDP
   * @param checksumOffset the position of the checksum field relative to {@code l4Start}
   * @return the checksum, never 0
   */
  static int compute(
      ByteBuffer packet, int start, int l4Start, int l4Length, int protocol, int checksumOffset) {
    // Pseudo header: ISD-ASes and host addresses are contiguous in the address header.
    int i2 = packet.getInt(start + 8);
    int dl = (i2 >>> 20) & 0x3;
    int sl = (i2 >>> 16) & 0x3;
    int addressStart = start + 12;
    int addressLength = 16 + (dl + 1) * 4 + (sl + 1) * 4;
    long sum = sum(packet, addressStart, addressLength, -1);
    sum += (l4Length >>> 16) + (l4Length & 0xFFFF);
    sum += protocol;
    // Upper-layer message, without its checksum field.
    sum += sum(packet, l4Start, l4Length, l4Start + checksumOffset);
    while ((sum >>> 16) != 0) {
      sum = (sum >>> 16) + (sum & 0xFFFF);
    }
    int checksum = (int) (~sum & 0xFFFF);
    return checksum == 0 ? 0xFFFF : checksum;
  }

  /**
   * @return the sum of the 16-bit words in {@code [pos, pos + length)}, skipping the word at {@code
   *     skipPos}. An odd length is padded with a zero byte.
   */
  private static long sum(ByteBuffer packet, int pos, int length, int skipPos) {
    long sum = 0;
    int end = pos + length;
    int i = pos;
    for (; i + 1 < end; i += 2) {
      if (i != skipPos) {
        sum += packet.getShort(i) & 0xFFFF;
      }
    }
    if (i < end) {
      sum += (packet.get(i) & 0xFF) << 8;
    }
    return sum;
  }

  /**
   * Verifies the checksum of an upper-layer message.
   *
   * @return true if the checksum field is 0 (not computed) or matches the computed checksum
   */
  static boolean verify(
      ByteBuffer packet, int start, int l4Start, int l4Length, int protocol, int checksumOffset) {
    int stored = packet.getShort(l4Start + checksumOffset) & 0xFFFF;
    if (stored == 0) {
      return true;
    }
    int computed = compute(packet, start, l4Start, l4Length, protocol, checksumOffset);
    // 0 and 0xFFFF are the same value in one's complement; compute() never returns 0.
    return stored == computed;
  }

  /**
   * Computes the checksum of a UDP or SCMP packet and writes it into the packet. Packets with
   * another (or an extension) next header are left unchanged.
   *
   * @param packet a complete SCION packet from position to limit, e.g. a flipped send buffer
   */
  public static void write(ByteBuffer packet) {
    int start = packet.position();
    int i1 = packet.getInt(start + 4);
    int nextHeader = i1 >>> 24;
    int hdrLenBytes = ((i1 >>> 16) & 0xFF) * 4;
    int payloadLength = i1 & 0xFFFF;
    int l4Start = start + hdrLenBytes;
    int offset;
    if (nextHeader == HeaderConstants.HdrTypes.UDP.code()) {
      offset = UDP_CHECKSUM_OFFSET;
    } else if (nextHeader == HeaderConstants.HdrTypes.SCMP.code()) {
      offset = SCMP_CHECKSUM_OFFSET;
    } else {
      return;
    }
    int checksum = compute(packet, start, l4Start, payloadLength, nextHeader, offset);
    packet.putShort(l4Start + offset, (short) checksum);
  }
}
