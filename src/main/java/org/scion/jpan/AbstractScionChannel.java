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

import java.io.Closeable;
import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.AlreadyConnectedException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.HashSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.scion.jpan.internal.*;
import org.scion.jpan.internal.header.ExtensionHeader;
import org.scion.jpan.internal.header.HeaderConstants;
import org.scion.jpan.internal.header.ScionHeaderParser;
import org.scion.jpan.internal.header.ScmpParser;
import org.scion.jpan.internal.udp.DispatcherPortRange;
import org.scion.jpan.internal.udp.UdpUnderlay;
import org.scion.jpan.internal.util.ByteUtil;
import org.scion.jpan.internal.util.Config;
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.selectors.PathSelectorFixed;

abstract class AbstractScionChannel<C extends AbstractScionChannel<?>> implements Closeable {

  protected static final int DEFAULT_BUFFER_SIZE = 2000;
  private final java.nio.channels.DatagramChannel channel;
  private ByteBuffer bufferReceive;
  private ByteBuffer bufferSend;

  private final Object stateLock = new Object();
  private final ReentrantLock readLock = new ReentrantLock();
  private final ReentrantLock writeLock = new ReentrantLock();

  private boolean isConnected = false;
  private InetAddress localAddress;
  private boolean cfgReportFailedValidation = false;
  private final ScionService service;
  private int cfgExpirationSafetyMargin = Config.getPathExpiryMarginSeconds();
  private int cfgTrafficClass;
  private Consumer<Scmp.ErrorMessage> errorListener;
  private InetSocketAddress overrideExternalAddress = null;
  private final PathSelector pathSelectorForConnect;
  private PathSelector pathSelectorForConnectPath;
  private final PathSelectorFactory pathSelectorFactory;
  // The underlay of `service` that this channel uses; null iff `service` is null.
  private final ScionUnderlay scionUnderlay;
  // This channel's instance of `scionUnderlay`: plain UDP or a SNAP tunnel; it owns `channel`.
  private final Underlay underlay;

  /**
   * @param scionUnderlay the underlay to use; its service is the service of the channel. {@code
   *     null} for a channel without ScionService, which uses plain UDP.
   * @param channel the channel to use, or {@code null} for a new one
   * @throws IOException e.g. if the SNAP data plane cannot be resolved
   */
  protected AbstractScionChannel(
      ScionUnderlay scionUnderlay,
      java.nio.channels.DatagramChannel channel,
      PathSelector connectSelector,
      PathSelectorFactory pathSelectorFactory)
      throws IOException {
    this.scionUnderlay = scionUnderlay;
    this.underlay = createUnderlay(scionUnderlay, channel);
    this.channel = underlay.channel();
    this.service = scionUnderlay == null ? null : scionUnderlay.getService();
    this.bufferReceive = ByteBuffer.allocateDirect(2000);
    this.bufferSend = ByteBuffer.allocateDirect(2000);
    this.pathSelectorForConnect = connectSelector;
    this.pathSelectorFactory = pathSelectorFactory;
  }

  private static Underlay createUnderlay(ScionUnderlay scionUnderlay, DatagramChannel channel)
      throws IOException {
    if (scionUnderlay == null) {
      // Without service, we have no border routers.
      return new UdpUnderlay(null, channel);
    }
    return scionUnderlay.getProvider().createUnderlay(channel);
  }

  /**
   * @param service the service, or {@code null}
   * @return the default underlay of the service, or {@code null} if the service is {@code null}.
   */
  static ScionUnderlay defaultUnderlay(ScionService service) {
    return service == null ? null : service.getDefaultUnderlay();
  }

  protected void configureBlocking(boolean block) throws IOException {
    synchronized (stateLock) {
      underlay.configureBlocking(block);
    }
  }

  public boolean isBlocking() {
    synchronized (stateLock) {
      return underlay.isBlocking();
    }
  }

  /**
   * Get the path policy.
   *
   * @return the current path policy
   * @deprecated Please use getPathSelector().getPathPolicy() instead.
   */
  @Deprecated // TODO remove in 0.8.0
  public PathPolicy getPathPolicy() {
    synchronized (stateLock) {
      return getPathSelector().getPathPolicy();
    }
  }

