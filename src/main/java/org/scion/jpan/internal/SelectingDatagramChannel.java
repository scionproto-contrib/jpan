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

package org.scion.jpan.internal;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import org.scion.jpan.*;
import org.scion.jpan.internal.header.HeaderConstants;
import org.scion.jpan.internal.header.ScionHeaderParser;
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.selectors.PathSelectorNull;
import org.scion.jpan.selectors.PathSelectorWithRefresh;

/**
 * DatagramChannel with support for timeout.
 *
 * <p>The class is non-public for now. It may be removed (or not) once we implement Selectors.
 */
public class SelectingDatagramChannel extends ScionDatagramChannel {
  private final Selector selector;
  private int timeoutMs = 0;

  public static Builder newBuilder() {
    return new Builder();
  }

  public SelectingDatagramChannel(
      ScionUnderlay underlay,
      DatagramChannel channel,
      PathSelector connectSelector,
      PathSelectorFactory factory)
      throws IOException {
    super(underlay, channel, connectSelector, factory);

    // selector
    this.selector = super.channel().provider().openSelector();
    registerReadSelector(selector);
  }

  public void setTimeOut(int timeoutMilliseconds) {
    this.timeoutMs = timeoutMilliseconds;
  }

  public int getTimeOut() {
    return this.timeoutMs;
  }

  private ResponsePath receiveFromTimeoutChannel(
      ByteBuffer buffer, HeaderConstants.HdrTypes expectedHdrType) throws IOException {
    // timeoutMs == 0 means no timeout, like Selector.select(0).
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (true) {
      buffer.clear();
      // Packets that the underlay has already read (SNAP: during a handshake) are not reported by
      // the selector, so check for them first.
      if (!hasPendingUnderlayPackets()) {
        long waitMs = 0;
        if (timeoutMs > 0) {
          waitMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
          if (waitMs <= 0) {
            return null;
          }
        }
        if (!selector.isOpen()) {
          return null; // closed
        }
        selector.select(waitMs);
        if (!removeReadableKey() && !hasPendingUnderlayPackets()) {
          // Timeout, or woken without a packet: check the deadline.
          continue;
        }
      }
      // Goes through the SNAP-aware wrapper (decrypts if this channel routes through a SNAP
      // tunnel) rather than reading the channel directly, which would otherwise deliver raw,
      // still-encrypted SNAP wire bytes instead of the plaintext SCION packet. Non-blocking:
      // null if the datagram was not a data packet (e.g. a SNAP keepalive).
      InetSocketAddress srcAddress = receiveUnderlay(buffer);
      if (srcAddress == null) {
        continue;
      }
      buffer.flip();
      if (validate(buffer)) {
        HeaderConstants.HdrTypes hdrType = ScionHeaderParser.extractNextHeader(buffer);
        // From here on we use linear reading using the buffer's position() mechanism
        buffer.position(ScionHeaderParser.extractHeaderLength(buffer));
        // Check for extension headers.
        // This should be mostly unnecessary, however we sometimes saw SCMP error headers
        // wrapped
        // in extensions headers.
        hdrType = receiveExtensionHeader(buffer, hdrType);

        InetSocketAddress firstHopAddress = getFirstHopAddress(buffer, srcAddress);
        ResponsePath path =
            ScionHeaderParser.extractResponsePath(buffer, firstHopAddress, getUnderlay());
        if (hdrType == expectedHdrType) {
          return path;
        }
        receiveScmp(buffer, path);
      }
    }
  }

  /** Clears the selected keys; returns whether one of them was readable. */
  private boolean removeReadableKey() {
    boolean readable = false;
    Iterator<SelectionKey> iter = selector.selectedKeys().iterator();
    while (iter.hasNext()) {
      SelectionKey key = iter.next();
      iter.remove();
      readable |= key.isValid() && key.isReadable();
    }
    return readable;
  }

  @Override
  public ScionPathAddress receive(ByteBuffer userBuffer) throws IOException {
    readLock().lock();
    try {
      ByteBuffer buffer = getBufferReceive(userBuffer.capacity());
      ResponsePath receivePath = receiveFromTimeoutChannel(buffer, HeaderConstants.HdrTypes.UDP);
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

  @Override
  public void close() throws IOException {
    unregisterReadSelector(selector);
    selector.close();
    super.close();
  }

  public static class Builder extends ScionDatagramChannel.Builder {
    @Override
    public SelectingDatagramChannel open() throws IOException {
      ScionUnderlay effectiveUnderlay = resolveUnderlay();
      boolean hasService = effectiveUnderlay != null;

      PathSelector effectiveSelector = selector;
      if (effectiveSelector == null) {
        effectiveSelector =
            hasService
                ? PathSelectorWithRefresh.create(effectiveUnderlay, PathPolicy.DEFAULT)
                : PathSelectorNull.instance();
      }

      PathSelectorFactory effectiveFactory = factory;
      if (effectiveFactory == null) {
        effectiveFactory =
            hasService
                ? PathSelectorWithRefresh.Factory.create(PathPolicy.DEFAULT)
                : PathSelectorNull.Factory.instance();
      }

      return new SelectingDatagramChannel(
          effectiveUnderlay, channel, effectiveSelector, effectiveFactory);
    }
  }
}
