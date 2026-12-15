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

package org.scion.jpan;

public final class Constants {
  public static final int SCMP_PORT = 30041;

  /** Default port for the discovery service. */
  public static final int DISCOVERY_DEFAULT_PORT = 8041;

  /**
   * @deprecated Dispatcher support will be removed soon.
   */
  @Deprecated public static final int DISPATCHER_PORT = 30041;

  public static final String PROPERTY_DAEMON = "org.scion.daemon";
  public static final String ENV_DAEMON = "SCION_DAEMON";
  public static final int DEFAULT_DAEMON_PORT = 30255;
  public static final String DEFAULT_DAEMON = "localhost:" + DEFAULT_DAEMON_PORT;

  /** Address of bootstrap server (http), e.g. 192.168.42.42 */
  public static final String PROPERTY_BOOTSTRAP_HOST = "org.scion.bootstrap.host";

  /** Address of bootstrap server (http), e.g. 192.168.42.42 */
  public static final String ENV_BOOTSTRAP_HOST = "SCION_BOOTSTRAP_HOST";

  /** Host name of DNS entry with NAPTR record for bootstrap service. */
  public static final String PROPERTY_BOOTSTRAP_NAPTR_NAME = "org.scion.bootstrap.naptr.name";

  /** Host name of DNS entry with NAPTR record for bootstrap service. */
  public static final String ENV_BOOTSTRAP_NAPTR_NAME = "SCION_BOOTSTRAP_NAPTR_NAME";

  /** path/file name for topology file. */
  public static final String PROPERTY_BOOTSTRAP_TOPO_FILE = "org.scion.bootstrap.topoFile";

  /** path/file name for topology file. */
  public static final String ENV_BOOTSTRAP_TOPO_FILE = "SCION_BOOTSTRAP_TOPO_FILE";

  /** Address of the path service with the new endhost API. */
  public static final String PROPERTY_BOOTSTRAP_PATH_SERVICE = "org.scion.bootstrap.pathService";

  /** Address of the path service with the new endhost API. */
  public static final String ENV_BOOTSTRAP_PATH_SERVICE = "SCION_BOOTSTRAP_PATH_SERVICE";

  /** Address or URL of the authentication service. */
  public static final String PROPERTY_SNAP_AUTH_SERVICE = "org.scion.snap.auth.service";

  /** Address or URL of the authentication service. */
  public static final String ENV_SNAP_AUTH_SERVICE = "SCION_SNAP_AUTH_SERVICE";

  /** Snap API key. */
  public static final String PROPERTY_SNAP_AUTH_KEY = "org.scion.snap.auth.key";

  /** Snap API key. */
  public static final String ENV_SNAP_AUTH_KEY = "SCION_SNAP_AUTH_KEY";

  /** Transport underlay mode: ";"-separated order list of modes: "udp" (default), or "snap". */
  public static final String PROPERTY_UNDERLAY_MODE = "org.scion.underlay.mode";

  /** Transport underlay mode: ";"-separated order list of modes: "udp" (default), or "snap". */
  public static final String ENV_UNDERLAY_MODE = "SCION_UNDERLAY_MODE";

  public static final String DEFAULT_UNDERLAY_MODE = "udp";

  /** Optional explicit SNAP control-plane endpoint (host:port or URL). */
  public static final String PROPERTY_SNAP_CONTROL_PLANE = "org.scion.snap.controlPlane";

  /** Optional explicit SNAP control-plane endpoint (host:port or URL). */
  public static final String ENV_SNAP_CONTROL_PLANE = "SCION_SNAP_CONTROL_PLANE";

  /**
   * Optional explicit SNAP token for the endhost API and the SNAP control plane. If set, the SNAP
   * auth service and API key are not needed. Such a token cannot be renewed.
   */
  public static final String PROPERTY_SNAP_AUTH_TOKEN = "org.scion.snap.authToken";

  /**
   * Optional explicit SNAP token for the endhost API and the SNAP control plane. If set, the SNAP
   * auth service and API key are not needed. Such a token cannot be renewed.
   */
  public static final String ENV_SNAP_AUTH_TOKEN = "SCION_SNAP_AUTH_TOKEN";

  /**
   * Optional URL of the endhost API discovery service. It is used to find the path services if none
   * are configured explicitly.
   */
  public static final String PROPERTY_SNAP_PATH_SERVICE_DISCOVERY = "org.scion.snap.psDiscovery";

  /**
   * Optional URL of the endhost API discovery service. It is used to find the path services if none
   * are configured explicitly.
   */
  public static final String ENV_SNAP_PATH_SERVICE_DISCOVERY = "SCION_SNAP_PS_DISCOVERY";

  /**
   * The endhost API discovery service that is used with an API key if neither the authentication
   * service nor the configuration provides one (like scion-sdk).
   */
  public static final String DEFAULT_SNAP_PATH_SERVICE_DISCOVERY =
      "https://discovery.scion.anapaya.net";

  /**
   * Timeout for calls to control plane services, such as the path service, in milliseconds. The
   * default is 10000 ms = 10 seconds.
   */
  public static final String PROPERTY_CONTROL_PLANE_TIMEOUT_MS = "org.scion.controlPlane.timeoutMs";

  /**
   * Timeout for calls to control plane services, such as the path service, in milliseconds. The
   * default is 10000 ms = 10 seconds.
   */
  public static final String ENV_CONTROL_PLANE_TIMEOUT_MS = "SCION_CONTROL_PLANE_TIMEOUT_MS";

  public static final double DEFAULT_CONTROL_PLANE_TIMEOUT_MS = 10_000;

  /** Paths are refreshed when their expiry is less than X seconds away. */
  public static final String PROPERTY_PATH_EXPIRY_MARGIN = "org.scion.pathExpiryMargin";