  /**
   * Set the path policy. The default path policy is set in {@link PathPolicy#DEFAULT}. If the
   * channel is connected, this method will request a new path using the new policy.
   *
   * <p>After initially setting the path policy, it is used to request a new path during write() and
   * send() whenever a path turns out to be close to expiration.
   *
   * @param pathPolicy the new path policy
   * @see PathPolicy#DEFAULT
   * @deprecated Please use getPathSelector().setPathPolicy() instead.
   */
  @Deprecated // TODO remove in 0.8.0
  public void setPathPolicy(PathPolicy pathPolicy) {
    synchronized (stateLock) {
      getPathSelector().setPathPolicy(pathPolicy);
    }
  }

  /**
   * Returns the PathSelector used for {@link #connect(SocketAddress)};
   *
   * @return the path selector
   */
  public PathSelector getPathSelector() {
    if (pathSelectorForConnectPath != null) {
      return pathSelectorForConnectPath;
    }
    return pathSelectorForConnect;
  }

  public PathSelectorFactory getPathSelectorFactory() {
    return pathSelectorFactory;
  }

  protected PathSelector createPathSelector(InetSocketAddress remote) throws IOException {
    ScionSocketAddress remoteSSA = service.lookup(remote);
    PathSelector ps = pathSelectorFactory.createPathSelector(scionUnderlay);
    ps.open(remoteSSA);
    return ps;
  }

  /**
   * Return the ScionService used by this channel. A ScionService is, for example, required for
   * lookup up a path from a daemon or control server. See also {@link
   * ScionDatagramChannel#open(ScionService)}.
   *
   * @return the service or 'null'.
   */
  public ScionService getService() {
    synchronized (stateLock) {
      return this.service;
    }
  }

  /**
   * @return the underlay that this channel uses, or {@code null} if the channel has no ScionService
   *     (it then uses plain UDP).
   */
  public ScionUnderlay getUnderlay() {
    return scionUnderlay;
  }

  protected DatagramChannel channel() {
    synchronized (stateLock) {
      return channel;
    }
  }

  @SuppressWarnings("unchecked")
  public C bind(InetSocketAddress address) throws IOException {
    synchronized (stateLock) {
      channel.bind(address);
      localAddress = ((InetSocketAddress) channel.getLocalAddress()).getAddress();
      underlay.onBound();
      return (C) this;
    }
  }

  protected void ensureBound() throws IOException {
    synchronized (stateLock) {
      if (localAddress == null) {
        DispatcherPortRange ports =
            scionUnderlay == null ? null : scionUnderlay.getProvider().getPortRange();
        // With port range "ALL", any port works, so we use an ephemeral port.
        if (ports != null && ports.hasPortRange() && !ports.hasPortRangeALL()) {
          // This is a bit ugly, we iterate through all ports to find a free one.
          int min = ports.getPortMin();
          int max = ports.getPortMax();
          for (int port = min; port <= max; port++) {
            try {
              bind(new InetSocketAddress(port));
              return;
            } catch (IOException e) {
              // ignore and try next port
            }
          }
          throw new IOException("No free port found in SCION port range: " + min + "-" + max);
        } else {
          bind(null);
        }
      }
    }
  }

  /**
   * Returns the local address. Note that this may change as the path changes, e.g. if we connect to
   * a new border router on a different network interface. This will always return the local
   * interface address, not a potential publicly visible SNAP or NAT address.
   *
   * @see DatagramChannel#getLocalAddress()
   * @return The local address.
   * @throws IOException If an I/O error occurs
   */
  public InetSocketAddress getLocalAddress() throws IOException {
    synchronized (stateLock) {
      if (localAddress == null) {
        return null;
      }
      int port = ((InetSocketAddress) channel.getLocalAddress()).getPort();
      return new InetSocketAddress(localAddress, port);
    }
  }

  /**
   * Returns the remote address.
   *
   * @return The remote address or 'null' if this channel is not connected.
   * @see DatagramChannel#getRemoteAddress()
   * @see #connect(SocketAddress)
   * @see #connect(Path)
   * @throws IOException If an I/O error occurs
   */
  public InetSocketAddress getRemoteAddress() throws IOException {
    if (!isConnected) {
      return null;
    }
    return getPathSelector().getRemoteSocketAddress();
  }

