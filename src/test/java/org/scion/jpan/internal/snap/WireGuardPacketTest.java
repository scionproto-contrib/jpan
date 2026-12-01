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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class WireGuardPacketTest {

  // -------------------------------------------------------------------------
  // parseSocketAddress()
  // -------------------------------------------------------------------------

  @Test
  void parseSocketAddress_wrongLength_throwsIllegalArgumentException() {
    assertThrows(
        IllegalArgumentException.class, () -> WireGuardPacket.parseSocketAddress(new byte[19]));
  }

  @Test
  void parseSocketAddress_nonZeroReservedByte_throwsIllegalArgumentException() {
    byte[] encoded = new byte[20];
    encoded[0] = 0x04;
    encoded[1] = 0x01; // reserved byte must be zero
    assertThrows(IllegalArgumentException.class, () -> WireGuardPacket.parseSocketAddress(encoded));
  }

  // No existing test infrastructure exercises the IPv6 case on its own (MockSnapService always
  // encodes IPv4), so it's covered here alongside IPv4.
  @ParameterizedTest
  @CsvSource({"4, 10.0.0.1, 12345", "6, ::1, 54321"})
  void parseSocketAddress_variousIpVersions_returnsCorrectAddress(
      int ipVersion, String ip, int port) throws UnknownHostException {
    InetSocketAddress expected = new InetSocketAddress(InetAddress.getByName(ip), port);

    InetSocketAddress actual = WireGuardPacket.parseSocketAddress(encode(ipVersion, expected));

    assertEquals(expected, actual);
  }

  @Test
  void parseSocketAddress_unsupportedIpVersion_throwsIllegalArgumentException() {
    byte[] encoded = new byte[20];
    encoded[0] = 0x09; // neither 0x04 (IPv4) nor 0x06 (IPv6)
    assertThrows(IllegalArgumentException.class, () -> WireGuardPacket.parseSocketAddress(encoded));
  }

  /** Mirrors the wire format {@code WireGuardPacket.parseSocketAddress} expects. */
  private static byte[] encode(int ipVersion, InetSocketAddress addr) {
    ByteBuffer out = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
    out.put((byte) ipVersion);
    out.put((byte) 0x00);
    out.putShort((short) addr.getPort());
    byte[] rawIp = addr.getAddress().getAddress();
    byte[] ipField = new byte[16];
    if (ipVersion == 0x04) {
      System.arraycopy(rawIp, 0, ipField, 12, 4);
    } else {
      System.arraycopy(rawIp, 0, ipField, 0, 16);
    }
    out.put(ipField);
    return out.array();
  }
}
