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
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.DatagramChannel;
import java.nio.channels.NotYetConnectedException;
import org.scion.jpan.internal.header.HeaderConstants;
import org.scion.jpan.internal.header.ScionHeaderParser;
import org.scion.jpan.internal.util.ByteUtil;
import org.scion.jpan.internal.util.SimpleCache;
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.selectors.PathSelectorWithRefresh;

public class ScionDatagramChannel extends AbstractScionChannel<ScionDatagramChannel>
    implements ByteChannel, Closeable {

  // Store one path per (non-Scion-)destination address
  // We do not use a WeakHashMap here.
  // One reason is that if PathSelectors get GC'd their timer tasks may not get cleaned up.
  // Timer tasks should disappear over time when they get executed.
  // Also, if entries are removed due to GC pressure, recreating them may actually add to the
  // pressure because restoring an entry causes additional objects to be created.
  //
  // Overall, a predictable SimpleCache seems better.
  private final SimpleCache<InetSocketAddress, PathSelector> resolvedDestinations =
      new SimpleCache<>(100, true);

  /**
   * @param service the service, or {@code null}
   * @param channel the channel to use, or {@code null} for a new one. If the service has a SNAP
   *     data plane, the channel carries the SNAP tunnel.
   * @param connectSelector the path selector for {@link #connect(SocketAddress)}
   * @param factory the path selector factory for {@link #send(ByteBuffer, SocketAddress)}
   */
  protected ScionDatagramChannel(
      ScionService service,
      java.nio.channels.DatagramChannel channel,
      PathSelector connectSelector,
      PathSelectorFactory factory)
      throws IOException {
    super(service, channel, connectSelector, factory);
  }

  /**
   * Creates a channel with the default ScionService.
   *
   * @return new channel
   * @throws IOException in case of an error
   */
  public static ScionDatagramChannel open() throws IOException {
    return open(Scion.defaultService());
  }

  /**
   * Creates a channel with a specific ScionService instance. The instance can be 'null'.
   *
   * <p>Use of 'null' is not recommended but can be used for server side channels if no topology
   * file is available. The ScionService is required to look up and refresh paths. It is also
   * required to determine addresses and ports of border routers.
   *
   * <p>A server side channel (a channel that only responds to packets by reversing their path) may
   * work without a service. However, having a service allows the server to look up the correct
   * border router port for the first hop. If no service is available, the port is determined from
   * the incoming IP header, assuming that the border router sends and receives on the same IP/port.
   * Unfortunately, this is not guaranteed to be the case, so using a service to look up the correct
   * port is recommended.
   *
   * @param service ScionService.
   * @return new channel
   * @throws IOException if an error occurs
   */
  public static ScionDatagramChannel open(ScionService service) throws IOException {
    return open(service, null);
  }

  public static ScionDatagramChannel open(
      ScionService service, java.nio.channels.DatagramChannel channel) throws IOException {
    return new Builder().service(service).channel(channel).open();
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  // TODO we return `void` here. If we implement SelectableChannel
  //  this can be changed to return SelectableChannel.
  @Override
  public void configureBlocking(boolean block) throws IOException {
    super.configureBlocking(block);
  }

  public ScionPathAddress receive(ByteBuffer userBuffer) throws IOException {
    readLock().lock();
    try {
      ByteBuffer buffer = getBufferReceive(userBuffer.capacity());
      ResponsePath receivePath = receiveFromChannel(buffer, HeaderConstants.HdrTypes.UDP.code());
      if (receivePath == null) {
        return null; // non-blocking, nothing available
      }
      ScionHeaderParser.extractUserPayload(buffer, userBuffer);
      buffer.clear();
      return receivePath.getRemoteSocketAddress();
    } finally {
      readLock().unlock();
    }
  }

  /**
   * Attempts to send the content of the buffer to the destination Address.
   *
   * <p>If the `destination` is of type {@link InetSocketAddress}, a path lookup is performed.<br>
   * Otherwise, if the `destination` is of type {@link ScionPathAddress}, the contained path is used
   * directly. Path expiration is *not* checked.
   *
   * @param srcBuffer Data to send
   * @param destination Destination address. If this is not a ScionSocketAddress, this should
   *     contain a host name known to the DNS so that the ISD/AS information can be retrieved.
   * @return The number of bytes sent, see {@link java.nio.channels.DatagramChannel#send(ByteBuffer,
   *     SocketAddress)}.
   * @throws IOException if an error occurs, e.g. if the destinationAddress is an IP address that
   *     cannot be resolved to an ISD/AS.
   * @see java.nio.channels.DatagramChannel#send(ByteBuffer, SocketAddress)
   */
  public int send(ByteBuffer srcBuffer, SocketAddress destination) throws IOException {
    if (!(destination instanceof InetSocketAddress)) {
      throw new IllegalArgumentException("Address must be of type InetSocketAddress.");
    }
    if (destination instanceof ScionPathAddress) {
      return sendInternal(srcBuffer, ((ScionPathAddress) destination).getPath());
    }

    InetSocketAddress dst = (InetSocketAddress) destination;
    if (getService() == null) {
      throw new ScionRuntimeException("ScionService required to resolve address: " + dst);
    }
    Path path;
    synchronized (stateLock()) {
      PathSelector pathSelector = resolvedDestinations.get(dst);
      if (pathSelector == null) {
        pathSelector = createPathSelector(dst);
        resolvedDestinations.put(dst, pathSelector);
      }
      path = pathSelector.getPath();
      if (path == null) {
        throw new IOException("No paths found for remote address " + destination);
      }
    }
    return sendInternal(srcBuffer, path);
  }

  /**
   * Attempts to send the content of the buffer to the destinationAddress.
   *
   * @param srcBuffer Data to send
   * @param path Path to destination. Expiration is *not* verified.
   * @return The number of bytes sent, see {@link java.nio.channels.DatagramChannel#send(ByteBuffer,
   *     SocketAddress)}.
   * @throws IOException if an error occurs, e.g. if the destinationAddress is an IP address that
   *     cannot be resolved to an ISD/AS.
   * @see java.nio.channels.DatagramChannel#send(ByteBuffer, SocketAddress)
   */
  public int send(ByteBuffer srcBuffer, Path path) throws IOException {
    return sendInternal(srcBuffer, path);
  }

  private int sendInternal(ByteBuffer srcBuffer, Path path) throws IOException {
    writeLock().lock();
    try {
      ByteBuffer buffer = getBufferSend(srcBuffer.remaining());
      checkPathAndBuildHeaderUDP(buffer, path, srcBuffer.remaining());
      int headerSize = buffer.position();
      int srcPosition = srcBuffer.position();
      try {
        buffer.put(srcBuffer);
      } catch (BufferOverflowException e) {
        throw new IOException("Packet is larger than max send buffer size.");
      }
      buffer.flip();
      int size = sendRaw(buffer, path);
      if (size == 0) {
        // Non-blocking and the socket's send buffer is full: nothing was sent. Like
        // DatagramChannel.send(), leave the source buffer unchanged.
        srcBuffer.position(srcPosition);
        return 0;
      }
      return size - headerSize;
    } finally {
      writeLock().unlock();
    }
  }

  /**
   * Read data from the connected stream.
   *
   * @param dst The ByteBuffer that should contain data from the stream.
   * @return The number of bytes that were read into the buffer or -1 if end of stream was reached.
   * @throws NotYetConnectedException If the channel is not connected.
   * @throws java.nio.channels.ClosedChannelException If the channel is closed, e.g. by calling
   *     interrupt during read().
   * @throws IOException If some IOError occurs.
   * @see java.nio.channels.DatagramChannel#read(ByteBuffer)
   * @see ByteChannel#read(ByteBuffer)
   */
  @Override
  public int read(ByteBuffer dst) throws IOException {
    checkOpen();
    checkConnected(true);

    int oldPos = dst.position();
    receive(dst);
    return dst.position() - oldPos;
  }

  /**
   * Write the content of a ByteBuffer to a connection. This method uses the path that was provided
   * or looked up during `connect()`. The path will automatically be refreshed when expired.
   *
   * @param src The data to send
   * @return The number of bytes written.
   * @throws NotYetConnectedException If the channel is not connected.
   * @throws java.nio.channels.ClosedChannelException If the channel is closed.
   * @throws IOException If some IOError occurs.
   * @see java.nio.channels.DatagramChannel#write(ByteBuffer[])
   */
  @Override
  public int write(ByteBuffer src) throws IOException {
    writeLock().lock();
    try {
      checkOpen();
      checkConnected(true);
      Path path = getConnectedPathOrThrow();

      ByteBuffer buffer = getBufferSend(src.remaining());
      int len = src.remaining();
      int srcPosition = src.position();
      checkPathAndBuildHeaderUDP(buffer, path, len);
      buffer.put(src);
      buffer.flip();

      int sent = sendRaw(buffer, path);
      if (sent == 0) {
        // Non-blocking and the socket's send buffer is full: nothing was sent. Like
        // DatagramChannel.write(), leave the source buffer unchanged.
        src.position(srcPosition);
        return 0;
      }
      if (sent < buffer.limit() || buffer.remaining() > 0) {
        throw new ScionException("Failed to send all data.");
      }
      return len - buffer.remaining();
    } catch (BufferOverflowException e) {
      throw new IOException("Source buffer larger than MTU", e);
    } finally {
      writeLock().unlock();
    }
  }

  /**
   * @param path path
   * @param payloadLength payload length
   * @throws IOException in case of IOException.
   */
  private void checkPathAndBuildHeaderUDP(ByteBuffer buffer, Path path, int payloadLength)
      throws IOException {
    synchronized (super.stateLock()) {
      // + 8 for UDP overlay header length
      ByteUtil.MutInt srcPort = new ByteUtil.MutInt(-1);
      buildHeader(buffer, path, payloadLength + 8, HeaderConstants.HdrTypes.UDP.code(), srcPort);
      int dstPort = path.getRemotePort();
      ScionHeaderParser.writeUdpOverlayHeader(buffer, payloadLength, srcPort.get(), dstPort);
    }
  }

  /**
   * The channel maintains mappings from input address to output paths. Input addresses are given as
   * input to {@link #send(ByteBuffer, SocketAddress)}. The channel tries to resolve the address via
   * DNS TXT record to a SCION enabled address and stores the result in the mapping for future use.
   *
   * @param address A destination address
   * @return The mapped path or the path itself if no mapping is available.
   */
  public Path getMappedPath(InetSocketAddress address) {
    synchronized (stateLock()) {
      PathSelector pp = resolvedDestinations.get(address);
      return pp == null ? null : pp.getPath();
    }
  }

  @Override
  public void close() throws IOException {
    super.close();
    resolvedDestinations.forEach((k, pathSelector) -> pathSelector.close());
  }

  public static class Builder {
    protected ScionService service;
    protected boolean nullService = false;
    protected PathSelector selector;
    protected PathSelectorFactory factory;
    protected DatagramChannel channel;

    /**
     * @param channel A {@link DatagramChannel} to be used. The default is the plain {@link
     *     DatagramChannel}.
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
     * @param factory A {@link PathSelectorFactory} to be used for {@link #send(ByteBuffer,
     *     SocketAddress)} if the SocketAddress argument is not a ScionSockerAddress and
     *     consequently the send() method needs to request paths from a PathSelector. As default,
     *     {@link org.scion.jpan.selectors.PathSelectorFixed} is used and Paths are not
     *     automatically refreshed.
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

    public ScionDatagramChannel open() throws IOException {
      // Use defaultService() unless it was set explicitly to null.
      if (!nullService && service == null) {
        service = ScionService.defaultService();
      }

      if (selector == null && service != null) {
        selector = PathSelectorWithRefresh.create(service, PathPolicy.DEFAULT);
      }

      if (factory == null && service != null) {
        factory = PathSelectorWithRefresh.Factory.create(PathPolicy.DEFAULT);
      }

      return new ScionDatagramChannel(service, channel, selector, factory);
    }
  }
}
