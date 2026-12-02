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

package org.scion.jpan.testutil;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.*;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import okhttp3.tls.HeldCertificate;
import org.scion.jpan.ScionDatagramChannel;
import org.scion.jpan.ScionDatagramSocket;
import org.scion.jpan.ScionPathAddress;
import org.scion.jpan.demo.inspector.HopField;
import org.scion.jpan.demo.inspector.InfoField;
import org.scion.jpan.demo.inspector.PathHeaderScion;

public class TestUtil {

  public static String toStringIP(byte[] b) {
    try {
      return InetAddress.getByAddress(b).getHostAddress();
    } catch (UnknownHostException e) {
      throw new IllegalArgumentException(e);
    }
  }

  /**
   * Turns an InetSocketAddress into a String. Specifically, it surrounds the numeric code of IPv6
   * addresses with [], e.g. [0:0:0:0:0:0:0:0]:12345.
   *
   * @param addr socket address
   * @return address:port
   */
  public static String toAddressPort(InetSocketAddress addr) {
    InetAddress inetAddress = addr.getAddress();
    if (inetAddress instanceof Inet6Address) {
      String host = inetAddress.getHostAddress();
      if (host.contains(":") && !host.endsWith("]")) {
        return "[" + host + "]:" + addr.getPort();
      }
    }
    return inetAddress.getHostAddress() + ":" + addr.getPort();
  }

  public static String toStringHex(byte[] ba) {
    StringBuilder sb = new StringBuilder();
    sb.append("[");
    for (int i = 0; i < ba.length - 1; i++) {
      int ub = Byte.toUnsignedInt(ba[i]);
      sb.append("0x").append(Integer.toHexString(ub)).append(", ");
    }
    if (ba.length > 0) {
      int ub = Byte.toUnsignedInt(ba[ba.length - 1]);
      sb.append("0x").append(Integer.toHexString(ub));
    }
    sb.append("]");
    return sb.toString();
  }

  public static String toStringByte(byte[] ba) {
    StringBuilder sb = new StringBuilder();
    sb.append("{");
    for (int i = 0; i < ba.length - 1; i++) {
      sb.append(ba[i]).append(", ");
    }
    if (ba.length > 0) {
      sb.append(ba[ba.length - 1]);
    }
    sb.append("}");
    return sb.toString();
  }

  public static String path(byte[] raw) {
    if (raw.length == 0) {
      return "[]";
    }
    PathHeaderScion ph = new PathHeaderScion();
    ph.read(ByteBuffer.wrap(raw));
    StringBuilder sb = new StringBuilder();
    sb.append("Hops: [");
    InfoField info0 = ph.getInfoField(0);
    InfoField info1 = ph.getInfoField(1);
    InfoField info2 = ph.getInfoField(2);

    int[] segLen = {ph.getSegLen(0), ph.getSegLen(1), ph.getSegLen(2)};
    sb.append("c0:").append(info0.getFlagC()).append(" ");
    sb.append("c1:").append(info1.getFlagC()).append(" ");
    sb.append("c2:").append(info2.getFlagC()).append(" ");

    int offset = 0;
    for (int j = 0; j < segLen.length; j++) {
      boolean flagC = ph.getInfoField(j).getFlagC();
      for (int i = offset; i < offset + segLen[j] - 1; i++) {
        HopField hfE = ph.getHopField(i);
        HopField hfI = ph.getHopField(i + 1);
        if (flagC) {
          sb.append(hfE.getEgress()).append(">").append(hfI.getIngress());
        } else {
          sb.append(hfE.getIngress()).append(">").append(hfI.getEgress());
        }
        if (i < ph.getHopCount() - 2) {
          sb.append(" ");
        }
      }
      offset += segLen[j];
    }
    sb.append("]");
    return sb.toString();
  }

  public static String pathLong(byte[] raw) {
    if (raw.length == 0) {
      return "[]";
    }
    PathHeaderScion ph = new PathHeaderScion();
    ph.read(ByteBuffer.wrap(raw));
    return ph.toString();
  }

  public static String toString(InetAddress address) {
    String host;
    if (address instanceof Inet6Address) {
      host = "[" + address.getHostAddress() + "]";
    } else {
      String str = address.toString();
      int pos = str.indexOf("/");
      host = address.toString().substring(pos + 1);
    }
    return host;
  }

  public static String toString(InetSocketAddress address) {
    return toString(address.getAddress()) + ":" + address.getPort();
  }

  public static void sleep(int millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Polls {@code condition} until it is true.
   *
   * @throws AssertionError if it is still false after {@code timeoutMillis}
   */
  public static void waitFor(BooleanSupplier condition, long timeoutMillis, String what) {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (!condition.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      sleep(10);
    }
  }

  /**
   * Installs {@code cert} as the sole entry in a fresh PKCS12 truststore and points the JVM's
   * default trust manager at it via the {@code javax.net.ssl.trustStore*} system properties.
   * Callers must delete the returned file and clear those properties in {@code @AfterEach}.
   */
  public static File installAsDefaultTrustedCertificate(HeldCertificate cert) throws Exception {
    KeyStore trustStore = KeyStore.getInstance("PKCS12");
    trustStore.load(null, null);
    trustStore.setCertificateEntry("test-cert", cert.certificate());
    File trustStoreFile = File.createTempFile("test-truststore", ".p12");
    try (OutputStream out = new FileOutputStream(trustStoreFile)) {
      trustStore.store(out, "changeit".toCharArray());
    }
    System.setProperty("javax.net.ssl.trustStore", trustStoreFile.getAbsolutePath());
    System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
    System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
    return trustStoreFile;
  }

  /**
   * Polls {@code channel.receive()} (non-blocking) until data arrives or ~3s elapse. Returns the
   * received payload, or {@code null} on timeout.
   */
  public static byte[] receiveWithRetry(ScionDatagramChannel channel) throws IOException {
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    for (int i = 0; i < 150; i++) {
      ScionPathAddress from = channel.receive(buffer);
      if (from != null) {
        buffer.flip();
        byte[] received = new byte[buffer.remaining()];
        buffer.get(received);
        return received;
      }
      sleep(20);
    }
    return null;
  }

  /**
   * Unlike the {@link ScionDatagramChannel} overload, {@code ScionDatagramSocket.receive()} is a
   * genuinely blocking call (it extends {@link java.net.DatagramSocket}), so this uses a real
   * socket timeout instead of polling -- polling a blocking call would just block forever on the
   * first call if nothing ever arrives.
   */
  public static byte[] receiveWithRetry(ScionDatagramSocket channel) throws IOException {
    channel.setSoTimeout(3000);
    DatagramPacket packet = new DatagramPacket(new byte[1024], 1024);
    try {
      channel.receive(packet);
    } catch (SocketTimeoutException e) {
      return null;
    }
    return Arrays.copyOf(packet.getData(), packet.getLength());
  }

  public static int getJavaMajorVersion() {
    String v = System.getProperty("java.version");
    if (v.startsWith("1.")) {
      v = v.substring(2, 3);
    } else {
      int indexOfDot = v.indexOf(".");
      if (indexOfDot >= 0) {
        v = v.substring(0, indexOfDot);
      }
    }
    return Integer.parseInt(v);
  }
}
