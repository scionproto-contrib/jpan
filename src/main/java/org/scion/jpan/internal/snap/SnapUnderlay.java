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
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.Arrays;
import org.scion.jpan.Path;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.Underlay;
import org.scion.jpan.internal.util.Config;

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
   * @return {@code null} if {@code service} does not have SNAP mode enabled -- callers should treat
   *     that as "use a plain UDP underlay instead."
   */
  public static SnapUnderlay tryCreate(SnapDataplaneDetails dp, DatagramChannel channel) {
    if (!Config.isUnderlaySnapAllowed()) {
      return null;
    }
    if (dp == null || dp.getSnapStaticX25519() == null) {
      if (Config.getUnderlayMode() == Config.UnderlayMode.SNAP) {
        throw new ScionRuntimeException(
            "SNAP mode requested but no SNAP dataplane/static key available");
      }
      // mode=auto: no SNAP dataplane was resolved (see
      // ScionService.initializeSnapDataPlaneIfEnabled) -- fall back to plain UDP instead of
      // failing channel construction.
      return null;
    }

    // SNAP requires an IPv4 channel: the dataplane is IPv4-only, but a platform-default
    // DatagramChannel#open() can come back IPv6/dual-stack depending on the JVM/platform (this
    // varies even across runs on the same machine). Since this channel becomes SnapUnderlay's real
    // transport, that mismatch would otherwise only surface as a slow handshake timeout.
    if (channel == null) {
      try {
        channel = DatagramChannel.open(StandardProtocolFamily.INET);
      } catch (IOException e) {
        throw new ScionRuntimeException("Could not create IPv4 socket for SNAP", e);
      }
    }

    return SnapUnderlay.create(
        channel, dp.getAddress(), Arrays.copyOf(dp.getSnapStaticX25519(), 32), dp.getIdentity());
  }

  /** Builds a SNAP tunnel from already-resolved SNAP dataplane configuration. */
  private static SnapUnderlay create(
      DatagramChannel channel,
      InetSocketAddress dataPlaneAddress,
      byte[] peerStaticKey,
      SnapIdentity identity) {
    SnapTunnel tunnel =
        SnapTunnel.builder(dataPlaneAddress, peerStaticKey)
            .underlay(channel)
            .identity(identity)
            .build();
    return new SnapUnderlay(tunnel);
  }

  /**
   * The real, OS-backed channel carrying encrypted SNAP traffic, e.g. for selector registration. It
   * stays non-blocking; blocking mode is emulated, see {@link #configureBlocking}.
   */
  @Override
  public DatagramChannel channel() {
    return tunnel.transportChannel();
  }

  @Override
  public int send(ByteBuffer buffer, Path path) throws IOException {
    // All packets go through the tunnel, regardless of the path's first hop.
    byte[] scionPacket = new byte[buffer.remaining()];
    buffer.get(scionPacket);
    return tunnel.sendPacket(scionPacket);
  }

  @Override
  public InetSocketAddress receive(ByteBuffer buffer) throws IOException {
    return tunnel.receivePacket(buffer);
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

  /** No NAT mapping: it would run STUN probes over the tunnel's socket. */
  @Override
  public void onBound() {}

  /**
   * Not necessary for SNAP, and binding may actually fail because SNAP needs some time to free up
   * previously used ports.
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
   * Ensures the handshake has completed and returns the SNAP-assigned source address.
   *
   * @throws IOException if the handshake failed or the tunnel has been closed, see {@link
   *     SnapTunnel#ensureUsableSession()}.
   */
  @Override
  public InetSocketAddress sourceAddress(Path path) throws IOException {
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