  /** Paths are refreshed when their expiry is less than X seconds away. */
  public static final String ENV_PATH_EXPIRY_MARGIN = "SCION_PATH_EXPIRY_MARGIN";

  /** Time (in seconds) before expiration at which a paths is automatically renewed. */
  public static final int DEFAULT_PATH_EXPIRY_MARGIN = 10;

  /** The PathSelector will check regularly for new path using this interval (in seconds). */
  public static final String PROPERTY_PATH_POLLING_INTERVAL_SEC = "org.scion.pathPollIntervalSec";

  /** The PathSelector will check regularly for new path using this interval (in seconds). */
  public static final String ENV_PATH_POLLING_INTERVAL_SEC = "SCION_PATH_POLL_INTERVAL_SEC";

  /** Interval (in seconds) between polling request for new or updated paths. */
  public static final int DEFAULT_PATH_POLLING_INTERVAL = 60;

  /**
   * Semicolon separated list of full paths of SCION hosts files. On Linux the default is
   * "/etc/scion/hosts".
   */
  public static final String PROPERTY_HOSTS_FILES = "org.scion.hostsFiles";

  /**
   * Semicolon separated list of full paths of SCION hosts files. On Linux the default is
   * "/etc/scion/hosts".
   */
  public static final String ENV_HOSTS_FILES = "SCION_HOSTS_FILES";

  /**
   * Disable usage of OS search domains for DNS lookup, e.g. from /etc/resolv.conf. This needs to be
   * disabled for JUnit testing.
   */
  public static final String PROPERTY_USE_OS_SEARCH_DOMAINS = "org.scion.test.useOsSearchDomains";

  public static final String ENV_USE_OS_SEARCH_DOMAINS = "SCION_USE_OS_SEARCH_DOMAINS";
  public static final boolean DEFAULT_USE_OS_SEARCH_DOMAINS = true;

  /** Provide list of DNS search domains. */
  public static final String PROPERTY_DNS_SEARCH_DOMAINS = "org.scion.dnsSearchDomains";

  public static final String ENV_DNS_SEARCH_DOMAINS = "SCION_DNS_SEARCH_DOMAINS";

  /** Run the SHIM (or not). */
  public static final String PROPERTY_SHIM = "org.scion.shim";

  public static final String ENV_SHIM = "SCION_SHIM";

  /**
   * Use STUN to detect external IP addresses.
   *
   * <p>Possible values:<br>
   * - "OFF": No STUN discovery <br>
   * - "BR": Discovery using STUN interface of border routers <br>
   * - "CUSTOM": Discovery using custom STUN server. This uses public known STUN servers unless
   * {@link #PROPERTY_NAT_STUN_SERVER} or {@link #ENV_NAT_STUN_SERVER} is set.<br>
   * - "AUTO": Use auto detection.<br>
   *
   * <p>"AUTO" works as follows: <br>
   * 1) Check for custom STUN server and use if provided.<br>
   * 2) Check border routers if they support STUN (timeout = 10ms).<br>
   * 3) If border router responds to traceroute/ping, do not use STUN at all.<br>
   * 4) Try public stun server (optional: recheck with tr/ping, bail out if it fails).<br>
   */
  public static final String PROPERTY_NAT = "org.scion.nat";

  public static final String ENV_NAT = "SCION_NAT";
  public static final String DEFAULT_NAT = "OFF";

  /**
   * Timeout (in seconds) of the NAT before we expect it to forget a mapping, i.e. the time before
   * JPAN initiates a new STUN detection when reusing a stale connection.
   */
  public static final String PROPERTY_NAT_MAPPING_TIMEOUT = "org.scion.nat.mapping.timeout";

  public static final String ENV_NAT_MAPPING_TIMEOUT = "SCION_NAT_MAPPING_TIMEOUT";
  public static final double DEFAULT_NAT_MAPPING_TIMEOUT = 119.0;

  /**
   * Controls whether JPAN should send regular keep alive packets through the NAT to prevent losing
   * the mapping. Packets are only sent if no other activity is recorded. Default is "false".
   */
  public static final String PROPERTY_NAT_MAPPING_KEEPALIVE = "org.scion.nat.mapping.keepalive";

  public static final String ENV_NAT_MAPPING_KEEPALIVE = "SCION_NAT_MAPPING_KEEPALIVE";
  public static final boolean DEFAULT_NAT_MAPPING_KEEPALIVE = false;

  /** Define a custom SUN server, such as "192.168.0.42:3478" */
  public static final String PROPERTY_NAT_STUN_SERVER = "org.scion.nat.stun.server";

  public static final String ENV_NAT_STUN_SERVER = "SCION_NAT_STUN_SERVER";

  /** Timeout for STUN requests to border routers or STUN servers. */
  public static final String PROPERTY_NAT_STUN_TIMEOUT_MS = "org.scion.nat.stun.timeout";

  public static final String ENV_NAT_STUN_TIMEOUT_MS = "SCION_NAT_STUN_TIMEOUT_MS";
  public static final int DEFAULT_NAT_STUN_TIMEOUT_MS = 10;

  /** New ENdhost API: Configurable API names */
  public static final String PROPERTY_NAPI_SEGMENT_SERVICE_NAME =
      "org.scion.napi.segment.service.name";

  public static final String ENV_NAPI_SEGMENT_SERVICE_NAME = "SCION_NAPI_SEGMENT_SERVICE_NAME";
  public static final String DEFAULT_NAPI_SEGMENT_SERVICE_NAME =
      "scion.endhost.v1.SegmentsService/ListSegments";

  /**
   * Non-public property that allows ignoring all environment variables. This is useful for running
   * the tests on a host with a SCION installation.
   */
  static boolean debugIgnoreEnvironment = false;

  private Constants() {}
}
