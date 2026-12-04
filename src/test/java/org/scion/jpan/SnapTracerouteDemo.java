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

import java.io.IOException;
import java.util.List;

/** SCMP traceroute demo for JPAN using Endhost API bootstrap and SNAP underlay encapsulation. */
public class SnapTracerouteDemo {

  public static boolean PRINT = true;

  private SnapTracerouteDemo() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");

    SnapDemoBootstrap.Cli cli =
        SnapDemoBootstrap.Cli.parse(args, "snap-tr-demo.txt", "SnapTracerouteDemo");

    ScionService service = Scion.defaultService();
    long destinationIa = ScionUtil.parseIA(cli.destinationIa);

    List<Path> paths = service.getPaths(destinationIa, cli.destinationIp, Constants.SCMP_PORT);
    if (paths.isEmpty()) {
      String local = ScionUtil.toStringIAs(service.getLocalIsdAsList());
      String dst = ScionUtil.toStringIA(destinationIa);
      throw new IllegalStateException("No path found from " + local + " to " + dst);
    }
    run(paths.get(0), service, cli);
    //    List<Path> paths = service.getPaths(destinationIa, cli.destinationIp,
    // Constants.SCMP_PORT);
    //    for (Path path : paths) {
    //      System.out.println("Paths: " + paths.size() + "  -> " +
    // ScionUtil.toStringPath(path.getMetadata()));
    //      run(path, service, cli);
    //    }
  }

  private static void run(Path path, ScionService service, SnapDemoBootstrap.Cli cli)
      throws IOException {
    String localAddress;
    try (ScionDatagramChannel channel = ScionDatagramChannel.open()) {
      channel.connect(path.getRemoteSocketAddress());
      // We determine the address separately because SCMP will always have 0.0.0.0 as local address
      localAddress = channel.getLocalAddress().getAddress().getHostAddress();
    }

    try (ScmpSender sender =
        Scmp.newSenderBuilder().setService(service).setLocalPort(cli.localPort).build()) {
      println("Listening on port " + sender.getLocalAddress().getPort() + " ...");
      println("Resolved local address: ");
      println("  " + localAddress);
      printPath(path);

      sender.setTimeOut(cli.timeoutMs);

      System.out.println(
          "TRACEROUTE "
              + cli.destinationIa
              + ","
              + cli.destinationIp.getHostAddress()
              + ": local_port="
              + cli.localPort);

      int transmitted = 0;
      int received = 0;
      List<Scmp.TracerouteMessage> replies = sender.sendTracerouteRequest(path);
      for (Scmp.TracerouteMessage reply : replies) {
        transmitted++;
        if (reply.isTimedOut()) {
          System.out.println("Request timeout for scmp_seq=" + reply.getIdentifier());
        } else {
          received++;
          String millis = String.format("%.4f", reply.getNanoSeconds() / (double) 1_000_000);
          String out = "" + reply.getSequenceNumber();
          out += " " + ScionUtil.toStringIA(reply.getIsdAs());
          out += " " + reply.getPath().getRemoteAddress().getHostAddress();
          out += " IfID=" + reply.getIfID();
          out += " " + millis + "ms";
          System.out.println(out);
        }
      }

      int lossPercent = transmitted == 0 ? 0 : ((transmitted - received) * 100) / transmitted;
      System.out.println(
          "--- "
              + cli.destinationIa
              + ","
              + cli.destinationIp.getHostAddress()
              + " statistics ---");
      System.out.println(
          transmitted
              + " packets transmitted, "
              + received
              + " received, "
              + lossPercent
              + "% packet loss");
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