  public void disconnect() throws IOException {
    synchronized (stateLock) {
      isConnected = false;
      if (pathSelectorForConnect != null) {
        pathSelectorForConnect.close();
      }
      if (pathSelectorForConnectPath != null) {
        pathSelectorForConnectPath.close();
        pathSelectorForConnectPath = null;
      }
    }
  }

  public boolean isOpen() {
    synchronized (stateLock) {
      return channel.isOpen();
    }
  }

  @Override
  public void close() throws IOException {
    try {
      // Not under stateLock: bind() holds it during the first SNAP handshake, which this aborts.
      underlay.close();
    } finally {
      synchronized (stateLock) {
        isConnected = false;
        if (pathSelectorForConnect != null) {
          pathSelectorForConnect.close();
        }
        if (pathSelectorForConnectPath != null) {
          pathSelectorForConnectPath.close();
          pathSelectorForConnectPath = null;
        }
      }
    }
  }

  /**
   * Connect to a destination host.
   *
   * <p>NB: A SCION channel will internally connect to the next border router (first hop) instead of
   * the remote host. <br>
   * If the address is an instance of {@link ScionPathAddress} then connect will use the path
   * associated with the address, see {@link #connect(Path)}.
   *
   * <p>NB: This method does internally not call {@link
   * java.nio.channels.DatagramChannel}.connect(), instead it calls bind(). That means this method
   * does NOT perform any additional security checks associated with connect(), only those
   * associated with bind().
   *
   * @param addr Address of remote host.
   * @return This channel.
   * @throws IOException for example when the first hop (border router) cannot be connected.
   */
  public C connect(SocketAddress addr) throws IOException {
    // For reference: Java DatagramChannel behavior:
    // - fresh channel has getLocalAddress() == null
    // - connect() and send() cause internal bind()
    //   -> bind() after connect() or send() causes AlreadyBoundException
    //   - send(), receive() and bind(null) bind to ANY
    // - connect() and bind() have lock conflict with concurrent call to receiver()
    // - connect() after bind() is fine, but it changes the local address from ANY to specific IF

    // We have two manage two connection states, internal (state of the internally used channel)
    // and external (as reported to API users).

    // Externally, for an API user:
    // Our policy is that a connection only determines the _address_ of the remote host,
    // the _route_ to the remote host (i.e. border routers) may change.
    //
    // Internally:
    // However, internally, we do _not_ connect() to the first hop.
    // Usually, connections prevent receiving/sending packets to other IPs.
    // Since this IP (which is the first hop) may change, which would require us to disconnect() and
    // re-connect(), which causes two problems:
    // a) connect() may block infinitely if a receive() is in progress and
    // b) disconnect() sets the local port to 0
    //    (before JDK 14, see https://bugs.openjdk.org/browse/JDK-8231880).
    //
    // Again, externally:
    // We still need to make getLocalAddress() return a local IP after connect() so
    // we call bind(null). We have to do it here, and not lazily during getLocalAddress(),
    // because bind() may block when a concurrent receive() is on progress.
    synchronized (stateLock) {
      checkConnected(false);
      if (!(addr instanceof InetSocketAddress)) {
        throw new IllegalArgumentException(
            "connect() requires an InetSocketAddress or a ScionSocketAddress.");
      }

      ScionSocketAddress destination;
      if (addr instanceof ScionSocketAddress) {
        destination = (ScionSocketAddress) addr;
      } else {
        destination = service.lookup((InetSocketAddress) addr);
      }

      synchronized (stateLock) {
        checkConnected(false);
        ensureBound();
        resolveWildcardLocalAddress();
        pathSelectorForConnect.open(destination);
        isConnected = true;
        return (C) this;
      }
    }
  }

