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

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketOption;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.scion.jpan.internal.*;
import org.scion.jpan.internal.header.HeaderConstants;
import org.scion.jpan.internal.header.ScionHeaderParser;
import org.scion.jpan.internal.header.ScmpParser;
import org.scion.jpan.internal.util.ByteUtil;
import org.scion.jpan.internal.util.IPHelper;
import org.scion.jpan.selectors.PathSelectorNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ScmpResponder implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(ScmpResponder.class);
  private final InternalChannel channel;

  private ScmpResponder(ScionUnderlay underlay, int port, DatagramChannel channel, Shim shim) {
    try {
      this.channel = new InternalChannel(underlay, port, channel, shim);
    } catch (IOException e) {
      throw new ScionRuntimeException(e);
    }
  }

  public static Builder newBuilder() {
    return new Builder();
  }

  @Override
  public void close() throws IOException {
    channel.close();
  }

  public Consumer<Scmp.ErrorMessage> setScmpErrorListener(Consumer<Scmp.ErrorMessage> listener) {
    return channel.setScmpErrorListener(listener);
  }

  /**
   * Install a listener for echo messages. The listener is called for every incoming echo request
   * message. A response will be sent iff the listener returns 'true'. That means that any time
   * spent in the listener counts towards the RTT of the echo request.
   *
   * <p>The listener will only be called for messages received during `setUpScmpEchoResponder()`.
   *
   * @param listener THe listener function
   * @return Any previously installed listener or 'null' if none was installed.
   */
  public Predicate<Scmp.EchoMessage> setScmpEchoListener(Predicate<Scmp.EchoMessage> listener) {
    return channel.setScmpEchoListener(listener);
  }

  public <T> void setOption(SocketOption<T> option, T t) throws IOException {
    channel.setOption(option, t);
  }

  /**
   * Install an SCMP echo responder. This method blocks until interrupted. While blocking, it will
   * answer all valid SCMP echo requests.
   *
   * <p>SCMP requests can be monitored and intercepted through a listener, see {@link
   * #setScmpEchoListener(Predicate)}.
   *
   * <p>This method blocks until {@link #close()} is called.
   *
   * @throws IOException If an IO exception occurs.
   */
  public void start() throws IOException {
    this.channel.start();
    this.channel.sendEchoResponses();
  }

  private static class InternalChannel extends AbstractScionChannel<InternalChannel> {
    private final Selector selector;
    private Predicate<Scmp.EchoMessage> echoListener;
    private final int port;
    // The SHIM has a built-in SCMP responder:
    private final Shim shim;
    private final Set<InetAddress> broadcastAddresses;

    /**
     * @param underlay a UDP underlay, or {@code null} for a channel without ScionService
     */
    protected InternalChannel(ScionUnderlay underlay, int port, DatagramChannel channel, Shim shim)
        throws IOException {
      // We provide the no-op PathSelector. SCMP channels are never connected, so the
      // PathSelector will never be used.
      // The responder always uses plain UDP (it reads the channel directly), also if the
      // service's default underlay is SNAP.
      super(underlay, channel, PathSelectorNull.instance(), PathSelectorNull.Factory.instance());
      this.shim = shim;
      this.port = port;
      try {
        this.selector = channel.provider().openSelector();
      } catch (IOException e) {
        throw new ScionRuntimeException(e);
      }
      broadcastAddresses = IPHelper.getBroadcastAddresses();
    }

    void start() throws IOException {
      // selector
      super.channel().configureBlocking(false);
      super.channel().register(selector, SelectionKey.OP_READ);

      // listen on ANY interface: 0.0.0.0 / [::]
      super.bind(new InetSocketAddress(port));
    }

    private ResponsePath receiveLoop(ByteBuffer buffer) throws IOException {
      while (selector.select() > 0) {
        Iterator<SelectionKey> iter = selector.selectedKeys().iterator();
        if (iter.hasNext()) {
          SelectionKey key = iter.next();
          iter.remove();
          if (key.isReadable()) {
            DatagramChannel incoming = (DatagramChannel) key.channel();
            buffer.clear();
            InetSocketAddress srcAddress = (InetSocketAddress) incoming.receive(buffer);
            buffer.flip();
            if (validate(buffer)) {
              try {
                HeaderConstants.HdrTypes hdrType = ScionHeaderParser.extractNextHeader(buffer);
                // From here on we use linear reading using the buffer's position() mechanism
                buffer.position(ScionHeaderParser.extractHeaderLength(buffer));
                // Check for extension headers.
                // This should be mostly unnecessary, however we sometimes saw SCMP error headers
                // wrapped in extensions headers.
                hdrType = receiveExtensionHeader(buffer, hdrType);

                if (hdrType == HeaderConstants.HdrTypes.SCMP) {
                  return ScionHeaderParser.extractResponsePath(buffer, srcAddress, getUnderlay());
                }
              } catch (RuntimeException e) {
                // Never let a malformed packet stop the responder (and with it the SHIM).
                log.debug("Dropping malformed packet from {}: {}", srcAddress, e.toString());
                continue;
              }
              if (shim != null) {
                shim.forward(buffer, super.channel());
              }
            }
          }
        }
      }
      return null;
    }

    void sendEchoResponses() throws IOException {
      readLock().lock();
      writeLock().lock();
      try {
        if (shim != null) {
          shim.signalReadiness();
        }
        sendEchoResponsesLoop();
      } finally {
        writeLock().unlock();
        readLock().unlock();
      }
    }

    void sendEchoResponsesLoop() throws IOException {
      while (true) {
        ByteBuffer buffer = getBufferReceive(DEFAULT_BUFFER_SIZE);
        ResponsePath path = receiveLoop(buffer);
        if (path == null) {
          return; // interrupted
        }
        if (path.getRawPath().length == 0 && broadcastAddresses.contains(path.getRemoteAddress())) {
          // Do not send to broadcast addresses.
          // This can happen when an AS-local attacker sends us a packet with a SCOIN origin address
          // that is a broadcast address.
          // We only check this if path==[], otherwise we cannot tell whether this is a broadcast
          // because we don't know the network mask of the remote AS. Instead, the remote BR
          // should filter out DST addresses that are broadcast addresses.
          continue;
        }

        Scmp.Type type = ScmpParser.extractType(buffer);
        log.info("Received SCMP message {} from {}", type, path.getRemoteAddress());
        if (type == Scmp.Type.INFO_128) {
          Scmp.EchoMessage msg = (Scmp.EchoMessage) ScmpParser.consume(buffer, path);
          if (checkEchoListener(msg)) {
            // EchoHeader = 8 + data
            int len = 8 + msg.getData().length;
            ByteUtil.MutInt srcPort = new ByteUtil.MutInt(-1);
            buildHeader(buffer, msg.getPath(), len, HeaderConstants.HdrTypes.SCMP.code(), srcPort);
            ScmpParser.buildScmpPing(
                buffer,
                Scmp.Type.INFO_129,
                msg.getIdentifier(),
                msg.getSequenceNumber(),
                msg.getData());
            buffer.flip();
            msg.setSizeSent(buffer.remaining());
            sendRaw(buffer, path);
            log.info("Responded to SCMP {} from {}", type, path.getRemoteAddress());
          }
        } else {
          if (shim != null) {
            shim.forward(buffer, super.channel());
          } else {
            log.info("Dropped SCMP message with type {} from {}", type, path.getRemoteAddress());
          }
        }
      }
    }

    protected boolean checkEchoListener(Scmp.EchoMessage scmpMsg) {
      synchronized (this) {
        if (echoListener != null && scmpMsg.getTypeCode() == Scmp.TypeCode.TYPE_128) {
          return echoListener.test(scmpMsg);
        }
      }
      return true;
    }

    public Predicate<Scmp.EchoMessage> setScmpEchoListener(Predicate<Scmp.EchoMessage> listener) {
      synchronized (this) {
        Predicate<Scmp.EchoMessage> old = echoListener;
        echoListener = listener;
        return old;
      }
    }

    @Override
    public void close() throws IOException {
      selector.close();
      super.close();
    }
  }

  public InetSocketAddress getLocalAddress() throws IOException {
    return channel.getLocalAddress();
  }

  public static class Builder {
    private ScionService service;
    private ScionUnderlay underlay;
    private boolean serviceIsSet = false;
    private int port = Constants.SCMP_PORT;
    private DatagramChannel channel;
    private Shim shim;

    public Builder setLocalPort(int localPort) {
      this.port = localPort;
      return this;
    }

    /**
     * @param service The service to use, or {@code null} for none. The responder uses the UDP
     *     underlay of the service; {@link #build()} throws {@link IllegalArgumentException} if a
     *     non-null service has no UDP underlay.
     * @return This builder.
     */
    public Builder setService(ScionService service) {
      this.service = service;
      this.serviceIsSet = true;
      return this;
    }

    public Builder setDatagramChannel(java.nio.channels.DatagramChannel channel) {
      this.channel = channel;
      return this;
    }

    /**
     * @param underlay The underlay to use; it must be a UDP underlay, the responder does not
     *     support SNAP. The default is the UDP underlay of the service, if there is one. The
     *     service is that of the underlay; setting a different service is an error.
     * @return This builder.
     */
    public Builder setUnderlay(ScionUnderlay underlay) {
      if (underlay != null && underlay.getType() != ScionUnderlay.Type.UDP) {
        throw new IllegalArgumentException("The SCMP responder only supports a UDP underlay");
      }
      this.underlay = underlay;
      return this;
    }

    public ScmpResponder build() {
      ScionUnderlay underlay2 = underlay;
      if (underlay2 != null) {
        if (serviceIsSet && service != underlay2.getService()) {
          throw new IllegalArgumentException("The underlay belongs to a different ScionService");
        }
      } else {
        ScionService service2 = serviceIsSet ? service : ScionService.defaultService();
        if (service2 != null) {
          underlay2 =
              service2.getUnderlays().stream()
                  .filter(u -> u.getType() == ScionUnderlay.Type.UDP)
                  .findFirst()
                  .orElse(null);
          if (underlay2 == null) {
            if (serviceIsSet) {
              throw new IllegalArgumentException(
                  "The SCMP responder requires a UDP underlay, but the service has none");
            }
            // Without a UDP underlay, the responder works like a channel without ScionService.
            log.warn(
                "The default ScionService has no UDP underlay; the SCMP responder runs without"
                    + " ScionService.");
          }
        }
      }
      try {
        channel = channel == null ? DatagramChannel.open() : channel;
      } catch (IOException e) {
        throw new ScionRuntimeException(e);
      }
      return new ScmpResponder(underlay2, port, channel, shim);
    }

    public Builder setShim(Shim shim) {
      this.shim = shim;
      return this;
    }
  }
}
