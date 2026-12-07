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
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Command line parsing and bootstrap configuration shared by the SNAP demos ({@link
 * SnapPacketDemo}, {@link SnapEchoDemo}, {@link SnapTracerouteDemo}).
 */
final class SnapDemoBootstrap {

  private SnapDemoBootstrap() {}

  /** Handles a demo-specific option that takes one value. */
  interface ExtraOption {
    /**
     * @return {@code false} if the option is unknown
     */
    boolean accept(String option, String value);
  }

  /** The command line arguments common to all SNAP demos. */
  static final class Cli {
    final String destinationIa;
    final InetAddress destinationIp;
    final int localPort;
    final int timeoutMs;

    private Cli(String destinationIa, InetAddress destinationIp, int localPort, int timeoutMs) {
      this.destinationIa = destinationIa;
      this.destinationIp = destinationIp;
      this.localPort = localPort;
      this.timeoutMs = timeoutMs;
    }

    static Cli parse(String[] args, String defaultFile, String demoName) throws IOException {
      return parse(args, defaultFile, demoName, "", (option, value) -> false);
    }

    /**
     * Parses the arguments, or the default file if there are none, and configures the SNAP and
     * bootstrap properties accordingly.
     *
     * @param extraUsage usage text of the demo-specific options
     * @param extra handles demo-specific options
     */
    static Cli parse(
        String[] args, String defaultFile, String demoName, String extraUsage, ExtraOption extra)
        throws IOException {
      args = readArgsOrDefaultFile(args, defaultFile);
      String usage =
          "Usage: "
              + demoName
              + " DEST_IA,[IP] (--snap-token FILE | --auth-key FILE)"
              + " [--endhost-api URL | --discovery URL] [--snap-control URL] [--port PORT]"
              + " [--timeout-ms MS] [--log LEVEL]"
              + extraUsage
              + System.lineSeparator()
              + "  --endhost-api or --discovery is required with --snap-token.";

      String destination = null;
      String endhostApi = null;
      String discoveryEndpoint = null;
      String authKeyFile = null;
      String snapTokenFile = null;
      int localPort = 0;
      int timeoutMs = 3000;

      for (int i = 0; i < args.length; i++) {
        String arg = args[i].trim();
        if (arg.isEmpty() || arg.startsWith("//")) {
          continue;
        }
        if (!arg.startsWith("--")) {
          if (destination != null) {
            throw new IllegalArgumentException("Only one destination may be specified");
          }
          destination = arg;
          continue;
        }
        if (i + 1 >= args.length) {
          throw new IllegalArgumentException("Missing value for " + arg);
        }
        String value = args[++i];
        switch (arg) {
          case "--endhost-api":
            endhostApi = value;
            System.setProperty(Constants.PROPERTY_BOOTSTRAP_PATH_SERVICE, value);
            break;
          case "--discovery":
            discoveryEndpoint = value;
            System.setProperty(Constants.PROPERTY_SNAP_PATH_SERVICE_DISCOVERY, value);
            break;
          case "--snap-control":
            System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, value);
            break;
          case "--port":
            localPort = Integer.parseInt(value);
            break;
          case "--auth-key":
            authKeyFile = value;
            configureAuthKey(value);
            break;
          case "--snap-token":
            snapTokenFile = value;
            configureSnapToken(value);
            break;
          case "--timeout-ms":
            timeoutMs = Integer.parseInt(value);
            break;
          case "--log":
            configureLogging(value);
            break;
          default:
            if (!extra.accept(arg, value)) {
              throw new IllegalArgumentException("Unknown arg: " + arg);
            }
        }
      }

      boolean hasEndhostApi = endhostApi != null || discoveryEndpoint != null;
      if (destination == null
          || (snapTokenFile == null && authKeyFile == null)
          || (authKeyFile == null && !hasEndhostApi)) {
        throw new IllegalArgumentException(usage);
      }
      Destination dst = parseDestination(destination);
      if (hasEndhostApi) {
        String source = discoveryEndpoint != null ? "discovery: " + discoveryEndpoint : endhostApi;
        System.out.println("Using SNAP underlay via Endhost API " + source);
      } else {
        System.out.println("Using SNAP underlay via Endhost API from the auth service");
      }
      return new Cli(dst.isdAs, dst.ip, localPort, timeoutMs);
    }
  }

  /**
   * Returns {@code args} unchanged if non-empty, otherwise reads and tokenizes {@code defaultFile}
   * (one arg per line, blank lines and {@code //}-prefixed comment lines dropped).
   */
  private static String[] readArgsOrDefaultFile(String[] args, String defaultFile)
      throws IOException {
    if (args.length != 0) {
      return args;
    }
    List<String> lines = Files.readAllLines(Paths.get(defaultFile));
    lines =
        lines.stream()
            .map(String::trim)
            .filter(s -> !s.startsWith("//"))
            .collect(Collectors.toList());
    return lines.toArray(new String[0]);
  }

  /** A parsed {@code ISD-AS,[IP]} destination, e.g. {@code 64-2:0:9c,[::1]}. */
  static final class Destination {
    final String isdAs;
    final InetAddress ip;

    private Destination(String isdAs, InetAddress ip) {
      this.isdAs = isdAs;
      this.ip = ip;
    }
  }

  private static Destination parseDestination(String destination) throws IOException {
    int separator = destination.indexOf(",[");
    if (separator <= 0 || !destination.endsWith("]")) {
      throw new IllegalArgumentException(
          "Destination must be in the form ISD-AS,[IP], for example 64-2:0:9c,[::1]");
    }
    String isdAs = destination.substring(0, separator);
    String ipLiteral = destination.substring(separator + 2, destination.length() - 1);
    return new Destination(isdAs, InetAddress.getByName(ipLiteral));
  }

  /** Reads an API key from {@code authKeyFile} and configures the AA auth-key properties. */
  private static void configureAuthKey(String authKeyFile) throws IOException {
    String authKey = readAuthKeyFile(authKeyFile);
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE, "auth.scion.anapaya.net");
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_KEY, authKey);
  }

  /** Reads a SNAP token from {@code snapTokenFile} and configures the SNAP auth-token property. */
  private static void configureSnapToken(String snapTokenFile) throws IOException {
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN, readTokenFile(snapTokenFile));
  }

  /** Configures slf4j-simple to log at {@code level} with timestamps. */
  private static void configureLogging(String level) {
    System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", level);
    System.setProperty("org.slf4j.simpleLogger.showDateTime", "true");
    System.setProperty("org.slf4j.simpleLogger.dateTimeFormat", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX");
  }

  private static String readTokenFile(String snapTokenFile) throws IOException {
    String snapToken =
        new String(Files.readAllBytes(Paths.get(snapTokenFile)), StandardCharsets.UTF_8).trim();
    if (snapToken.isEmpty()) {
      throw new IllegalArgumentException("Token file is empty: " + snapTokenFile);
    }
    return snapToken;
  }

  private static String readAuthKeyFile(String authKeyFile) throws IOException {
    String authKey =
        new String(Files.readAllBytes(Paths.get(authKeyFile)), StandardCharsets.UTF_8).trim();
    if (authKey.isEmpty()) {
      throw new IllegalArgumentException("Auth key file is empty: " + authKeyFile);
    }
    return authKey;
  }
}
