// Copyright 2023 ETH Zurich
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

import java.net.*;
import java.nio.ByteBuffer;
import org.scion.jpan.Constants;
import org.scion.jpan.ResponsePath;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.Scmp;
import org.scion.jpan.internal.util.ByteUtil;

/** Utility methods for reading and writing the Common Header and Address Header. */
public class ScionHeaderParser {

  private ScionHeaderParser() {}

  /**
   * Extract the user payload data without changing the buffer's position.
   *
   * @param data The datagram to read from.
   * @param userBuffer Buffer in which to write the user payload.
   */
  public static void extractUserPayload(ByteBuffer data, ByteBuffer userBuffer) {
    int i1 = data.getInt(4);
    int hdrLen = ByteUtil.readInt(i1, 8, 8);
    int hdrLenBytes = hdrLen * 4;

    int udpHeaderLength = 8;
    int payLoadStart = hdrLenBytes + udpHeaderLength;
    int pos = data.position();
    data.position(payLoadStart);
    int maxUserLen = userBuffer.remaining();
    if (data.limit() - payLoadStart <= maxUserLen) {
      userBuffer.put(data);
    } else {
      int oldLimit = data.limit();
      data.limit(payLoadStart + maxUserLen);
      userBuffer.put(data);
      data.limit(oldLimit);
    }
    data.position(pos);
  }

  /**
   * Extract the total packet length without changing the buffer's position.
   *
   * @param data The datagram to read from.
   */
  public static int extractPacketLength(ByteBuffer data) {
    int headerLen = extractHeaderLength(data);
    int payloadLen = ByteUtil.toUnsigned(data.getShort(data.position() + 6));
    return headerLen + payloadLen;
  }

  /**
   * Extract the remote socket address and path without changing the buffer's position.
   *
   * @param data The datagram to read from.
   * @return A new ScionSocketAddress including raw path.
   */
  public static ResponsePath extractResponsePath(
      ByteBuffer data, InetSocketAddress firstHopAddress) {
    int start = data.position();

    int i1 = data.getInt(4);
    int i2 = data.getInt(8);
    int nextHeader = ByteUtil.readInt(i1, 0, 8);
    HeaderConstants.HdrTypes hdrType = HeaderConstants.HdrTypes.parse(nextHeader);
    int hdrLen = ByteUtil.readInt(i1, 8, 8);
    int hdrLenBytes = hdrLen * 4;
    int dl = ByteUtil.readInt(i2, 10, 2);
    int sl = ByteUtil.readInt(i2, 14, 2);

    // Address header
    // 16 bit: DstISD
    // 48 bit: DstAS
    // 16 bit: SrcISD
    // 48 bit: SrcAS
    //  ? bit: DstHostAddr
    //  ? bit: SrcHostAddr

    long dstIsdAs = data.getLong(12);
    long srcIsdAs = data.getLong(20);

    // dstAddress
    data.position(28);
    byte[] bytesDst = new byte[(dl + 1) * 4];
    data.get(bytesDst);

    // remote address
    byte[] bytesSrc = new byte[(sl + 1) * 4];
    data.get(bytesSrc);

    InetAddress srcIP;
    InetAddress dstIP;
    try {
      srcIP = InetAddress.getByAddress(bytesSrc);
      dstIP = InetAddress.getByAddress(bytesDst);
    } catch (UnknownHostException e) {
      // this cannot happen
      throw new IllegalStateException(e);
    }

    // raw path
    byte[] path = new byte[hdrLenBytes - data.position()];
    if (path.length > 0) {
      // raw path may be empty for local AS
      data.get(path);
      reversePathInPlace(ByteBuffer.wrap(path));
    }

    // get remote port from UDP or SCMP payload
    data.position(hdrLenBytes);
    int srcPort = extractSrcPort(data, hdrLenBytes, hdrType);
    int dstPort = extractDstPort(data, hdrLenBytes, hdrType);

    // rewind to original offset
    data.position(start);
    // Swap src and dst.
    return ResponsePath.create(
        path, dstIsdAs, dstIP, dstPort, srcIsdAs, srcIP, srcPort, firstHopAddress);
  }

  /**
   * Extract the next header type without changing the buffer's position.
   *
   * @param data The datagram to read from.
   * @return The type of the next header.
   */
  public static HeaderConstants.HdrTypes extractNextHeader(ByteBuffer data) {
    int nextHeader = ByteUtil.toUnsigned(data.get(data.position() + 4));
    return HeaderConstants.HdrTypes.parse(nextHeader);
  }

