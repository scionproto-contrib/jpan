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

package org.scion.jpan.internal.snap;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.Selector;
import org.scion.jpan.Path;
import org.scion.jpan.internal.Underlay;

/**
 * Encapsulates SNAP-tunnel transport for a channel: wraps a {@link SnapTunnel} and dispatches
 * send/receive/close through it instead of a plain UDP underlay.
 *
 * <p>A channel uses either this {@link Underlay} (SNAP mode) or a plain UDP one -- that is the only
 * thing a channel needs to know about SNAP; the handshake, encryption, and wire format all stay
 * behind {@link SnapTunnel}.
 */
public final class SnapUnderlay implements Underlay {
  private final SnapTunnel tunnel;

  private SnapUnderlay(SnapTunnel tunnel) {
    this.tunnel = tunnel;
  }

  /**
   * @param dp the service's SNAP data plane, see {@code ScionService.getSnapDataPlane()}. It is
   *     {@code null} if the service does not use SNAP; whether that is acceptable for the
   *     configured underlay mode has been checked when the service was created.
   * @param channel the channel for the tunnel, or {@code null} for a new IPv4 channel
   * @return {@code null} if {@code dp} is {@code null} -- callers should treat that as "use a plain
   *     UDP underlay instead."
   */
  public static SnapUnderlay tryCreate(SnapDataPlane dp, DatagramChannel channel) {
    if (dp == null) {
      return null;
    }
    SnapTunnel tunnel =
        SnapTunnel.builder(dp.getAddress(), dp.getSnapStaticX25519())
            .channel(channel)
            .identity(dp.getIdentity())
            .build();
    return new SnapUnderlay(tunnel);
  }

  /**
   * The real, OS-backed channel carrying encrypted SNAP traffic, e.g. for selector registration. It
   * stays non-blocking; blocking mode is emulated, see {@link #configureBlocking}. A selector on it
   * does not report queued packets, see {@link #hasPendingPackets()}.
   */
  @Override
  public DatagramChannel channel() {
    return tunnel.channel();
  }

  @Override
  public int send(ByteBuffer buffer, Path path) throws IOException {
    // All packets go through the tunnel, regardless of the path's first hop.
    return tunnel.sendPacket(buffer);
  }

  @Override
  public InetSocketAddress receive(ByteBuffer buffer) throws IOException {
    return tunnel.receivePacket(buffer);
  }

  @Override
  public boolean hasPendingPackets() {
    return tunnel.hasPendingPackets();
  }

  @Override
  public void addWakeupSelector(Selector selector) {
    tunnel.addWakeupSelector(selector);
  }

  @Override
  public void removeWakeupSelector(Selector selector) {
    tunnel.removeWakeupSelector(selector);
  }

  /**
   * @see SnapTunnel#configureBlocking(boolean)
   */
  @Override
  public void configureBlocking(boolean block) {
    tunnel.configureBlocking(block);
  }

  @Override
  public boolean isBlocking() {
    return tunnel.isBlocking();
  }

  /**
   * Performs the first handshake, so that bind() and connect() fail if the data plane cannot be
   * reached. No NAT mapping: it would run STUN probes over the tunnel's socket.
   */
  @Override
  public void onBound() throws IOException {
    tunnel.ensureUsableSession();
  }

  /**
   * Not necessary for SNAP, and binding may actually fail because SNAP needs some time to free up
   * previously used ports.
   *
   * <p>The data plane ties a local socket address to the static identity that first used it. All
   * channels of one {@code ScionService} share an identity, but a new service has a new one: if it
   * binds a fixed local port that a previous service used, the data plane does not answer its
   * handshakes until the tunnel of the old identity expires, which takes several minutes. Use a new
   * (e.g. ephemeral) port, or keep the service.
   */
  @Override
  public boolean usesPortRange() {
    return false;
  }

  @Override
  public InetAddress externalIp() {
    return null;
  }

  /**
   * Returns the SNAP-assigned source address; performs the first handshake if necessary.
   *
   * @throws IOException if the handshake failed or the tunnel has been closed, see {@link
   *     SnapTunnel#ensureUsableSession()}.
   */
  @Override
  public InetSocketAddress sourceAddress(Path path) throws IOException {
    // The address never changes once assigned (a re-handshake that changes it closes the tunnel),
    // and send() checks the session anyway.
    InetSocketAddress address = tunnel.localTunnelAddress();
    if (address != null) {
      return address;
    }
    tunnel.ensureUsableSession();
    return tunnel.localTunnelAddress();
  }

  /**
   * @return the SNAP assigned source address or 'null' if the SNAP connection has not been
   *     established
   */
  @Override
  public InetSocketAddress currentSourceAddress() {
    return tunnel.localTunnelAddress();
  }

  /**
   * All packets go through the SNAP tunnel; the client does not know (and does not need) the local
   * border routers. The first hop of a response path is ignored when sending.
   */
  @Override
  public InetSocketAddress firstHopOfResponse(ByteBuffer buffer, InetSocketAddress srcAddress) {
    return srcAddress;
  }

  @Override
  public void onPacketReceived(InetSocketAddress srcAddress) {}

  /** Closes the tunnel, including its channel. */
  @Override
  public void close() {
    tunnel.close();
  }
}
