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

package org.scion.jpan.internal;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.Selector;
import org.scion.jpan.Path;

/**
 * How a SCION channel sends and receives its underlay packets: directly over UDP to the border
 * routers, or through a SNAP tunnel. Each method covers one decision that differs between the two,
 * so that the channel itself does not need to distinguish them.
 */
public interface Underlay {

  /**
   * @return the real, OS-level channel, e.g. for binding and for registering with a selector. Never
   *     read from or write to it directly, use {@link #receive} and {@link #send}.
   */
  DatagramChannel channel();

  /**
   * Whether {@link #receive} has packets that it already read from {@link #channel()}. A selector
   * on the channel does not report them. A user of such a selector should therefore check this
   * before waiting, and register the selector with {@link #addWakeupSelector}.
   */
  default boolean hasPendingPackets() {
    return false;
  }

  /**
   * @param selector a selector that waits on {@link #channel()}; it is woken whenever a packet
   *     becomes pending, see {@link #hasPendingPackets()}.
   */
  default void addWakeupSelector(Selector selector) {}

  default void removeWakeupSelector(Selector selector) {}

  void configureBlocking(boolean block) throws IOException;

  boolean isBlocking();

  /**
   * Called after the channel has been bound (explicitly, or implicitly by connect(), send() or
   * receive()), and before receiving. Must be idempotent.
   *
   * @throws IOException e.g. if a SNAP tunnel cannot be established
   */
  void onBound() throws IOException;

  /**
   * @return whether the channel should be bound to a port of the local AS's dispatcher port range.
   */
  boolean usesPortRange();

  /**
   * @return the local IP address to report for a channel that is bound to the wildcard address, or
   *     {@code null} to keep the wildcard address.
   */
  InetAddress externalIp();

  /**
   * @return the source address to put into the SCION header of a packet sent on {@code path}.
   */
  InetSocketAddress sourceAddress(Path path) throws IOException;

  /**
   * @return the source address that is already known without any I/O, or {@code null}.
   */
  InetSocketAddress currentSourceAddress();

  /**
   * @param buffer a received packet
   * @param srcAddress the underlay address that the packet was received from
   * @return the first hop of the response path, or {@code null} if the packet must be dropped.
   */
  InetSocketAddress firstHopOfResponse(ByteBuffer buffer, InetSocketAddress srcAddress);

  /** Called for every received packet; any packet keeps a NAT mapping alive. */
  void onPacketReceived(InetSocketAddress srcAddress);

  /**
   * @return the underlay source address, or {@code null} if nothing is available (non-blocking).
   */
  InetSocketAddress receive(ByteBuffer buffer) throws IOException;

  int send(ByteBuffer buffer, Path path) throws IOException;

  /** Closes the underlay, including {@link #channel()}. */
  void close() throws IOException;
}