  public static long extractDestinationIsdAs(ByteBuffer data) {
    return data.getLong(12);
  }

  /**
   * Extract the destination socket address without changing the buffer's position.
   *
   * @param data The datagram to read from.
   * @return The destination address or 'null' if no address is available (e.g. SCMP error)
   */
  public static InetSocketAddress extractDestinationSocketAddress(ByteBuffer data) {
    int start = data.position();

    HeaderConstants.HdrTypes hdrType = extractNextHeader(data);

    int i1 = data.getInt(start + 4); // nextHeader, hdrLen, payLoadLen
    int i2 = data.getInt(start + 8); // pathType, dt, dl, st, sl
    int hdrLen = ByteUtil.readInt(i1, 8, 8);
    int hdrLenBytes = hdrLen * 4;
    int dl = ByteUtil.readInt(i2, 10, 2);

    // Address header
    // 16 bit: DstISD
    // 48 bit: DstAS
    // 16 bit: SrcISD
    // 48 bit: SrcAS
    //  ? bit: DstHostAddr
    //  ? bit: SrcHostAddr

    data.position(start + 28);
    byte[] bytesDst = new byte[(dl + 1) * 4];
    data.get(bytesDst);
    int dstPort = extractDstPort(data, start + hdrLenBytes, hdrType);
    if (dstPort < 0) {
      // return null, e.g. for truncated SCMP packets
      return null;
    }

    // rewind to original offset
    data.position(start);
    try {
      InetAddress dstIP = InetAddress.getByAddress(bytesDst);
      return new InetSocketAddress(dstIP, dstPort);
    } catch (UnknownHostException e) {
      // This should never happen, we create the byte[] ourselves
      throw new ScionRuntimeException(e);
    }
  }

  private static int extractDstPort(
      ByteBuffer data, int hdrOffset, HeaderConstants.HdrTypes hdrType) {
    if (hdrType == HeaderConstants.HdrTypes.UDP) {
      // get remote port from UDP overlay
      data.position(hdrOffset + 2);
      return Short.toUnsignedInt(data.getShort());
    } else if (hdrType == HeaderConstants.HdrTypes.SCMP) {
      // get remote port from SCMP header
      data.position(hdrOffset);
      int type = ByteUtil.toUnsigned(data.get());
      switch (Scmp.Type.parse(type)) {
        case INFO_128:
        case INFO_130:
          // request -> port is 30041
          return Constants.SCMP_PORT;
        case INFO_129:
        case INFO_131:
          // response -> get port from SCMP identifier
          data.position(hdrOffset + 4);
          return Short.toUnsignedInt(data.getShort());
        default:
          int code = ByteUtil.toUnsigned(data.get());
          Scmp.TypeCode tc = Scmp.TypeCode.parse(type, code);
          if (tc.isError()) {
            // try extracting port from attached packet (may be UDP or SCMP)
            Scmp.Type typeEnum = Scmp.Type.parse(type);
            return extractPortFromPayload(data, hdrOffset + typeEnum.getHeaderLength());
          }
          return 0;
      }
    } else {
      // Unknown protocol.
      return 0;
    }
  }

  private static int extractSrcPort(
      ByteBuffer data, int hdrOffset, HeaderConstants.HdrTypes hdrType) {
    if (hdrType == HeaderConstants.HdrTypes.UDP) {
      // get remote port from UDP overlay
      data.position(hdrOffset);
      return Short.toUnsignedInt(data.getShort());
    } else if (hdrType == HeaderConstants.HdrTypes.SCMP) {
      // get remote port from SCMP header
      data.position(hdrOffset);
      int type = ByteUtil.toUnsigned(data.get());
      switch (Scmp.Type.parse(type)) {
        case INFO_128:
        case INFO_130:
          // request -> get port from SCMP identifier
          data.position(hdrOffset + 4);
          return Short.toUnsignedInt(data.getShort());
        case INFO_129:
        case INFO_131:
          // response or error -> port is 30041
          return Constants.SCMP_PORT;
        default:
          // All errors and 200, 201, 255
          return 0;
      }
    } else {
      return 0;
    }
  }

