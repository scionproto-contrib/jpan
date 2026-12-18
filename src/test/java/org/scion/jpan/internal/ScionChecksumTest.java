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

package org.scion.jpan.internal;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scion.jpan.ScionDatagramChannel;
import org.scion.jpan.ScionPathAddress;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.Scmp;
import org.scion.jpan.internal.header.HeaderConstants;
import org.scion.jpan.internal.header.ScionChecksum;
import org.scion.jpan.internal.header.ScionHeaderParser;
import org.scion.jpan.internal.header.ScmpParser;
import org.scion.jpan.testutil.ExamplePacket;
import org.scion.jpan.testutil.MockDatagramChannel;

/** UDP and SCMP checksums, see issue #359. */
@Timeout(2)
class ScionChecksumTest {

  private static final byte[][] CAPTURED = {
    ExamplePacket.PACKET_BYTES_CLIENT_E2E_PING,
    ExamplePacket.PACKET_BYTES_CLIENT_E2E_PONG,
    ExamplePacket.PACKET_BYTES_SERVER_E2E_PING,
    ExamplePacket.PACKET_BYTES_SERVER_E2E_PONG,
  };

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2, 3})
  void captured_scionprotoPackets_areValid(int index) {
    // These packets were sent by scionproto, so they carry a real checksum.
    byte[] packet = CAPTURED[index];
    assertNotEquals(0, storedChecksum(packet, 6));
    assertNull(ScionHeaderParser.validate(ByteBuffer.wrap(packet)));
    assertEquals(storedChecksum(packet, 6), referenceChecksum(packet, 6));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2, 3})
  void write_reproducesScionprotoChecksum(int index) {
    byte[] packet = CAPTURED[index].clone();
    int expected = storedChecksum(packet, 6);
    int l4 = ScionHeaderParser.extractHeaderLength(ByteBuffer.wrap(packet));
    packet[l4 + 6] = 0;
    packet[l4 + 7] = 0;
    ScionChecksum.write(ByteBuffer.wrap(packet));
    assertEquals(expected, storedChecksum(packet, 6));
  }

  @Test
  void validate_udp_modifiedPayload_fails() {
    byte[] packet = ExamplePacket.PACKET_BYTES_SERVER_E2E_PING.clone();
    packet[packet.length - 1] ^= 1;
    assertChecksumFails(packet, "Invalid UDP checksum");
  }

  @Test
  void validate_udp_modifiedSourceAddress_fails() {
    // The host addresses are part of the pseudo header.
    byte[] packet = ExamplePacket.PACKET_BYTES_SERVER_E2E_PING.clone();
    int i2 = ByteBuffer.wrap(packet).getInt(8);
    int dstLen = (((i2 >>> 20) & 0x3) + 1) * 4;
    int srcAddressPos = 12 + 16 + dstLen;
    packet[srcAddressPos] ^= 1;
    assertChecksumFails(packet, "Invalid UDP checksum");
  }

  @Test
  void validate_udp_modifiedIsdAs_fails() {
    byte[] packet = ExamplePacket.PACKET_BYTES_SERVER_E2E_PING.clone();
    packet[12 + 8 + 7] ^= 1; // last byte of the source ISD-AS
    assertChecksumFails(packet, "Invalid UDP checksum");
  }

  @Test
  void validate_udp_modifiedPath_succeeds() {
    // The path is not part of the checksum: routers update it on the way.
    byte[] packet = ExamplePacket.PACKET_BYTES_SERVER_E2E_PING.clone();
    int l4 = ScionHeaderParser.extractHeaderLength(ByteBuffer.wrap(packet));
    packet[l4 - 1] ^= 1; // last byte of the last hop field's MAC
    assertNull(ScionHeaderParser.validate(ByteBuffer.wrap(packet)));
  }

  @Test
  void validate_udp_checksumZero_isAccepted() {
    // JPAN versions before checksum support send 0.
    byte[] packet = ExamplePacket.PACKET_BYTES_SERVER_E2E_PING.clone();
    packet[packet.length - 1] ^= 1;
    int l4 = ScionHeaderParser.extractHeaderLength(ByteBuffer.wrap(packet));
    packet[l4 + 6] = 0;
    packet[l4 + 7] = 0;
    assertNull(ScionHeaderParser.validate(ByteBuffer.wrap(packet)));
  }

  @Test
  void validate_udp_invalidLength_fails() {
    byte[] packet = ExamplePacket.PACKET_BYTES_SERVER_E2E_PING.clone();
    int l4 = ScionHeaderParser.extractHeaderLength(ByteBuffer.wrap(packet));
    ByteBuffer.wrap(packet).putShort(l4 + 4, (short) (packet.length - l4 + 1));
    assertChecksumFails(packet, "Invalid UDP length");
  }

  @Test
  void udp_writtenLikeChannel_matchesReference() {
    byte[] payload = "Hello checksum!".getBytes(); // odd length
    ByteBuffer buffer = ByteBuffer.allocate(1000);
    ScionHeaderParser.write(
        buffer,
        payload.length + 8,
        0,
        ScionUtil.parseIA("1-ff00:0:110"),
        new byte[] {127, 0, 0, 1},
        ScionUtil.parseIA("2-ff00:0:210"),
        new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1},
        HeaderConstants.HdrTypes.UDP.code(),
        0);
    ScionHeaderParser.writeUdpOverlayHeader(buffer, payload.length, 12345, 23456);
    buffer.put(payload);
    byte[] packet = writeChecksum(buffer);

    assertNotEquals(0, storedChecksum(packet, 6));
    assertEquals(referenceChecksum(packet, 6), storedChecksum(packet, 6));
    assertNull(ScionHeaderParser.validate(ByteBuffer.wrap(packet)));
  }

  @Test
  void scmp_writtenLikeSender_matchesReference() {
    byte[] data = new byte[] {1, 2, 3, 4, 5};
    ByteBuffer buffer = ByteBuffer.allocate(1000);
    ScionHeaderParser.write(
        buffer,
        8 + data.length,
        0,
        ScionUtil.parseIA("1-ff00:0:110"),
        new byte[] {127, 0, 0, 1},
        ScionUtil.parseIA("1-ff00:0:110"),
        new byte[] {127, 0, 0, 2},
        HeaderConstants.HdrTypes.SCMP.code(),
        0);
    ScmpParser.buildScmpPing(buffer, Scmp.Type.INFO_128, 12345, 42, data);
    byte[] packet = writeChecksum(buffer);

    assertNotEquals(0, storedChecksum(packet, 2));
    assertEquals(referenceChecksum(packet, 2), storedChecksum(packet, 2));
    assertNull(ScionHeaderParser.validate(ByteBuffer.wrap(packet)));

    packet[packet.length - 1] ^= 1;
    assertChecksumFails(packet, "Invalid SCMP checksum");
  }

  @Test
  void channel_send_writesChecksum() throws IOException {
    // Receive a packet without ScionService, then reply on its ResponsePath.
    InetSocketAddress addr = new InetSocketAddress("127.0.0.1", 12345);
    AtomicReference<byte[]> sent = new AtomicReference<>();
    MockDatagramChannel mock = MockDatagramChannel.open();
    mock.setReceiveCallback(
        buf -> {
          buf.put(ExamplePacket.PACKET_BYTES_SERVER_E2E_PING);
          return addr;
        });
    mock.setSendCallback(
        (buf, dst) -> {
          byte[] bytes = new byte[buf.remaining()];
          buf.get(bytes);
          sent.set(bytes);
          return bytes.length;
        });
    try (ScionDatagramChannel channel = ScionDatagramChannel.open(null, mock)) {
      channel.bind(new InetSocketAddress("127.0.0.1", 12345));
      ScionPathAddress from = channel.receive(ByteBuffer.allocate(100));
      channel.send(ByteBuffer.wrap("pong".getBytes()), from.getPath());
    }
    byte[] packet = sent.get();
    assertNotNull(packet);
    assertNotEquals(0, storedChecksum(packet, 6));
    assertEquals(referenceChecksum(packet, 6), storedChecksum(packet, 6));
    assertNull(ScionHeaderParser.validate(ByteBuffer.wrap(packet)));
  }

  private static byte[] writeChecksum(ByteBuffer buffer) {
    buffer.flip();
    ScionChecksum.write(buffer);
    byte[] packet = new byte[buffer.remaining()];
    buffer.get(packet);
    return packet;
  }

  private static void assertChecksumFails(byte[] packet, String expected) {
    String result = ScionHeaderParser.validate(ByteBuffer.wrap(packet));
    assertNotNull(result);
    assertTrue(result.contains(expected), result);
  }

  private static int storedChecksum(byte[] packet, int checksumOffset) {
    int l4 = ScionHeaderParser.extractHeaderLength(ByteBuffer.wrap(packet));
    return ByteBuffer.wrap(packet).getShort(l4 + checksumOffset) & 0xFFFF;
  }

  /**
   * Independent reference: builds the pseudo header as a byte array, following the layout in
   * scionproto's doc/protocols/scion-header.rst, and sums it with the upper-layer message.
   */
  private static int referenceChecksum(byte[] packet, int checksumOffset) {
    ByteBuffer bb = ByteBuffer.wrap(packet);
    int nextHeader = packet[4] & 0xFF;
    int l4 = (packet[5] & 0xFF) * 4;
    int i2 = bb.getInt(8);
    int dstLen = (((i2 >>> 20) & 0x3) + 1) * 4;
    int srcLen = (((i2 >>> 16) & 0x3) + 1) * 4;
    int l4Length = packet.length - l4;

    ByteBuffer pseudo = ByteBuffer.allocate(16 + dstLen + srcLen + 8);
    pseudo.putLong(bb.getLong(12)); // DstISD-AS
    pseudo.putLong(bb.getLong(20)); // SrcISD-AS
    pseudo.put(packet, 28, dstLen); // DstHostAddr
    pseudo.put(packet, 28 + dstLen, srcLen); // SrcHostAddr
    pseudo.putInt(l4Length); // Upper-layer packet length
    pseudo.put(new byte[] {0, 0, 0, (byte) nextHeader}); // zero, Next Header

    byte[] message = new byte[l4Length];
    System.arraycopy(packet, l4, message, 0, l4Length);
    message[checksumOffset] = 0;
    message[checksumOffset + 1] = 0;

    long sum = onesComplementSum(pseudo.array()) + onesComplementSum(message);
    while ((sum >>> 16) != 0) {
      sum = (sum >>> 16) + (sum & 0xFFFF);
    }
    int checksum = (int) (~sum & 0xFFFF);
    return checksum == 0 ? 0xFFFF : checksum;
  }

  private static long onesComplementSum(byte[] bytes) {
    long sum = 0;
    for (int i = 0; i < bytes.length; i += 2) {
      int hi = bytes[i] & 0xFF;
      int lo = i + 1 < bytes.length ? bytes[i + 1] & 0xFF : 0;
      sum += (hi << 8) | lo;
    }
    return sum;
  }
}