  /**
   * Connect to a destination host. Note:<br>
   * - A SCION channel will internally connect to the next border router (first hop) instead of the
   * remote host. <br>
   * - The path will be replaced with a new path once it is expired.<br>
   *
   * <p>NB: This method does internally not call {@link
   * java.nio.channels.DatagramChannel#connect(SocketAddress)}. That means this method does NOT
   * perform any additional security checks associated with connect(). It will however perform a
   * `bind(null)` unless the channel is already bound.
   *
   * <p>"connect()" is understood to provide connect to a destination address (IP+port).<br>
   * - send()ing packet to another destination will cause an Exception.<br>
   * - packets received from a different destination will be dropped.<br>
   * - connecting to a given Path only connects to the destination address, the path (route) itself
   * may change, i.e. different border routers may be used.
   *
   * @param path Path to the remote host.
   * @return This channel.
   * @throws IOException for example when the first hop (border router) cannot be connected.
   * @deprecated Use with caution, paths are not refreshed or exchanged in case of errors.
   */
  @Deprecated
  public C connect(Path path) throws IOException {
    if (!(path instanceof RequestPath)) {
      // Technically we could probably allow this, but it feels like an abuse of the API,
      throw new IllegalStateException("The path must be a request path.");
    }
    checkPathUnderlay(path);

    synchronized (stateLock) {
      checkConnected(false);
      ensureBound();
      resolveWildcardLocalAddress();
      pathSelectorForConnectPath = PathSelectorFixed.create(path);
      pathSelectorForConnectPath.open(path.getRemoteSocketAddress());
      isConnected = true;
      return (C) this;
    }
  }

  private void resolveWildcardLocalAddress() {
    // Do we really need this?
    // - It ensures that after connect we have a proper local address for getLocalAddress(),
    //   this is what connect() should do.
    // - It allows us to have an ANY address underneath which could help with interface
    //   switching.
    if (localAddress.isAnyLocalAddress()) {
      InetAddress externalIp = underlay.externalIp();
      if (externalIp != null) {
        localAddress = externalIp;
      }
    }
  }

  /**
   * Get the currently connected path. The connected path is set during {@link #connect(Path)} and
   * may be refreshed when expired.
   *
   * @return the current Path or `null` if not path is connected.
   */
  public Path getConnectionPath() {
    synchronized (stateLock) {
      return isConnected ? getPathSelector().getPath() : null;
    }
  }

  protected Path getConnectedPathOrThrow() throws IOException {
    synchronized (stateLock) {
      Path path = getPathSelector().getPath();
      if (path == null) {
        ScionSocketAddress remote = getPathSelector().getRemoteSocketAddress();
        throw new IOException("No path found to destination: " + remote);
      }
      return path;
    }
  }

  /**
   * @param buffer Buffer that can take the data of the incoming packet
   * @param expectedHdrTypeId E.g. SCMP(202) or UDP (17)
   * @return Pth that can be used for responding to the packet
   * @throws IOException In case of error, including SCMP errors.
   */
  protected ResponsePath receiveFromChannel(ByteBuffer buffer, int expectedHdrTypeId)
      throws IOException {
    ensureBound();
    while (true) {
      buffer.clear();
      InetSocketAddress srcAddress = receiveUnderlay(buffer);
      if (srcAddress == null) {
        // this indicates nothing is available - non-blocking mode
        return null;
      }
      buffer.flip();

      // Update NAT mapping timer. We do this before validating the packet because _any_ packet
      // is sufficient to keep the mapping alive.
      underlay.onPacketReceived(srcAddress);

      if (!validate(buffer.asReadOnlyBuffer())) {
        continue;
      }

      HeaderConstants.HdrTypes hdrType = ScionHeaderParser.extractNextHeader(buffer);
      // From here on we use linear reading using the buffer's position() mechanism
      buffer.position(ScionHeaderParser.extractHeaderLength(buffer));
      // Check for extension headers.
      // This should be mostly unnecessary, however we sometimes saw SCMP error headers wrapped
      // in extensions headers.
      hdrType = receiveExtensionHeader(buffer, hdrType);

      InetSocketAddress firstHopAddress = getFirstHopAddress(buffer, srcAddress);
      if (firstHopAddress == null) {
        // invalid router ID -> drop packet
        continue;
      }
      ResponsePath path =
          ScionHeaderParser.extractResponsePath(buffer, firstHopAddress, scionUnderlay);
      if (hdrType.code() == expectedHdrTypeId) {
        return path;
      } else if (hdrType == HeaderConstants.HdrTypes.SCMP) {
        receiveScmp(buffer, path);
      } else {
        // drop silently
      }
    }
  }

  protected InetSocketAddress getFirstHopAddress(ByteBuffer buffer, InetSocketAddress srcAddress) {
    return underlay.firstHopOfResponse(buffer, srcAddress);
  }