  private static int extractPortFromPayload(ByteBuffer fullData, int hdrOffset) {
    int start = fullData.position();
    try {
      fullData.position(hdrOffset);
      ByteBuffer data = fullData.slice();
      int expectedLength = extractPacketLength(data);
      int hdrLenBytes = extractHeaderLength(data);
      if (expectedLength != data.remaining()) {
        // truncated payload
        return -1;
      }
      HeaderConstants.HdrTypes hdrType = extractNextHeader(data);
      return extractSrcPort(data, hdrLenBytes, hdrType);
    } catch (Exception e) {
      return -1;
    } finally {
      fullData.position(start);
    }
  }

  /**
   * Extract the header length without changing the buffer's position.
   *
   * @param data The packet buffer
   * @return the length of the SCION common + address + path header in bytes
   */
  public static int extractHeaderLength(ByteBuffer data) {
    int hdrLen = ByteUtil.toUnsigned(data.get(5));
    return hdrLen * 4;
  }

  /**
   * Extract the position of the path header.
   *
   * @param data The packet buffer
   * @return the position of the path header or -1 if no path is available
   */
  public static int extractPathHeaderPosition(ByteBuffer data) {
    int nextHeader = ByteUtil.toUnsigned(data.get(4));
    if (nextHeader != HeaderConstants.HdrTypes.UDP.code()
        && nextHeader != HeaderConstants.HdrTypes.SCMP.code()) {
      throw new UnsupportedOperationException("This method supports only UDP and SCMP headers");
    }

    int pathType = ByteUtil.toUnsigned(data.get(8));
    if (pathType == HeaderConstants.PathTypes.EMPTY.code()) {
      return -1;
    }

    int i2 = data.getInt(8); // pathType, dt, dl, st, sl
    int dl = ByteUtil.readInt(i2, 10, 2);
    int sl = ByteUtil.readInt(i2, 14, 2);
    int dstLen = (dl + 1) * 4;
    int srcLen = (sl + 1) * 4;

    return 28 + dstLen + srcLen;
  }

  /**
   * Validate an incoming packet. This method never throws an exception, malformed packets are
   * reported via the return value. The buffer's position is not changed.
   *
   * @param data The packet buffer
   * @return 'null' if the packet is valid, otherwise an error message.
   */
  public static String validate(ByteBuffer data) {
    int start = data.position();
    try {
      return validateInternal(data);
    } catch (RuntimeException e) {
      // Safety net: this should not happen, but we must never fail on incoming packets.
      return "SCION packet validation failed: malformed packet: " + e;
    } finally {
      data.position(start);
    }
  }

