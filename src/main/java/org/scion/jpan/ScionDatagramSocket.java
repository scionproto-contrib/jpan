// Copyright 2024 ETH Zurich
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
import java.io.UncheckedIOException;
import java.net.*;
import java.net.DatagramSocketImpl;
import java.nio.ByteBuffer;
import java.nio.channels.AlreadyBoundException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.IllegalBlockingModeException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.scion.jpan.internal.*;
import org.scion.jpan.internal.util.SimpleCache;
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.selectors.PathSelectorFactory;

/**
 * A DatagramSocket that is SCION path aware. It can send and receive SCION packets.
 *
 * <p>Note: use of this class is discouraged in favor of org.scion.{@link ScionDatagramChannel}. The
 * reason is that this class' API (InetAddress and DatagramPacket) cannot be extended to support
 * SCION paths. As a consequence, a server needs to cache paths internally which requires memory and
 * may cause exceptions if more connections (=paths) are managed than the configured thresholds
 * allows.
 */
public class ScionDatagramSocket extends java.net.DatagramSocket {

  private static final Set<SocketOption<?>> supportedOptions;

  static {
    HashSet<SocketOption<?>> options = new HashSet<>();
    options.add(ScionSocketOptions.SCION_API_THROW_PARSER_FAILURE);
    options.add(ScionSocketOptions.SCION_PATH_EXPIRY_MARGIN);

    options.add(StandardSocketOptions.SO_SNDBUF);
    options.add(StandardSocketOptions.SO_RCVBUF);
    options.add(StandardSocketOptions.SO_REUSEADDR);
    options.add(StandardSocketOptions.IP_TOS);
    supportedOptions = Collections.unmodifiableSet(options);
  }

  private final SelectingDatagramChannel channel;
  private boolean isBound = false;
  // The path cache is used in server applications. Incoming packets are added to the path cache.
  // Outgoing response packets try to use the cached paths.
  private final SimpleCache<InetSocketAddress, Path> pathCache = new SimpleCache<>(100);
  private final Object closeLock = new Object();

  public ScionDatagramSocket() throws SocketException {
    this(new InetSocketAddress(0));
  }

  public ScionDatagramSocket(int port) throws SocketException {
    this(port, null);
  }

  public ScionDatagramSocket(int port, InetAddress bindAddress) throws SocketException {
    this(new InetSocketAddress(bindAddress, port));
  }

  public ScionDatagramSocket(SocketAddress bindAddress) throws SocketException {
    this(bindAddress, createScionChannel());
  }