  protected static HeaderConstants.HdrTypes receiveExtensionHeader(
      ByteBuffer buffer, HeaderConstants.HdrTypes hdrType) {
    if (hdrType == HeaderConstants.HdrTypes.END_TO_END
        || hdrType == HeaderConstants.HdrTypes.HOP_BY_HOP) {
      ExtensionHeader extHdr = ExtensionHeader.consume(buffer);
      // Currently we are not doing much here except hoping for an SCMP header
      hdrType = extHdr.nextHdr();
      if (hdrType != HeaderConstants.HdrTypes.SCMP) {
        throw new UnsupportedOperationException("Extension header not supported: " + hdrType);
      }
    }
    return hdrType;
  }

  protected void receiveScmp(ByteBuffer buffer, ResponsePath path) throws IOException {
    checkListeners(ScmpParser.consume(buffer, path), true);
  }

  protected void checkListeners(Scmp.Message scmpMsg, boolean throwOnError) throws IOException {
    /*
     * Behavior:
     * Error 1: Destination Unreachable -> throw NoRouteToHost or PortUnreachable
     * Error 2: PacketTooBig -> throw ProtocolException?
     * Error 4: ParameterProblem -> throw ProtocolException?
     * Error 5: External Interface Down: Don't throw, report path as faulty and get next path
     * Error 6: Internal Connectivity Down: Don't throw, report path as faulty and get next path
     *
     * Errors 5 and 6 could throw NoRouteToHost if they run out of paths....
     */
    synchronized (stateLock) {
      if (errorListener != null && scmpMsg.getTypeCode().isError()) {
        errorListener.accept((Scmp.ErrorMessage) scmpMsg);
      }
      if (!throwOnError) {
        return;
      }
      switch (scmpMsg.getTypeCode().type()) {
        case ERROR_1:
          if (scmpMsg.getTypeCode() == Scmp.TypeCode.TYPE_1_CODE_4) {
            throw new PortUnreachableException(scmpMsg.toString());
          }
          throw new NoRouteToHostException(scmpMsg.toString());
        case ERROR_2:
        case ERROR_4:
          throw new ProtocolException(scmpMsg.toString());
        case ERROR_5:
        case ERROR_6:
          if (isConnected()) {
            getPathSelector().reportError((Scmp.ErrorMessage) scmpMsg);
          } else {
            // We throw an exception here.
            // Alternatively, we could just swallow the error, after all this is an unreliable
            // protocol...
            throw new NoRouteToHostException(scmpMsg.toString());
          }
          break;
        default:
          // ignore
      }
    }
  }

  /**
   * This allows overriding the source address in SCION headers. This can be useful when a host is
   * located behind a NAT. The specified source address should in this case be the external address
   * of the NAT.
   *
   * @param address The external source address
   */
  public void setOverrideSourceAddress(InetSocketAddress address) {
    overrideExternalAddress = address;
  }

  /**
   * Return the currently assigned override source address. Override addresses can be assigned via
   * {@link #setOverrideSourceAddress(InetSocketAddress)} or implicitly by opening a SNAP
   * connection.
   *
   * @return the address.
   */
  public InetSocketAddress getOverrideSourceAddress() {
    if (overrideExternalAddress != null) {
      return overrideExternalAddress;
    }
    return underlay.currentSourceAddress();
  }

  private InetSocketAddress getSourceAddress(Path path) throws IOException {
    // Externally visible address
    if (overrideExternalAddress != null) {
      return overrideExternalAddress;
    }
    return underlay.sourceAddress(path);
  }

  protected int sendRaw(ByteBuffer buffer, Path path) throws IOException {
    return underlay.send(buffer, path);
  }

  protected InetSocketAddress receiveUnderlay(ByteBuffer buffer) throws IOException {
    return underlay.receive(buffer);
  }

  /**
   * Makes this channel non-blocking and registers {@code selector} for reading. The selector does
   * not report packets that the underlay has already read (a SNAP tunnel does that during a
   * handshake): check {@link #hasPendingUnderlayPackets()} before waiting. The selector is woken
   * when such a packet arrives. Call {@link #unregisterReadSelector} before closing the selector.
   */
  protected void registerReadSelector(Selector selector) throws IOException {
    configureBlocking(false);
    underlay.channel().register(selector, SelectionKey.OP_READ);
    underlay.addWakeupSelector(selector);
  }