  private static String validateInternal(ByteBuffer data) {
    // TODO this approach to error handling is not ideal.
    //   Flooding a receiver with bad packets may cause unnecessary CPU and
    //   garbage collection cost due to creation of error messages.
    //   --> return isDropBadPackets ? "" : report(String ... args);

    final String PRE = "SCION packet validation failed: ";
    int start = data.position();
    if (data.limit() - start < 12 + 16 + 8) {
      return PRE + "Invalid packet length: packet too short: " + (data.limit() - start);
    }

    int i0 = data.getInt();
    int i1 = data.getInt();
    int i2 = data.getInt();
    int version = ByteUtil.readInt(i0, 0, 4);
    if (version != 0) {
      return PRE + "version: expected 0, got " + version;
    }
    // int trafficLClass = readInt(i0, 4, 8);
    // int flowId = readInt(i0, 12, 20);
    int nextHeader = ByteUtil.readInt(i1, 0, 8);
    if (nextHeader != HeaderConstants.HdrTypes.UDP.code()
        && nextHeader != HeaderConstants.HdrTypes.HOP_BY_HOP.code()
        && nextHeader != HeaderConstants.HdrTypes.END_TO_END.code()
        && nextHeader != HeaderConstants.HdrTypes.SCMP.code()) {
      return PRE + "nextHeader: expected {17, 200, 201, 202}, got " + nextHeader;
    }
    int hdrLen = ByteUtil.readInt(i1, 8, 8);
    int hdrLenBytes = hdrLen * 4;
    int payLoadLen = ByteUtil.readInt(i1, 16, 16);
    if (hdrLenBytes + payLoadLen != data.limit() - start) {
      return PRE
          + "Invalid packet length: length = "
          + (data.limit() - start)
          + ", header says "
          + (hdrLenBytes + payLoadLen);
    }
    int pathType = ByteUtil.readInt(i2, 0, 8);
    if (pathType != 1 && pathType != 0) {
      // Validation against path length happens further down.
      return PRE + "Invalid path type: expected 0 or 1, got " + pathType;
    }
    int dt = ByteUtil.readInt(i2, 8, 2);
    int dl = ByteUtil.readInt(i2, 10, 2);
    int st = ByteUtil.readInt(i2, 12, 2);
    int sl = ByteUtil.readInt(i2, 14, 2);
    int dtdl = dt << 2 | dl;
    int stsl = st << 2 | sl;
    if (dtdl != 0b0000 && dtdl != 0b0011) { // Allow also IPv4SVC=0b0100 ?
      return PRE
          + "Invalid destination address type: expected 0b000 or 0b111, got "
          + Integer.toBinaryString(dtdl);
    }
    if (stsl != 0b0000 && stsl != 0b0011) { // Allow also IPv4SVC=0b0100 ?
      return PRE
          + "Invalid source address type: expected 0b000 or 0b111, got "
          + Integer.toBinaryString(stsl);
    }
    int reserved = ByteUtil.readInt(i2, 16, 16);
    if (reserved != 0) {
      return PRE
          + "Invalid reserved field: expected '0b0000_0000_0000_0000', got "
          + Integer.toBinaryString(reserved);
    }
    // The header must at least contain the common header and the address header.
    // Since hdrLenBytes <= packet length (see above), this also ensures that the address header
    // is contained in the packet.
    int minHdrLenBytes = 12 + 16 + (dl + 1) * 4 + (sl + 1) * 4;
    if (hdrLenBytes < minHdrLenBytes) {
      return PRE
          + "Invalid header length: expected at least "
          + minHdrLenBytes
          + ", got "
          + hdrLenBytes;
    }

    // Address header
    // 16 bit: DstISD
    // 48 bit: DstAS
    // 16 bit: SrcISD
    // 48 bit: SrcAS
    //  ? bit: DstHostAddr
    //  ? bit: SrcHostAddr

    long dstIsdAs = data.getLong(); // TODO match against local ISD/ASes
    long srcIsdAs = data.getLong();

    // Skip the host addresses. Their lengths are 4 or 16 bytes (DL/SL were validated above),
    // so they can always be decoded by InetAddress.getByAddress().
    data.position(data.position() + (dl + 1) * 4 + (sl + 1) * 4);

    // raw path
    byte[] path = new byte[start + hdrLenBytes - data.position()];
    data.get(path);
    if (path.length == 0 && pathType != 0) {
      return PRE + "Path is empty but path type is: " + pathType;
    }
    if (path.length > 0 && pathType != 1) {
      return PRE + "Path is not empty but path type is: " + pathType;
    }
    if (path.length > 0) {
      String pathError = validatePath(path);
      if (pathError != null) {
        return PRE + pathError;
      }
    }

    data.position(start + hdrLenBytes);
    if (nextHeader == HeaderConstants.HdrTypes.UDP.code()) {
      if (payLoadLen < 8) {
        return PRE + "Invalid payload length: UDP header requires 8 bytes, got " + payLoadLen;
      }
      return validateUDP(data, start, payLoadLen);
    } else if (nextHeader == HeaderConstants.HdrTypes.SCMP.code()) {
      if (payLoadLen < 4) {
        return PRE + "Invalid payload length: SCMP header requires 4 bytes, got " + payLoadLen;
      }
      return validateSCMP(data, start, payLoadLen);
    }
    return PRE + "Unsupported header type: " + nextHeader;
  }

  /**
   * Validate the structure of a (non-empty) SCION path: the segment lengths in the path meta header
   * must be consistent with each other and with the length of the path.
   *
   * @param path raw path. The length is always a multiple of 4 (HdrLen is in units of 4 bytes) and
   *     non-zero, so the path meta header is always present.
   * @return 'null' if the path is valid, otherwise an error message.
   */
  private static String validatePath(byte[] path) {
    int i0 = ByteBuffer.wrap(path).getInt(0);
    int seg0Len = ByteUtil.readInt(i0, 14, 6);
    int seg1Len = ByteUtil.readInt(i0, 20, 6);
    int seg2Len = ByteUtil.readInt(i0, 26, 6);
    if (seg0Len == 0 || (seg1Len == 0 && seg2Len > 0)) {
      return "Invalid path segment lengths: " + seg0Len + "/" + seg1Len + "/" + seg2Len;
    }
    int nInfoFields = 1 + (seg1Len > 0 ? 1 : 0) + (seg2Len > 0 ? 1 : 0);
    int nHopFields = seg0Len + seg1Len + seg2Len;
    int expectedLength = 4 + nInfoFields * 8 + nHopFields * 12;
    if (path.length != expectedLength) {
      return "Invalid path length: expected " + expectedLength + ", got " + path.length;
    }
    return null;
  }

