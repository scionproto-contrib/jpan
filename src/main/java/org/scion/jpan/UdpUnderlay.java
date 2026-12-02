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
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.concurrent.atomic.AtomicReference;
import org.scion.jpan.internal.NatMapping;
import org.scion.jpan.internal.Underlay;
import org.scion.jpan.internal.header.PathRawParserLight;
import org.scion.jpan.internal.header.ScionHeaderParser;

/**
 * Sends and receives underlay packets directly over UDP, to and from the border routers of the
 * local AS. Uses a {@link NatMapping} to find the source address when the host is behind a NAT.
 */
final class UdpUnderlay implements Underlay {

  private final ScionService service;
  private final DatagramChannel channel;
  // Created lazily.
  private final AtomicReference<NatMapping> natMapping = new AtomicReference<>();

  /**
   * @param service the service, or {@code null}
   * @param channel the channel, or {@code null} for a new one
   */
  UdpUnderlay(ScionService service, DatagramChannel channel) throws IOException {
    this.service = service;
    this.channel = channel != null ? channel : DatagramChannel.open();
  }

  @Override
  public DatagramChannel channel() {
    return channel;
  }

  @Override
  public void configureBlocking(boolean block) throws IOException {
    channel.configureBlocking(block);
  }

  @Override
  public boolean isBlocking() {
    return channel.isBlocking();
  }

  @Override
  public void onBound() {
    if (service != null) {
      getNatMapping();
    }
  }

  private NatMapping getNatMapping() {
    NatMapping mapping = natMapping.get();
    if (mapping != null) {
      return mapping;
    }
    if (service == null) {
      throw new IllegalStateException("This operation requires a ScionService.");
    }
    synchronized (natMapping) {
      if (natMapping.get() == null) {
        natMapping.set(service.getNatMapping(channel));
      }
    }
    return natMapping.get();
  }

  @Override
  public boolean usesPortRange() {
    return true;
  }

  @Override
  public InetAddress externalIp() {
    return getNatMapping().getExternalIP();
  }

  @Override
  public InetSocketAddress sourceAddress(Path path) {
    return getNatMapping().getMappedAddress(path);
  }

  @Override
  public InetSocketAddress currentSourceAddress() {
    return null;
  }

  @Override
  public InetSocketAddress firstHopOfResponse(ByteBuffer buffer, InetSocketAddress srcAddress) {
    if (service != null) {
      int pathPos = ScionHeaderParser.extractPathHeaderPosition(buffer);
      // If we have a path we need to use it to get the return address.
      // If we don't have a path (local AS) we need to use the underlay IP address.
      if (pathPos > 0) {
        int interfaceId = PathRawParserLight.extractLastInterfaceID(buffer, pathPos);
        return service.getBorderRouterAddress(interfaceId);
      }
    }
    // With path length == 0 or without ScionService we just use the IP source address.
    return srcAddress;
  }

  @Override
  public void onPacketReceived(InetSocketAddress srcAddress) {
    NatMapping mapping = natMapping.get();
    if (mapping != null) {
      mapping.touch(srcAddress);
    }
  }

  @Override
  public InetSocketAddress receive(ByteBuffer buffer) throws IOException {
    return (InetSocketAddress) channel.receive(buffer);
  }

  @Override
  public int send(ByteBuffer buffer, Path path) throws IOException {
    InetSocketAddress remoteHost = path.getFirstHopAddress();
    if (service != null && path.getRawPath().length == 0) {
      // For intra-AS traffic we need to send packets directly to the originating underlay address.
      // This is necessary to handle NAT.
      // Unfortunately this does not work if:
      // - We received the original packet via SHIM
      // - we don't have a ScionService
      // The first-hop address may ba a SHIM, so we need to send directly to the remote address.
      remoteHost = path.getRemoteSocketAddress();

      // For intra-AS traffic we also need to respect the port range and use 30041 when applicable
      // (the remote host may be running a dispatcher).
      remoteHost = service.getLocalPortRange().mapToLocalPort(remoteHost);
    }
    return channel.send(buffer, remoteHost);
  }

  @Override
  public void close() throws IOException {
    NatMapping mapping = natMapping.get();
    if (mapping != null) {
      mapping.close();
    }
    channel.disconnect();
    channel.close();
  }
}
