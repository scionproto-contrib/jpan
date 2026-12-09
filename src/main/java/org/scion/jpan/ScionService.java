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

import static org.scion.jpan.Constants.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.stream.Collectors;
import org.scion.jpan.internal.*;
import org.scion.jpan.internal.bootstrap.BootstrapResult;
import org.scion.jpan.internal.bootstrap.DNSHelper;
import org.scion.jpan.internal.bootstrap.EndhostApiDiscoveryClient;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.internal.bootstrap.ScionBootstrapper;
import org.scion.jpan.internal.paths.*;
import org.scion.jpan.internal.snap.*;
import org.scion.jpan.internal.udp.DispatcherPortRange;
import org.scion.jpan.internal.udp.UdpUnderlayProvider;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.internal.util.IPHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ScionService provides information such as: <br>
 * - Paths from A to B - The local ISD/AS numbers <br>
 * - Lookup op ISD/AS for host names via DNS. <br>
 *
 * <p>The ScionService is intended as singleton. There should usually be only one instance that is
 * shared by all users. However, it may sometimes be desirable to have multiple instances, e.g. for
 * connecting to a different daemon or for better concurrency.
 *
 * <p>The default instance is of type ScionService. All other ScionService are of type {@code
 * Scion.CloseableService} which extends {@code AutoCloseable}.
 *
 * <p>A service has one or more underlays, see {@link #getUnderlays()}: plain UDP to the border
 * routers of the local AS, and/or tunnels to SNAPs. Each channel uses exactly one of them, by
 * default {@link #getDefaultUnderlay()}.
 *
 * <p>With SNAP, all channels of a SNAP underlay share one client identity, and a new service has a
 * new one. A channel of a new service should not bind a fixed local port that a channel of a
 * previous service used: the SNAP data plane would not answer it for several minutes.
 *
 * @see Scion.CloseableService
 */
public class ScionService {

  private static final Logger LOG = LoggerFactory.getLogger(ScionService.class.getName());

  private static final Object LOCK = new Object();
  private static ScionService defaultService = null;

  private final LocalAS localAS;
  private final ControlServiceGrpc controlService;
  private final PathServiceRpc pathService;
  private final DaemonServiceGrpc daemonService;
  // UDP first (if any), then SNAPs.
  private final List<ScionUnderlay> underlays;
  private final ScionUnderlay defaultUnderlay;

  private final Thread shutdownHook;

  protected enum Mode {
    DAEMON,
    BOOTSTRAP_SERVER_IP,
    BOOTSTRAP_VIA_DNS,
    BOOTSTRAP_TOPO_FILE,
    BOOTSTRAP_PATH_SERVICE
  }

  protected ScionService(Builder<?> builder) {
    this.localAS = builder.localAS;
    this.controlService = builder.controlService;
    this.pathService = builder.pathService;
    this.daemonService = builder.daemonService;
    List<UnderlayProvider> providers = builder.underlays;
    if (providers == null || providers.isEmpty()) {
      // E.g. a custom subclass that sets only a LocalAS: plain UDP without border routers.
      List<Long> isdAses = localAS == null ? Collections.emptyList() : localAS.getIsdAses();
      providers =
          Collections.singletonList(
              new UdpUnderlayProvider(
                  isdAses, Collections.emptyList(), DispatcherPortRange.createAll()));
    }
    List<ScionUnderlay> list = new ArrayList<>();
    ScionUnderlay def = null;
    for (UnderlayProvider provider : providers) {
      ScionUnderlay underlay = new ScionUnderlay(this, provider);
      list.add(underlay);
      if (provider == builder.defaultUnderlay) {
        def = underlay;
      }
    }
    this.underlays = Collections.unmodifiableList(list);
    this.defaultUnderlay = def != null ? def : list.get(0);
    this.shutdownHook = addShutdownHook();
  }

  static <T extends ScionService> T create(String addressOrHost, Mode mode, Builder<T> builder) {
    final LocalAS localAS;
    if (mode != Mode.BOOTSTRAP_PATH_SERVICE
        && Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
      // Only the path service (endhost API) advertises a SNAP data plane. Fail here rather than
      // on every channel creation.
      throw new ScionRuntimeException(
          "SNAP mode requires bootstrapping via a path service, but bootstrap mode is " + mode);
    }

    switch (mode) {
      case DAEMON:
        LOG.info("Bootstrapping with daemon service: {}", addressOrHost);
        addressOrHost = IPHelper.ensurePortOrDefault(addressOrHost, DEFAULT_DAEMON_PORT);
        DaemonServiceGrpc daemonService = DaemonServiceGrpc.create(addressOrHost);
        BootstrapResult fromDaemon;
        try {
          fromDaemon = checkStartShim(ScionBootstrapper.fromDaemon(daemonService));
        } catch (RuntimeException e) {
          // If this fails for whatever reason we want to make sure that the channel is closed.
          daemonService.close();
          throw new ScionRuntimeException("Could not connect to daemon at: " + addressOrHost, e);
        }
        return builder
            .bootstrap(fromDaemon, fromDaemon.getUdp())
            .daemonService(daemonService)
            .build();
      case BOOTSTRAP_PATH_SERVICE:
        LOG.info("Bootstrapping with path service: {}", addressOrHost);
        SnapTokenSource tokenSource = builder.snapTokenSource;
        if (tokenSource == null) {
          String token = getExplicitSnapToken(builder);
          tokenSource = isEmpty(token) ? null : SnapTokenSource.ofStatic(token);
        }
        BootstrapResult fromPS = ScionBootstrapper.fromPathService(addressOrHost, tokenSource);
        UnderlayProvider defaultUnderlay;
        PathServiceRpc pathService;
        try {
          defaultUnderlay = selectDefaultUnderlay(fromPS);
          checkStartShim(fromPS);
          pathService = PathServiceRpc.create(fromPS.getLocalAS());
        } catch (RuntimeException e) {
          fromPS.getUnderlays().forEach(UnderlayProvider::close);
          throw e;
        }
        return builder.bootstrap(fromPS, defaultUnderlay).pathService(pathService).build();
      case BOOTSTRAP_VIA_DNS:
        LOG.info("Bootstrapping control service via DNS: {}", addressOrHost);
        return buildWithControlService(builder, ScionBootstrapper.fromDns(addressOrHost));
      case BOOTSTRAP_SERVER_IP:
        LOG.info("Bootstrapping control service with IP address: {}", addressOrHost);
        return buildWithControlService(
            builder, ScionBootstrapper.fromBootstrapServerIP(addressOrHost));
      case BOOTSTRAP_TOPO_FILE:
        LOG.info("Bootstrapping control service from file: {}", addressOrHost);
        return buildWithControlService(builder, ScionBootstrapper.fromTopoFile(addressOrHost));
      default:
        throw new UnsupportedOperationException();
    }
  }

  private static <T extends ScionService> T buildWithControlService(
      Builder<T> builder, BootstrapResult result) {
    checkStartShim(result);
    return builder
        .bootstrap(result, result.getUdp())
        .controlService(ControlServiceGrpc.create(result.getLocalAS()))
        .build();
  }

  /** Starts the SHIM if there is a UDP underlay, regardless of whether a channel uses it. */
  private static BootstrapResult checkStartShim(BootstrapResult result) {
    if (result.getUdp() == null) {
      return result;
    }
    // Start SHIM unless we have port range 'ALL'. However, config overrides this setting.
    String config = ScionUtil.getPropertyOrEnv(Constants.PROPERTY_SHIM, Constants.ENV_SHIM);
    boolean hasAllPorts = result.getUdp().getPortRange().hasPortRangeALL();
    boolean start = config != null ? Boolean.parseBoolean(config) : !hasAllPorts;
    if (start) {
      Shim.install();
    }
    return result;
  }

  /**
   * Selects the default underlay according to the underlay mode: in "snap" and "auto" mode the
   * first SNAP underlay whose data plane can be retrieved; in "auto" mode the UDP underlay if there
   * is none.
   */
  private static UnderlayProvider selectDefaultUnderlay(BootstrapResult result) {
    boolean isSnapRequired = Config.getUnderlayMode() == Config.UnderlayMode.SNAP;
    if (result.getSnaps().isEmpty()) {
      if (isSnapRequired) {
        throw new ScionRuntimeException("No SNAP control endpoint is available");
      }
      return result.getUdp();
    }
    for (SnapUnderlayProvider snap : result.getSnaps()) {
      if (snap.resolve() != null) {
        return snap;
      }
    }
    List<String> addresses =
        result.getSnaps().stream()
            .flatMap(snap -> snap.getAddresses().stream())
            .collect(Collectors.toList());
    if (isSnapRequired) {
      throw new ScionRuntimeException(
          "SNAP is required, but the SNAP data plane address could not be retrieved from "
              + addresses);
    }
    if (result.getUdp() == null) {
      throw new ScionRuntimeException(
          "No usable underlay: no SNAP data plane could be retrieved from "
              + addresses
              + " and there is no UDP underlay");
    }
    return result.getUdp();
  }

  protected static void setDefaultService(ScionService newDefaultService) {
    synchronized (LOCK) {
      defaultService = newDefaultService;
    }
  }

  /**
   * Returns the default instance of the ScionService. The default instance is connected to the
   * daemon that is specified by the default properties or environment variables.
   *
   * @return default instance
   */
  static ScionService defaultService() {
    return defaultService(new Builder<>());
  }

  /**
   * Returns the default instance of the ScionService. The default instance is connected to the
   * daemon that is specified by the default properties or environment variables.
   *
   * <p>If no instance has been created yet, a new instance will be created with the provided
   * builder.
   *
   * @return default instance
   */
  @SuppressWarnings("unchecked")
  protected static <T extends ScionService> T defaultService(Builder<T> builder) {
    synchronized (LOCK) {
      // This is not 100% thread safe, but the worst that can happen is that
      // we call close() on a Service that has already been closed.
      if (defaultService != null) {
        return (T) defaultService;
      }
      T newService = bootstrapService(builder);
      defaultService = newService;
      return newService;
    }
  }

  /**
   * Performs service bootstrapping (detecting daemon, path service, ...),injects the detected
   * service into the builder and calls `build()`.
   *
   * <p>This method can be used to bootstrap custom subclasses of `ScionService`.
   *
   * @return new ScionService.
   */
  protected static <T extends ScionService> T bootstrapService(Builder<T> builder) {
    // try bootstrap service IP
    String fileName =
        ScionUtil.getPropertyOrEnv(PROPERTY_BOOTSTRAP_TOPO_FILE, ENV_BOOTSTRAP_TOPO_FILE);
    if (fileName != null) {
      return create(fileName, Mode.BOOTSTRAP_TOPO_FILE, builder);
    }

    // Try SNAP discovery service
    if (Config.isUnderlaySnapAllowed()) {
      validateSnapAuthConfig();
      try {
        T service = serviceFromSnapAuth(builder);
        if (service != null) {
          return service;
        }
      } catch (RuntimeException e) {
        if (Config.getUnderlayMode() != Config.UnderlayMode.AUTO) {
          throw e;
        }
        // "auto": SNAP if available, otherwise UDP.
        LOG.warn("SNAP bootstrap failed, trying other bootstrap methods: {}", e.toString());
      }
    }

    String pathService = Config.getPathService();
    if (pathService != null) {
      return create(pathService, Mode.BOOTSTRAP_PATH_SERVICE, builder);
    }

    String server = ScionUtil.getPropertyOrEnv(PROPERTY_BOOTSTRAP_HOST, ENV_BOOTSTRAP_HOST);
    if (server != null) {
      return create(server, Mode.BOOTSTRAP_SERVER_IP, builder);
    }

    String naptrName =
        ScionUtil.getPropertyOrEnv(PROPERTY_BOOTSTRAP_NAPTR_NAME, ENV_BOOTSTRAP_NAPTR_NAME);
    if (naptrName != null) {
      return create(naptrName, Mode.BOOTSTRAP_VIA_DNS, builder);
    }

    // try daemon
    String daemon = ScionUtil.getPropertyOrEnv(PROPERTY_DAEMON, ENV_DAEMON, DEFAULT_DAEMON);
    try {
      return create(daemon, Mode.DAEMON, builder);
    } catch (ScionRuntimeException e) {
      LOG.info(e.getMessage());
      if (ScionUtil.getPropertyOrEnv(PROPERTY_DAEMON, ENV_DAEMON) != null) {
        throw e;
      }
    }

    // try normal network
    String searchDomain =
        ScionUtil.getPropertyOrEnv(PROPERTY_DNS_SEARCH_DOMAINS, ENV_DNS_SEARCH_DOMAINS);
    if (ScionUtil.getPropertyOrEnv(
            PROPERTY_USE_OS_SEARCH_DOMAINS,
            ENV_USE_OS_SEARCH_DOMAINS,
            DEFAULT_USE_OS_SEARCH_DOMAINS)
        || searchDomain != null) {
      String dnsResolver = DNSHelper.searchForDiscoveryService();
      if (dnsResolver != null) {
        return create(dnsResolver, Mode.BOOTSTRAP_SERVER_IP, builder);
      }
      LOG.info("No DNS record found for bootstrap server.");
      throw new ScionRuntimeException(
          "No DNS record found for bootstrap server. This means "
              + "the DNS server may not have NAPTR records for the bootstrap server or your host "
              + "may not have the search domains configured in /etc/resolv.conf or similar.");
    }
    throw new ScionRuntimeException("Could not connect to daemon, DNS or bootstrap resource.");
  }

  /** Configuration errors are reported in every underlay mode, also in "auto". */
  private static void validateSnapAuthConfig() {
    String authKey = Config.getSnapAuthKey();
    String authService = Config.getSnapAuthenticationService();
    if (authService != null && authKey == null) {
      throw new ScionRuntimeException("SNAP auth service configured but no auth key is given");
    } else if (authKey != null && authService == null) {
      throw new ScionRuntimeException("SNAP auth key is configured but no auth service is given");
    }
  }

  /**
   * Bootstraps via a path service with a SNAP token: either an explicitly configured token, or one
   * obtained from the auth service with the API key. The path services are explicitly configured,
   * or discovered via an explicitly configured discovery service, or via the one that the auth
   * service names.
   *
   * @return the service, or {@code null} if neither a token nor an API key is configured, or if
   *     only a token is configured but no path service or discovery service.
   */
  private static <T extends ScionService> T serviceFromSnapAuth(Builder<T> builder) {
    String authKey = Config.getSnapAuthKey();
    String authService = Config.getSnapAuthenticationService();
    String apiToken = getExplicitSnapToken(builder);
    boolean isTokenFromApiKey = isEmpty(apiToken);
    String pathServices = Config.getPathService();
    String discoveryClient = Config.getSnapPathServiceDiscovery();
    if (isTokenFromApiKey && authKey == null) {
      return null; // no SNAP credentials
    }
    if (!isTokenFromApiKey && isEmpty(pathServices) && isEmpty(discoveryClient)) {
      // Token only: leave it to the other bootstrap methods.
      return null;
    }

    if (!isTokenFromApiKey) {
      LOG.info("Using explicit endhost API token.");
    }
    if (!isEmpty(pathServices)) {
      LOG.info("Using explicitly configured path services: {}", pathServices);
    }
    if (!isEmpty(discoveryClient)) {
      LOG.info("Using explicitly configured path service discovery: {}", discoveryClient);
    }
    // implicit path service, explicit discovery service
    if (isEmpty(pathServices) && !isEmpty(discoveryClient)) {
      pathServices = discoverPathServices(discoveryClient);
    }
    // implicit API token
    if (isTokenFromApiKey) {
      AAClient.Result result = AAClient.fetch(authKey, authService);
      apiToken = result.snapToken;
      // implicit path service, implicit API token, implicit discovery service
      if (isEmpty(pathServices)) {
        pathServices = discoverPathServices(discoveryUrl(result.endhostApiDiscoveryUrl));
      }
    }
    if (isEmpty(pathServices)) {
      throw new ScionRuntimeException("SNAP is configured but no PathService is given.");
    }
    // Tokens obtained with the API key expire, they are renewed by the token source.
    // Explicitly configured tokens cannot be renewed. The token source ends up in LocalAS, which
    // closes it with this service, see close().
    SnapTokenSource tokenSource =
        isTokenFromApiKey
            ? SnapTokenSource.fromApiKey(authKey, authService, apiToken)
            : SnapTokenSource.ofStatic(apiToken);
    try {
      builder.snapTokenSource = tokenSource;
      return create(pathServices, Mode.BOOTSTRAP_PATH_SERVICE, builder);
    } catch (RuntimeException e) {
      // In "auto" mode, the other bootstrap methods must not use the closed token source.
      builder.snapTokenSource = null;
      tokenSource.close();
      throw e;
    }
  }

  /**
   * Like scion-sdk: the discovery URL from the AA, or else the global discovery service.
   *
   * @param urlFromAuthService the discovery URL returned by the AA, may be {@code null}
   * @return the URL of the endhost API discovery service
   */
  static String discoveryUrl(String urlFromAuthService) {
    if (!isEmpty(urlFromAuthService)) {
      return urlFromAuthService;
    }
    LOG.info("Using global endhost API discovery: {}", DEFAULT_SNAP_PATH_SERVICE_DISCOVERY);
    return DEFAULT_SNAP_PATH_SERVICE_DISCOVERY;
  }

  /**
   * @return the discovered path services, separated by ';', or {@code null} if there are none.
   */
  private static String discoverPathServices(String discoveryUrl) {
    List<String> candidates = EndhostApiDiscoveryClient.discoverEndhostApis(discoveryUrl);
    if (candidates.isEmpty()) {
      LOG.warn("Endhost API discovery returned no candidates: {}", discoveryUrl);
      return null;
    }
    return String.join(";", candidates);
  }

  /**
   * @return the token from {@link Builder#snapApiToken(String)}, or else the configured one.
   */
  private static String getExplicitSnapToken(Builder<?> builder) {
    return builder.snapApiToken != null ? builder.snapApiToken : Config.getSnapAuthToken();
  }

  private static boolean isEmpty(String s) {
    return s == null || s.isEmpty();
  }

  public static void closeDefault() {
    synchronized (LOCK) {
      if (defaultService != null) {
        defaultService.close();
        defaultService = null;
      }
    }
  }

  private Thread addShutdownHook() {
    // We do not set defaultService to null here. We are in the process of shutting down,
    // so it should be necessary, and it avoids having to deal with locks during shutdown.
    Thread hook = new Thread(this::closeDuringShutdown);
    Runtime.getRuntime().addShutdownHook(hook);
    return hook;
  }

  public void close() {
    closeDuringShutdown();
    // We have to avoid calling this during shutdown, it will throw an exception.
    // THis may be null if the close() is called from the constructor.
    if (shutdownHook != null) {
      Runtime.getRuntime().removeShutdownHook(shutdownHook);
    }
  }

  private void closeDuringShutdown() {
    if (daemonService != null) {
      daemonService.close();
    }
    if (controlService != null) {
      controlService.close();
    }
    if (pathService != null) {
      pathService.close();
    }
    for (ScionUnderlay underlay : underlays) {
      underlay.getProvider().close();
    }
    if (localAS != null) {
      // Stops the renewal of a token obtained with an API key.
      localAS.getSnapTokenSource().close();
    }
  }

  public ScionDatagramChannel openChannel() throws IOException {
    return ScionDatagramChannel.open(this);
  }

  public ScionDatagramChannel openChannel(java.nio.channels.DatagramChannel channel)
      throws IOException {
    return ScionDatagramChannel.open(this, channel);
  }

  /**
   * Resolves the address to a SCION address.
   *
   * @param hostName Destination host name
   * @return A ScionSocketAddress
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   */
  public ScionSocketAddress lookup(String hostName, int port) throws ScionException {
    ScionAddress sa = AddressLookupService.lookupAddress(hostName);
    return ScionSocketAddress.from(sa.getIsdAs(), sa.getInetAddress(), port);
  }

  /**
   * Resolves the address to a SCION address.
   *
   * @param dstAddr Destination address
   * @return A ScionSocketAddress
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   */
  public ScionSocketAddress lookup(InetAddress dstAddr, int port) throws ScionException {
    ScionAddress sa = AddressLookupService.lookupAddress(dstAddr.getHostName());
    return ScionSocketAddress.from(sa.getIsdAs(), sa.getInetAddress(), port);
  }

  /**
   * Resolves the address to a SCION address or returns the address if it is already resolve (i.e.
   * if it is already an instance of ScionSocketAddress).
   *
   * @param dstAddr Destination address
   * @return A ScionSocketAddress
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   */
  public ScionSocketAddress lookup(InetSocketAddress dstAddr) throws ScionException {
    if (dstAddr instanceof ScionSocketAddress) {
      return (ScionSocketAddress) dstAddr;
    }
    ScionAddress sa = AddressLookupService.lookupAddress(dstAddr.getHostString());
    return ScionSocketAddress.from(sa.getIsdAs(), sa.getInetAddress(), dstAddr.getPort());
  }

  /**
   * Request paths from the local ISD/AS to the destination.
   *
   * @param dstIsdAs Destination ISD/AS
   * @param dstScionAddress Destination IP address. Must belong to a SCION enabled end host.
   * @return All paths returned by the path service.
   */
  public List<Path> getPaths(long dstIsdAs, InetSocketAddress dstScionAddress) {
    return getPaths(dstIsdAs, dstScionAddress.getAddress(), dstScionAddress.getPort());
  }

  /**
   * Request paths to the same destination as the provided path.
   *
   * @param dstAddress Destination IP address. Must belong to a SCION enabled end host.
   * @return All paths returned by the path service.
   */
  public List<Path> getPaths(ScionSocketAddress dstAddress) {
    return getPaths(dstAddress.getIsdAs(), dstAddress.getAddress(), dstAddress.getPort());
  }

  /**
   * Request paths for a given underlay of this service. They can only be used on channels of that
   * underlay.
   *
   * @param dstAddress Destination IP address. Must belong to a SCION enabled end host.
   * @param underlay an underlay of this service, see {@link #getUnderlays()}
   * @return All paths returned by the path service.
   * @throws IllegalArgumentException if the underlay is null or belongs to another service
   */
  public List<Path> getPaths(ScionSocketAddress dstAddress, ScionUnderlay underlay) {
    ScionAddress dst = ScionAddress.create(dstAddress.getIsdAs(), dstAddress.getAddress());
    return getPaths(dst, dstAddress.getPort(), underlay);
  }

  /**
   * Request paths to the same destination as the provided path.
   *
   * @param path A path
   * @return All paths returned by the path service.
   */
  public List<Path> getPaths(Path path) {
    return getPaths(path.getRemoteIsdAs(), path.getRemoteAddress(), path.getRemotePort());
  }

  /**
   * Request paths from the local ISD/AS to the destination.
   *
   * @param dstIsdAs Destination ISD/AS
   * @param dstAddress A SCION-enabled Destination IP address
   * @param dstPort Destination port
   * @return All paths returned by the path service. Returns an empty list if no paths are found.
   */
  public List<Path> getPaths(long dstIsdAs, InetAddress dstAddress, int dstPort) {
    return getPaths(ScionAddress.create(dstIsdAs, dstAddress), dstPort);
  }

  /**
   * Resolves the address to a SCION address, request paths, and selects a path using the policy.
   *
   * @param hostName Destination host name
   * @param port Destination port
   * @return All paths returned by the path service.
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   */
  public List<Path> lookupPaths(String hostName, int port) throws ScionException {
    return getPaths(AddressLookupService.lookupAddress(hostName), port);
  }

  /**
   * Resolves the address to a SCION address and requests paths for a given underlay of this
   * service. They can only be used on channels of that underlay.
   *
   * @param hostName Destination host name
   * @param port Destination port
   * @param underlay an underlay of this service, see {@link #getUnderlays()}
   * @return All paths returned by the path service.
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   * @throws IllegalArgumentException if the underlay is null or belongs to another service
   */
  public List<Path> lookupPaths(String hostName, int port, ScionUnderlay underlay)
      throws ScionException {
    checkUnderlay(underlay);
    return getPaths(AddressLookupService.lookupAddress(hostName), port, underlay);
  }

  /**
   * Resolves the address to a SCION address, request paths, and selects a path using the policy.
   *
   * @param dstAddr Destination address
   * @return All paths returned by the path service.
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   */
  public List<Path> lookupPaths(InetSocketAddress dstAddr) throws ScionException {
    return getPaths(AddressLookupService.lookupAddress(dstAddr.getHostString()), dstAddr.getPort());
  }

  /**
   * Request paths from the local ISD/AS to the destination, for the default underlay.
   *
   * @param dstAddress Destination SCION address
   * @return All paths returned by the path service.
   */
  private List<Path> getPaths(ScionAddress dstAddress, int dstPort) {
    return getPaths(dstAddress, dstPort, getDefaultUnderlay());
  }

  private List<Path> getPaths(ScionAddress dstAddress, int dstPort, ScionUnderlay underlay) {
    checkUnderlay(underlay);
    UnderlayProvider provider = underlay.getProvider();
    InetAddress dstIP = dstAddress.getInetAddress();
    List<PathMetadata> paths = getPathList(provider.getLocalIsdAses(), dstAddress.getIsdAs());
    List<Path> scionPaths = new ArrayList<>(paths.size());
    for (PathMetadata meta : paths) {
      InetSocketAddress firstHop = provider.getFirstHop(meta, dstIP, dstPort);
      scionPaths.add(RequestPath.create(meta, dstIP, dstPort, firstHop, underlay));
    }
    return scionPaths;
  }

  /**
   * @throws IllegalArgumentException if the underlay does not belong to this service.
   */
  private void checkUnderlay(ScionUnderlay underlay) {
    if (underlay == null) {
      throw new IllegalArgumentException("The underlay is null");
    }
    if (underlay.getService() != this) {
      throw new IllegalArgumentException("The underlay belongs to a different ScionService");
    }
  }

  /**
   * @return the underlays of this service: UDP first (if available), then SNAPs in order of
   *     preference.
   */
  public List<ScionUnderlay> getUnderlays() {
    return underlays;
  }

  /**
   * @return the underlay that channels use unless another one is set explicitly. It is selected
   *     when the service is created, according to the underlay mode ({@code
   *     org.scion.underlay.mode}).
   */
  public ScionUnderlay getDefaultUnderlay() {
    return defaultUnderlay;
  }

  /**
   * @return local ISD/AS of the default underlay. If multiple are available, it will return the
   *     first one.
   * @deprecated To be removed in 0.8.0.
   */
  @Deprecated
  public long getLocalIsdAs() {
    return getLocalIsdAsList().get(0);
  }

  /**
   * @return all local ISD/ASes of the default underlay, see {@link ScionUnderlay#getLocalIsdAses()}
   */
  public List<Long> getLocalIsdAsList() {
    return getDefaultUnderlay().getLocalIsdAses();
  }

  /**
   * @param hostName hostName of the host to resolve
   * @return The ISD/AS code for a hostname
   * @throws ScionException if the DNS/TXT lookup did not return a (valid) SCION address.
   */
  public long getIsdAs(String hostName) throws ScionException {
    return AddressLookupService.getIsdAs(hostName);
  }

  private List<PathMetadata> getPathList(List<Long> srcIsdAses, long dstIsdAs) {
    List<PathMetadata> list;
    if (pathService != null) {
      // query path service (new endhost API)
      list = new ArrayList<>();
      for (Long srcIsdAs : srcIsdAses) {
        list.addAll(getPathList(srcIsdAs, dstIsdAs));
      }
    } else {
      // query daemon or control service
      // TODO implement multi-ISD capability
      list = getPathList(srcIsdAses.get(0), dstIsdAs);
    }
    return list;
  }

  List<PathMetadata> getPathList(long srcIsdAs, long dstIsdAs) {
    List<PathMetadata> list;
    if (pathService != null) {
      list = PathBuilder.getPathsPS(pathService, localAS, srcIsdAs, dstIsdAs);
    } else if (daemonService != null) {
      list = daemonService.pathsAsMetadata(srcIsdAs, dstIsdAs);
    } else {
      list = PathBuilder.getPathsCS(controlService, localAS, srcIsdAs, dstIsdAs);
    }
    if (LOG.isInfoEnabled()) {
      String src = ScionUtil.toStringIA(srcIsdAs);
      String dst = ScionUtil.toStringIA(dstIsdAs);
      LOG.info("Paths found from {} to {}: {}", src, dst, list.size());
    }
    return list;
  }

  protected ControlServiceGrpc getControlServiceConnection() {
    return controlService;
  }

  protected DaemonServiceGrpc getDaemonConnection() {
    return daemonService;
  }

  protected LocalAS getLocalAS() {
    return localAS;
  }

  public static class Builder<T extends ScionService> {
    protected LocalAS localAS;
    protected ControlServiceGrpc controlService;
    protected PathServiceRpc pathService;
    protected DaemonServiceGrpc daemonService;
    List<UnderlayProvider> underlays;
    UnderlayProvider defaultUnderlay;
    String snapApiToken;
    // Set by the bootstrap, takes precedence over snapApiToken.
    SnapTokenSource snapTokenSource;

    public static Builder<ScionService> create() {
      return new Builder<>();
    }

    @SuppressWarnings("unchecked")
    public T build() {
      return (T) new ScionService(this);
    }

    public Builder<T> localAs(LocalAS localAS) {
      this.localAS = localAS;
      return this;
    }

    public Builder<T> controlService(ControlServiceGrpc controlService) {
      this.controlService = controlService;
      return this;
    }

    public Builder<T> daemonService(DaemonServiceGrpc daemonService) {
      this.daemonService = daemonService;
      return this;
    }

    public Builder<T> pathService(PathServiceRpc pathService) {
      this.pathService = pathService;
      return this;
    }

    Builder<T> bootstrap(BootstrapResult result, UnderlayProvider defaultUnderlay) {
      this.localAS = result.getLocalAS();
      this.underlays = result.getUnderlays();
      this.defaultUnderlay = defaultUnderlay;
      return this;
    }

    /**
     * Sets a SNAP token. It takes precedence over a configured token ({@code
     * SCION_SNAP_AUTH_TOKEN}) and API key. Like a configured token, it is never renewed.
     *
     * @param apiToken the SNAP token
     * @return this builder
     */
    public Builder<T> snapApiToken(String apiToken) {
      this.snapApiToken = apiToken;
      return this;
    }
  }
}