  private static String validateUDP(ByteBuffer data, int start, int payLoadLen) {
    final String PRE = "SCION UDP packet validation failed: ";

    int l4Start = data.position();
    // get ports from UDP overlay
    data.getShort(); // src port may be 0, e.g. for SVC requests...?
    int dstPort = Short.toUnsignedInt(data.getShort());
    if (dstPort == 0) {
      return PRE + "Invalid destination port: " + dstPort; // can this happen?
    }
    int udpLength = Short.toUnsignedInt(data.getShort());
    if (udpLength < 8 || udpLength > payLoadLen) {
      return PRE + "Invalid UDP length: " + udpLength + ", payload length: " + payLoadLen;
    }
    if (!ScionChecksum.verify(
        data,
        start,
        l4Start,
        udpLength,
        HeaderConstants.HdrTypes.UDP.code(),
        ScionChecksum.UDP_CHECKSUM_OFFSET)) {
      return PRE + "Invalid UDP checksum";
    }
    // rewind to original offset
    data.position(start);
    return null;
  }

  private static String validateSCMP(ByteBuffer data, int start, int payLoadLen) {
    final String PRE = "SCION SCMP packet validation failed: ";

    if (data.limit() - start > 1232) {
      return PRE + "Length exceeds 1232 bytes: " + (data.limit() - start);
    }

    int l4Start = data.position();
    int type = ByteUtil.toUnsigned(data.get());
    int code = ByteUtil.toUnsigned(data.get());
    data.getShort(); // checksum
    // Without extension headers, the SCMP message is the whole payload.
    if (!ScionChecksum.verify(
        data,
        start,
        l4Start,
        payLoadLen,
        HeaderConstants.HdrTypes.SCMP.code(),
        ScionChecksum.SCMP_CHECKSUM_OFFSET)) {
      return PRE + "Invalid SCMP checksum";
    }

    Scmp.TypeCode typeCode = Scmp.TypeCode.parseOrNull(type, code);
    if (typeCode == null || typeCode.type() == Scmp.Type.ERROR_3) {
      return PRE + "Unknown type code: " + type + " / " + code;
    }
    Scmp.Type typeEnum = Scmp.Type.parse(type);
    if (data.remaining() < typeEnum.getHeaderLength() - 4) {
      return PRE
          + "Invalid SCMP extension length, expected "
          + typeEnum.getHeaderLength()
          + " bytes but got: "
          + (data.remaining() + 4);
    }
    switch (typeCode) {
      case TYPE_130:
      case TYPE_131:
        if (data.remaining() != 20) {
          return PRE + "Invalid packet length, expected 20 bytes bu got: " + data.remaining();
        }
        break;
      default:
    }
    // rewind to original offset
    data.position(start);
    return null;
  }

  public static void write(
      ByteBuffer data,
      int userPacketLength,
      int pathHeaderLength,
      long srcIsdAs,
      byte[] srcAddress,
      long dstIsdAs,
      byte[] dstAddress,
      int hdrType,
      int trafficClass) {
    int sl = srcAddress.length / 4 - 1;
    int dl = dstAddress.length / 4 - 1;

    int i0 = 0;
    int i1 = 0;
    int i2 = 0;
    i0 = ByteUtil.writeInt(i0, 0, 4, 0); // version = 0
    i0 = ByteUtil.writeInt(i0, 4, 8, trafficClass); // TrafficClass = 0
    i0 = ByteUtil.writeInt(i0, 12, 20, 1); // FlowID = 1
    data.putInt(i0);
    i1 = ByteUtil.writeInt(i1, 0, 8, hdrType); // NextHdr = 17 is for UDP OverlayHeader
    int newHdrLen = (calcLen(pathHeaderLength, sl, dl) - 1) / 4 + 1;
    i1 = ByteUtil.writeInt(i1, 8, 8, newHdrLen); // HdrLen = bytes/4
    i1 = ByteUtil.writeInt(i1, 16, 16, userPacketLength); // PayloadLen (+ overlay!)
    data.putInt(i1);
    i2 = ByteUtil.writeInt(i2, 0, 8, pathHeaderLength > 0 ? 1 : 0); // PathType : SCION = 1
    i2 = ByteUtil.writeInt(i2, 8, 2, 0); // DT
    i2 = ByteUtil.writeInt(i2, 10, 2, dl); // DL
    i2 = ByteUtil.writeInt(i2, 12, 2, 0); // ST
    i2 = ByteUtil.writeInt(i2, 14, 2, sl); // SL
    i2 = ByteUtil.writeInt(i2, 16, 16, 0x0); // RSV
    data.putInt(i2);

    // Address header
    data.putLong(dstIsdAs);
    data.putLong(srcIsdAs);

    // HostAddr
    data.put(dstAddress);
    data.put(srcAddress);
  }

