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

package org.scion.jpan;

import java.nio.ByteBuffer;

/** Plain SCION UDP packet send/receive demo for JPAN using Endhost API bootstrap and SNAP. */
public class SnapPacketDemo {

  public static boolean PRINT = true;

  private SnapPacketDemo() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    SnapDemoBootstrap.Cli cli =
        SnapDemoBootstrap.Cli.parse(args, "snap-packet-demo.txt", "SnapPacketDemo");

    ScionService service = Scion.defaultService();
    long destinationIa = ScionUtil.parseIA(cli.destinationIa);

    Path path = service.getPaths(destinationIa, cli.destinationIp, Constants.SCMP_PORT).get(0);
    String localAddress;
    try (ScionDatagramChannel channel = ScionDatagramChannel.open()) {
      channel.connect(path.getRemoteSocketAddress());
      // We determine the address separately because SCMP will always have 0.0.0.0 as local address
      localAddress = channel.getLocalAddress().getAddress().getHostAddress();
    }

    try (ScionDatagramChannel sender = ScionDatagramChannel.newBuilder().service(service).open()) {
      println("Resolved local address: ");
      println("  " + localAddress);
      printPath(path);

      System.out.println(
          "PACKET "
              + cli.destinationIa
              + ","
              + cli.destinationIp.getHostAddress()
              + ": local_port="
              + cli.localPort);

      String msg = "Hello there, SNAP!22!!3";
      ByteBuffer sendBuf = ByteBuffer.wrap(msg.getBytes());
      int n = sender.send(sendBuf, path);

      System.out.println("--- n = " + n + " ---");
      System.out.println("Sent from : " + sender.getLocalAddress());
    } finally {
      Scion.closeDefault();
    }
  }

  private static void printPath(Path path) {
    String nl = System.lineSeparator();
    StringBuilder sb = new StringBuilder();
    sb.append("Using path:").append(nl);
    sb.append("  Hops: ").append(ScionUtil.toStringPath(path.getMetadata()));
    sb.append(" MTU: ").append(path.getMetadata().getMtu());
    if (path.getFirstHopAddress() != null) {
      sb.append(" NextHop: ").append(path.getFirstHopAddress()).append(nl);
    }
    println(sb.toString());
  }

  private static void println(String msg) {
    if (PRINT) {
      System.out.println(msg);
    }
  }
}