  private static SelectingDatagramChannel createScionChannel() throws SocketException {
    try {
      return SelectingDatagramChannel.newBuilder().open();
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  // "private" for consistency, all non-standard constructors are private -> use create()
  protected ScionDatagramSocket(SocketAddress bindAddress, SelectingDatagramChannel scionChannel)
      throws SocketException {
    super(new DummyDatagramSocketImpl());
    this.channel = scionChannel;
    // DatagramSockets always immediately bind unless the bindAddress is null.
    if (bindAddress != null) {
      try {
        channel.bind(checkAddress(bindAddress));
        isBound = true;
      } catch (IOException e) {
        throw new SocketException(e.getMessage());
      }
    }
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  public static synchronized void setDatagramSocketImplFactory(DatagramSocketImplFactory factory)
      throws IOException {
    throw new UnsupportedOperationException(); // TODO?
  }

  private void checkOpen() throws SocketException {
    if (isClosed()) {
      throw new SocketException("Socket is closed");
    }
  }

  private void checkBlockingMode() {
    if (channel.isBlocking()) {
      throw new IllegalBlockingModeException();
    }
  }

  private static InetSocketAddress checkAddress(SocketAddress address) {
    if (!(address instanceof InetSocketAddress)) {
      throw new IllegalArgumentException("Address must be an InetSocketAddress");
    }
    return (InetSocketAddress) address;
  }

  private static InetSocketAddress checkAddressOrNull(SocketAddress address) {
    if (address != null && !(address instanceof InetSocketAddress)) {
      throw new IllegalArgumentException("Address must be an InetSocketAddress");
    }
    return (InetSocketAddress) address;
  }

  private static void checkPath(Path path) {
    if (path == null) {
      throw new IllegalArgumentException("Path must not be null");
    }
  }

  private static void checkAddress(InetAddress address) {
    if (address == null) {
      throw new IllegalArgumentException("Address must not be null");
    }
  }

  private static void checkPort(int port) {
    if (port < 0 || port > 65535) {
      throw new IllegalArgumentException("Port out of range: " + port);
    }
  }

  @Override
  public synchronized void bind(SocketAddress address) throws SocketException {
    try {
      channel.bind(checkAddressOrNull(address));
      isBound = true;
    } catch (AlreadyBoundException e) {
      throw new SocketException("already bound");
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  /**
   * Connect to a destination using a specific path. See {@link ScionDatagramChannel#connect(Path)}
   * for details.
   *
   * @param path path to destination
   * @see ScionDatagramChannel#connect(Path)
   * @deprecated To be removed in 0.8.0 Please use {@link #connect(SocketAddress)}
   */
  @Deprecated
  public synchronized void connect(Path path) {
    try {
      channel.connect(path);
    } catch (IOException e) {
      throw new UncheckedIOException("connect failed", e);
    }
  }

  @Override
  public synchronized void connect(InetAddress address, int port) {
    checkAddress(address);
    try {
      connect(new InetSocketAddress(address, port));
    } catch (IOException e) {
      throw new UncheckedIOException("connect failed", e);
    }
  }

  @Override
  public synchronized void connect(SocketAddress address) throws SocketException {
    try {
      if (channel.isConnected()) {
        channel.disconnect();
      }
      channel.connect(checkAddress(address));
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized void disconnect() {
    try {
      channel.disconnect();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public boolean isBound() {
    return isBound;
  }

  @Override
  public boolean isConnected() {
    return channel.isConnected();
  }

  @Override
  public synchronized void close() {
    synchronized (closeLock) {
      try {
        channel.close();
      } catch (IOException e) {
        throw new ScionRuntimeException(e);
      }
    }
  }

  @Override
  public boolean isClosed() {
    synchronized (closeLock) {
      return !channel.isOpen();
    }
  }

  @Override
  public InetAddress getInetAddress() {
    try {
      return channel.getLocalAddress().getAddress();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public int getPort() {
    try {
      return channel.getLocalAddress().getPort();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public SocketAddress getRemoteSocketAddress() {
    try {
      return channel.getRemoteAddress();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public SocketAddress getLocalSocketAddress() {
    try {
      return channel.getLocalAddress();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public void send(DatagramPacket packet) throws IOException {
    checkOpen();
    checkBlockingMode();

    // Synchronize on packet because this is what the Java DatagramSocket does.
    synchronized (packet) {
      // TODO synchronize also on writeLock()!
      if (isConnected()) {
        if (packet.getAddress() != null
            && !channel.getRemoteAddress().equals(packet.getSocketAddress())) {
          throw new IllegalArgumentException("Packet address does not match connected address");
        }
      } else {
        // Address must not be null
        checkAddress(packet.getAddress());
        checkPort(packet.getPort());
      }

      Path path;
      if (channel.isConnected()) {
        path = channel.getConnectedPathOrThrow();
      } else {
        InetSocketAddress addr = (InetSocketAddress) packet.getSocketAddress();
        synchronized (pathCache) {
          path = pathCache.get(addr);
          if (path == null) {
            // We don't have a path.
            ByteBuffer buf =
                ByteBuffer.wrap(packet.getData(), packet.getOffset(), packet.getLength());
            channel.send(buf, addr);
            return;
          }
        }
      }
      ByteBuffer buf = ByteBuffer.wrap(packet.getData(), packet.getOffset(), packet.getLength());
      channel.send(buf, path);
    }
  }

  @Override
  public synchronized void receive(DatagramPacket packet) throws IOException {
    checkOpen();
    checkBlockingMode();

    // We synchronize on the packet because that is what the Java socket does.
    // It protects us from race conditions while accessing the packet.
    synchronized (packet) {
      ByteBuffer receiveBuffer =
          ByteBuffer.wrap(packet.getData(), packet.getOffset(), packet.getLength());
      ScionPathAddress responseAddress = channel.receive(receiveBuffer);
      if (responseAddress == null) {
        // timeout occurred
        throw new SocketTimeoutException();
      }
      Path path = responseAddress.getPath();
      // TODO this is not ideal, a client may not be connected. Use getService()==null?
      if (!channel.isConnected()) {
        synchronized (pathCache) {
          InetAddress ip = path.getRemoteAddress();
          // TODO this a bit of a security problem, an attacker can send packets from many different
          //   locations (paths) in order to have the cache overflow and forget useful paths.
          pathCache.put(new InetSocketAddress(ip, path.getRemotePort()), path);
        }
      }
      receiveBuffer.flip();
      packet.setLength(receiveBuffer.limit());
      packet.setAddress(path.getRemoteAddress());
      packet.setPort(path.getRemotePort());
    }
  }

  /**
   * Send a packet.
   *
   * @param packet the packet
   * @throws IllegalArgumentException if the packet has a path, the socket is connected, the
   *     packet's remote address does not match the connected address (ISD/AS + IP + port). The path
   *     itself is allowed to differ.
   * @throws IOException in case something goes wrong.
   * @see DatagramSocket#send(DatagramPacket)
   * @see ScionDatagramChannel#send(ByteBuffer, Path)
   */
  public void send(ScionDatagramPacket packet) throws IOException {
    checkOpen();
    checkBlockingMode();

    // Synchronize on packet because this is what the Java DatagramSocket does.
    synchronized (packet) {
      // TODO synchronize also on writeLock()!
      Path path;
      if (isConnected()) {
        if (packet.getSocketAddress() != null
            && !channel.getRemoteAddress().equals(packet.getSocketAddress())) {
          throw new IllegalArgumentException("Packet address does not match connected address");
        }
        path = channel.getConnectedPathOrThrow();
      } else {
        // Address must not be null
        checkPath(packet.getPath());
        path = packet.getPath();
      }

      ByteBuffer buf = ByteBuffer.wrap(packet.getData(), packet.getOffset(), packet.getLength());
      channel.send(buf, path);
    }
  }

  /**
   * Receive a packet.
   *
   * @param packet the packet
   * @throws IOException in case something went wrong
   * @see DatagramSocket#receive(DatagramPacket)
   * @see ScionDatagramChannel#receive(ByteBuffer)
   */
  public synchronized void receive(ScionDatagramPacket packet) throws IOException {
    checkOpen();
    checkBlockingMode();

    // We synchronize on the packet because that is what the Java socket does.
    // It protects us from race conditions while accessing the packet.
    synchronized (packet) {
      ByteBuffer receiveBuffer =
          ByteBuffer.wrap(packet.getData(), packet.getOffset(), packet.getLength());
      ScionPathAddress responseAddress = channel.receive(receiveBuffer);
      if (responseAddress == null) {
        // timeout occurred
        throw new SocketTimeoutException();
      }
      receiveBuffer.flip();
      packet.setLength(receiveBuffer.limit());
      packet.setPath(responseAddress.getPath());
    }
  }

  @Override
  public InetAddress getLocalAddress() {
    try {
      InetSocketAddress address = channel.getLocalAddress();
      if (address == null) {
        return null;
      }
      return address.getAddress();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public int getLocalPort() {
    try {
      return channel.getLocalAddress().getPort();
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  @Override
  public synchronized boolean getBroadcast() throws SocketException {
    checkOpen();
    try {
      return channel.getOption(StandardSocketOptions.SO_BROADCAST);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized void setBroadcast(boolean flag) throws SocketException {
    checkOpen();
    try {
      channel.setOption(StandardSocketOptions.SO_BROADCAST, flag);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized boolean getReuseAddress() throws SocketException {
    checkOpen();
    try {
      return channel.getOption(StandardSocketOptions.SO_REUSEADDR);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized void setReuseAddress(boolean flag) throws SocketException {
    checkOpen();
    try {
      channel.setOption(StandardSocketOptions.SO_REUSEADDR, flag);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized int getReceiveBufferSize() throws SocketException {
    checkOpen();
    try {
      return channel.getOption(StandardSocketOptions.SO_RCVBUF);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized void setReceiveBufferSize(int size) throws SocketException {
    checkOpen();
    try {
      channel.setOption(StandardSocketOptions.SO_RCVBUF, size);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized int getSendBufferSize() throws SocketException {
    checkOpen();
    try {
      return channel.getOption(StandardSocketOptions.SO_SNDBUF);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized void setSendBufferSize(int size) throws SocketException {
    checkOpen();
    try {
      channel.setOption(StandardSocketOptions.SO_SNDBUF, size);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized int getSoTimeout() throws SocketException {
    checkOpen();
    return channel.getTimeOut();
  }

  @Override
  public synchronized void setSoTimeout(int timeOut) throws SocketException {
    checkOpen();
    channel.setTimeOut(timeOut);
  }

  @SuppressWarnings("deprecation")
  @Override
  public synchronized int getTrafficClass() throws SocketException {
    checkOpen();
    try {
      return channel.getOption(ScionSocketOptions.SCION_TRAFFIC_CLASS);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @SuppressWarnings("deprecation")
  @Override
  public synchronized void setTrafficClass(int trafficClass) throws SocketException {
    checkOpen();
    try {
      channel.setOption(ScionSocketOptions.SCION_TRAFFIC_CLASS, trafficClass);
    } catch (IOException e) {
      throw new SocketException(e.getMessage());
    }
  }

  @Override
  public synchronized DatagramChannel getChannel() {
    throw new UnsupportedOperationException();
    // TODO return channel once we implement it properly
    // return channel;
  }

  public synchronized <T> ScionDatagramSocket setOption(SocketOption<T> name, T value)
      throws IOException {
    channel.setOption(name, value);
    return this;
  }

  public synchronized <T> T getOption(SocketOption<T> name) throws IOException {
    return channel.getOption(name);
  }

  public synchronized Set<SocketOption<?>> supportedOptions() {
    // see https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/net/DatagramSocket.html
    // for a list of supported options
    return supportedOptions;
  }

  /**
   * This method is currently not supported in SCION. It is public because some JDKs make this
   * method public.
   *
   * @param mcastaddr multicast address
   * @param netIf network interface
   * @throws IOException in case of IO error
   */
  public void joinGroup(SocketAddress mcastaddr, NetworkInterface netIf) {
    throw new UnsupportedOperationException();
  }

  /**
   * This method is currently not supported in SCION. It is public because some JDKs make this
   * method public.
   *
   * @param mcastaddr multicast address
   * @param netIf network interface
   * @throws IOException in case of IO error
   */
  public void leaveGroup(SocketAddress mcastaddr, NetworkInterface netIf) {
    throw new UnsupportedOperationException();
  }

  /**
   * Get the currently connected path. The connected path is set during {@link #connect(Path)} and
   * may be refreshed when expired.
   *
   * @return the current Path or `null` if not path is connected.
   * @see ScionDatagramChannel#getConnectionPath()
   */
  public Path getConnectionPath() {
    return channel.getConnectionPath();
  }

  /**
   * The DatagramSocket caches paths from received packets. These are used to send responses to
   * these packets. The method getCachedPath() looks up the path (if any) for the given address.
   * Note that the cache size is limited, see {@link #setPathCacheCapacity(int)}.
   *
   * @return the cached Path or `null` if not path is found.
   * @see #setPathCacheCapacity
   */
  public synchronized Path getCachedPath(InetSocketAddress address) {
    synchronized (pathCache) {
      return pathCache.get(address);
    }
  }

  /**
   * The DatagramSocket caches paths from received packets. These are used to send responses to
   * these packets. The method setPathCacheCapacity() sets the size of the path cache. The default
   * size is 100.
   *
   * @see #getCachedPath
   * @see #getPathCacheCapacity()
   */
  public synchronized void setPathCacheCapacity(int capacity) {
    synchronized (pathCache) {
      pathCache.setCapacity(capacity);
    }
  }

  /**
   * The DatagramSocket caches paths from received packets. These are used to send responses to
   * these packets. The method getPathCacheCapacity() gets the size of the path cache.
   *
   * @return the size of the path cache.
   * @see #setPathCacheCapacity
   */
  public synchronized int getPathCacheCapacity() {
    synchronized (pathCache) {
      return pathCache.getCapacity();
    }
  }

  /**
   * @return The associated DatagramChannel
   * @deprecated This method will be removed in a future version once {@link #getChannel()} is
   *     implemented.
   */
  @Deprecated
  public synchronized ScionDatagramChannel getScionChannel() {
    return channel;
  }

  /**
   * @return The currently associated ScionService for this socket. This usually returns 'null' for
   *     server side sockets because the service is only created for looking up SCION addresses and
   *     ISD/AS codes, which should not be necessary for a server.
   * @see ScionDatagramChannel#getService()
   */
  public synchronized ScionService getService() {
    return channel.getService();
  }

  /**
   * Get the path policy.
   *
   * @return the current path policy
   * @deprecated Please use getPathSelector().getPathPolicy() instead.
   */
  @Deprecated // TODO remove in 0.8.0
  public synchronized PathPolicy getPathPolicy() {
    return this.channel.getPathPolicy();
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
  public synchronized void setPathPolicy(PathPolicy pathPolicy) {
    this.channel.setPathPolicy(pathPolicy);
  }

  /**
   * Specify an source address override. See {@link
   * ScionDatagramChannel#setOverrideSourceAddress(InetSocketAddress)}.
   *
   * @param overrideSourceAddress Override address
   */
  public synchronized void setOverrideSourceAddress(InetSocketAddress overrideSourceAddress) {
    channel.setOverrideSourceAddress(overrideSourceAddress);
  }

  public PathSelector getPathSelector() {
    return channel.getPathSelector();
  }

  public PathSelectorFactory getPathSelectorFactory() {
    return channel.getPathSelectorFactory();
  }

  private static class DummyDatagramSocketImpl extends DatagramSocketImpl {

    @Override
    protected void create() {
      // empty
    }

    @Override
    protected void bind(int i, InetAddress inetAddress) {
      // empty
    }

    @Override
    protected void send(DatagramPacket datagramPacket) {
      // empty
    }

    @Override
    protected int peek(InetAddress inetAddress) {
      return 0;
    }

    @Override
    protected int peekData(DatagramPacket datagramPacket) {
      return 0;
    }

    @Override
    protected void receive(DatagramPacket datagramPacket) {
      // empty
    }

    @Override
    protected void setTTL(byte b) {
      // empty
    }

    @Override
    protected byte getTTL() {
      return 0;
    }

    @Override
    protected void setTimeToLive(int i) {
      // empty
    }

    @Override
    protected int getTimeToLive() {
      return 0;
    }

    @Override
    protected void join(InetAddress inetAddress) {
      // empty
    }

    @Override
    protected void leave(InetAddress inetAddress) {
      // empty
    }

    @Override
    protected void joinGroup(SocketAddress socketAddress, NetworkInterface networkInterface) {
      // empty
    }

    @Override
    protected void leaveGroup(SocketAddress socketAddress, NetworkInterface networkInterface) {
      // empty
    }

    @Override
    protected void close() {
      // empty
    }

    @Override
    public void setOption(int i, Object o) {
      // empty
    }

    @Override
    public Object getOption(int i) {
      return null;
    }
  }

  public static class Builder {
    private SocketAddress bindAddress;
    private ScionService service;
    private boolean nullService = false;
    private ScionUnderlay underlay;
    private PathSelector selector;
    private PathSelectorFactory factory;
    private DatagramChannel channel;

    public Builder bind(int port) {
      return bind(port, null);
    }

    public Builder bind(int port, InetAddress bindAddress) {
      return bind(new InetSocketAddress(bindAddress, port));
    }

    /**
     * @param bindAddress Bind the socket to this address. The default is "null", resulting in
     *     binding to 0.0.0.0.
     * @return This builder.
     */
    public Builder bind(SocketAddress bindAddress) {
      this.bindAddress = bindAddress;
      return this;
    }

    /**
     * @param channel A {@link DatagramChannel} to be used as argument for the internal {@link
     *     ScionDatagramChannel}. The default is the plain {@link DatagramChannel}.
     * @return This builder.
     */
    public Builder channel(DatagramChannel channel) {
      this.channel = channel;
      return this;
    }

    /**
     * @param selector {@link PathSelector} to be used. If this value is not set, the default {@link
     *     PathSelectorFactory} is used.
     * @return This builder.
     */
    public Builder pathSelectorForConnect(PathSelector selector) {
      this.selector = selector;
      return this;
    }

    /**
     * @param factory A {@link PathSelectorFactory} to be used for {@link #send(DatagramPacket)} if
     *     the socket is not connected and consequently the send() method needs to request paths
     *     from a PathSelector. As default, {@link org.scion.jpan.selectors.PathSelectorFixed} is
     *     used and Paths are not automatically refreshed.
     * @return This builder.
     */
    public Builder pathSelectorsForSend(PathSelectorFactory factory) {
      this.factory = factory;
      return this;
    }

    /**
     * @param service A {@link ScionService} to be used. The default is the {@link
     *     ScionService#defaultService()}. The service can be explicitly set ,to `null` if no
     *     ScionService should be used.
     * @return This builder.
     */
    public Builder service(ScionService service) {
      this.service = service;
      this.nullService = service == null;
      return this;
    }

    /**
     * @param underlay The underlay that the socket uses for its whole lifetime, see {@link
     *     ScionService#getUnderlays()}. The default is the default underlay of the service. The
     *     service of the socket is that of the underlay; setting a different service is an error.
     * @return This builder.
     */
    public Builder underlay(ScionUnderlay underlay) {
      this.underlay = underlay;
      return this;
    }

    public ScionDatagramSocket open() throws SocketException {
      SelectingDatagramChannel.Builder builder = SelectingDatagramChannel.newBuilder();
      builder.channel(channel);
      builder.underlay(underlay);
      builder.pathSelectorForConnect(selector);
      builder.pathSelectorsForSend(factory);
      if (nullService || service != null) {
        builder.service(service);
      }
      try {
        return new ScionDatagramSocket(bindAddress, builder.open());
      } catch (IOException e) {
        throw new SocketException(e.getMessage());
      }
    }
  }
}