  private static int calcLen(int pathHeaderLength, int sl, int dl) {
    // Common header
    int len = 12;

    // Address header
    len += 16;
    len += (dl + 1) * 4;
    len += (sl + 1) * 4;

    // Path header
    len += pathHeaderLength;
    return len;
  }

  public static void reversePathInPlace(ByteBuffer data) {
    int pos = data.position();
    int i0 = data.getInt();
    int seg0Len = ByteUtil.readInt(i0, 14, 6);
    int seg1Len = ByteUtil.readInt(i0, 20, 6);
    int seg2Len = ByteUtil.readInt(i0, 26, 6);

    // set CurrINF=0; CurrHF=0; RSV=0
    int i0R = 0;
    i0R = ByteUtil.writeInt(i0R, 0, 2, 0); // CurrINF = 0
    i0R = ByteUtil.writeInt(i0R, 2, 6, 0); // CurrHF = 0
    i0R = ByteUtil.writeInt(i0R, 8, 6, 0); // RSV = 0
    // reverse segLen
    int seg0LenR = seg2Len > 0 ? seg2Len : seg1Len > 0 ? seg1Len : seg0Len;
    int seg1LenR = seg2Len > 0 ? seg1Len : seg1Len > 0 ? seg0Len : seg1Len;
    int seg2LenR = seg2Len > 0 ? seg0Len : seg2Len;
    i0R = ByteUtil.writeInt(i0R, 14, 6, seg0LenR);
    i0R = ByteUtil.writeInt(i0R, 20, 6, seg1LenR);
    i0R = ByteUtil.writeInt(i0R, 26, 6, seg2LenR);
    data.putInt(pos, i0R);

    // info fields
    int posInfo = data.position();
    long info0 = data.getLong();
    long info1 = seg1Len > 0 ? data.getLong() : 0;
    long info2 = seg2Len > 0 ? data.getLong() : 0;
    long info0R = seg2Len > 0 ? info2 : seg1Len > 0 ? info1 : info0;
    long info1R = seg2Len > 0 ? info1 : seg1Len > 0 ? info0 : info1;
    long info2R = seg2Len > 0 ? info0 : info2;

    data.position(posInfo);
    long currDirMask = 1L << 56; // For inverting the CurrDir flag.
    data.putLong(info0R ^ currDirMask);
    if (seg1LenR > 0) {
      data.putLong(info1R ^ currDirMask);
    }
    if (seg2LenR > 0) {
      data.putLong(info2R ^ currDirMask);
    }

    // hop fields
    int posHops = data.position();
    int nHops = seg0Len + seg1Len + seg2Len;
    for (int i = 0, j = nHops - 1; i < j; i++, j--) {
      int posI = posHops + i * 3 * 4; // 3 int per HopField and 4 bytes per int
      int posJ = posHops + j * 3 * 4;
      for (int x = 0; x < 3; x++) {
        int dummy = data.getInt(posI + x * 4);
        data.putInt(posI + x * 4, data.getInt(posJ + x * 4));
        data.putInt(posJ + x * 4, dummy);
      }
    }

    data.position(pos);
  }

  public static void writePath(ByteBuffer data, byte[] path) {
    data.put(path);
  }

  public static void writeUdpOverlayHeader(
      ByteBuffer data, int packetLength, int srcPort, int dstPort) {
    int i0 = 0;
    int i1 = 0;
    i0 = ByteUtil.writeInt(i0, 0, 16, srcPort);
    i0 = ByteUtil.writeInt(i0, 16, 16, dstPort);
    i1 = ByteUtil.writeInt(i1, 0, 16, packetLength + 8);
    // The checksum covers the payload, so it is written later, see ScionChecksum.write().
    i1 = ByteUtil.write16(i1, 16, 0);
    data.putInt(i0);
    data.putInt(i1);
  }
}