  protected void unregisterReadSelector(Selector selector) {
    underlay.removeWakeupSelector(selector);
  }

  /**
   * @return whether {@link #receiveUnderlay} has packets that a selector does not report, see
   *     {@link #registerReadSelector}.
   */
  protected boolean hasPendingUnderlayPackets() {
    return underlay.hasPendingPackets();
  }

  /**
   * The listener will be called for every SCMP error message that is received.
   *
   * @param listener A consumer for error messages. Use 'null' to deregister the listener.
   * @return The previous registered listener, may be 'null'.
   */
  public Consumer<Scmp.ErrorMessage> setScmpErrorListener(Consumer<Scmp.ErrorMessage> listener) {
    synchronized (stateLock) {
      Consumer<Scmp.ErrorMessage> old = errorListener;
      errorListener = listener;
      return old;
    }
  }

  protected void checkService() throws IllegalStateException {
    synchronized (stateLock) {
      if (service == null) {
        throw new IllegalStateException("This operation requires a ScionService.");
      }
    }
  }

  protected void checkOpen() throws ClosedChannelException {
    synchronized (stateLock) {
      if (!channel.isOpen()) {
        throw new ClosedChannelException();
      }
    }
  }

  protected void checkConnected(boolean requiredState) {
    synchronized (stateLock) {
      if (requiredState != isConnected) {
        if (isConnected) {
          throw new AlreadyConnectedException();
        } else {
          throw new NotYetConnectedException();
        }
      }
    }
  }

  public boolean isConnected() {
    synchronized (stateLock) {
      return isConnected;
    }
  }

  @SuppressWarnings("unchecked")
  public <T> T getOption(SocketOption<T> option) throws IOException {
    checkOpen();
    synchronized (stateLock) {
      if (option instanceof ScionSocketOptions.SciSocketOption) {
        if (ScionSocketOptions.SCION_API_THROW_PARSER_FAILURE.equals(option)) {
          return (T) (Boolean) cfgReportFailedValidation;
        } else if (ScionSocketOptions.SCION_PATH_EXPIRY_MARGIN.equals(option)) {
          return (T) (Integer) cfgExpirationSafetyMargin;
        } else if (ScionSocketOptions.SCION_TRAFFIC_CLASS.equals(option)) {
          return (T) (Integer) cfgTrafficClass;
        } else {
          throw new UnsupportedOperationException();
        }
      }

      if (StandardSocketOptions.SO_BROADCAST.equals(option)) {
        throw new UnsupportedOperationException();
      }
      return channel.getOption(option);
    }
  }

  @SuppressWarnings("unchecked")
  public <T> C setOption(SocketOption<T> option, T t) throws IOException {
    checkOpen();
    synchronized (stateLock) {
      if (option instanceof ScionSocketOptions.SciSocketOption) {
        if (ScionSocketOptions.SCION_API_THROW_PARSER_FAILURE.equals(option)) {
          cfgReportFailedValidation = (Boolean) t;
        } else if (ScionSocketOptions.SCION_PATH_EXPIRY_MARGIN.equals(option)) {
          cfgExpirationSafetyMargin = (Integer) t;
          pathSelectorForConnect.setExpirationSafetyMargin(cfgExpirationSafetyMargin);
        } else if (ScionSocketOptions.SCION_TRAFFIC_CLASS.equals(option)) {
          int trafficClass = (Integer) t;
          if (trafficClass < 0 || trafficClass > 255) {
            throw new IllegalArgumentException("trafficClass is not in range 0 -- 255");
          }
          cfgTrafficClass = trafficClass;
        } else {
          throw new UnsupportedOperationException();
        }
      } else {
        if (StandardSocketOptions.SO_BROADCAST.equals(option)) {
          throw new UnsupportedOperationException();
        }
        channel.setOption(option, t);
      }
      return (C) this;
    }
  }

  protected int getCfgExpirationSafetyMargin() {
    return cfgExpirationSafetyMargin;
  }

  private void checkLockedForRead() {
    if (!readLock().isHeldByCurrentThread()) {
      throw new IllegalStateException("Access must be READ locked!");
    }
  }

  private void checkLockedForWrite() {
    if (!writeLock().isHeldByCurrentThread()) {
      throw new IllegalStateException("Access must be WRITE locked!");
    }
  }

  /**
   * @param requiredSize minimum required buffer size
   * @return ByteBuffer usable for sending data.
   */
  protected final ByteBuffer getBufferSend(int requiredSize) {
    checkLockedForWrite();
    if (bufferSend.capacity() < requiredSize) {
      bufferSend = ByteBuffer.allocateDirect(requiredSize);
    }
    return bufferSend;
  }

  /**
   * @param requiredSize minimum required buffer size
   * @return ByteBuffer usable for receiving data.
   */
  protected final ByteBuffer getBufferReceive(int requiredSize) {
    checkLockedForRead();
    if (bufferReceive.capacity() < requiredSize) {
      bufferReceive = ByteBuffer.allocateDirect(requiredSize);
    }
    return bufferReceive;
  }

  /**
   * @param buffer The output buffer
   * @param path path
   * @param payloadLength payload length
   * @param hdrTypeId Header type e.g. SCMP(202) or UDP (17)
   * @throws IOException in case of IOException.
   */
  protected void buildHeader(
      ByteBuffer buffer, Path path, int payloadLength, int hdrTypeId, ByteUtil.MutInt port)
      throws IOException {
    checkPathUnderlay(path);
    synchronized (stateLock) {
      // We need to be bound to a local port in order to have a valid local address.
      // This may be necessary for getSourceAddress(), but it is definitely necessary for
      // consistent API behavior that getLocalAddress() should return an address after send().
      ensureBound();
      buffer.clear();
      InetAddress srcAddress;
      if (path instanceof ResponsePath) {
        // We get the source ISD/AS and IP from the path because ScionService may be null.
        // Also, we may be behind a NAT or SNAP, so the path's address is known to be correct.
        ResponsePath rPath = (ResponsePath) path;
        srcAddress = rPath.getLocalAddress();
        port.set(rPath.getLocalPort());
      } else {
        InetSocketAddress src = getSourceAddress(path);
        srcAddress = src.getAddress();
        port.set(src.getPort());
      }

      byte[] rawPath = path.getRawPath();
      ScionHeaderParser.write(
          buffer,
          payloadLength,
          rawPath.length,
          path.getLocalIsdAs(),
          srcAddress.getAddress(),
          path.getRemoteIsdAs(),
          path.getRemoteAddress().getAddress(),
          hdrTypeId,
          cfgTrafficClass);
      ScionHeaderParser.writePath(buffer, rawPath);
    }
  }

  /**
   * Checks that the path can be used with this channel's underlay. A path is compatible if it has
   * no underlay, if the channel has no underlay (no ScionService), or if both underlays are of the
   * same type and serve the same local ISD/ASes. The latter allows, for example, replying through a
   * channel of a different ScionService of the same AS.
   *
   * @throws IllegalArgumentException if the path was created for an incompatible underlay.
   */
  private void checkPathUnderlay(Path path) {
    // TODO Paths without underlay (e.g. created manually, or received by a channel without
    //  ScionService) are accepted for now. They should be rejected, or be tagged with an underlay
    //  when they are created.
    ScionUnderlay pathUnderlay = path.getUnderlay();
    if (pathUnderlay == null || scionUnderlay == null || pathUnderlay == scionUnderlay) {
      return;
    }
    if (pathUnderlay.getType() != scionUnderlay.getType()
        || !new HashSet<>(pathUnderlay.getLocalIsdAses())
            .equals(new HashSet<>(scionUnderlay.getLocalIsdAses()))) {
      throw new IllegalArgumentException(
          "The path belongs to a different underlay ("
              + pathUnderlay
              + ") than the channel ("
              + scionUnderlay
              + ")");
    }
  }

  protected boolean validate(ByteBuffer buffer) throws ScionException {
    synchronized (stateLock) {
      String validationResult = ScionHeaderParser.validate(buffer.asReadOnlyBuffer());
      if (validationResult != null && cfgReportFailedValidation) {
        throw new ScionException(validationResult);
      }
      return validationResult == null;
    }
  }

  protected ReentrantLock readLock() {
    return this.readLock;
  }

  protected ReentrantLock writeLock() {
    return writeLock;
  }

  protected Object stateLock() {
    return stateLock;
  }
}
