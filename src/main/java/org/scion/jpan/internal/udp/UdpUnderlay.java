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

package org.scion.jpan.internal.udp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.scion.jpan.Path;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.Underlay;
import org.scion.jpan.internal.bootstrap.LocalAS;
import org.scion.jpan.internal.header.PathRawParserLight;
import org.scion.jpan.internal.header.ScionHeaderParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends and receives underlay packets directly over UDP, to and from the border routers of the
 * local AS. Uses a {@link NatMapping} to find the source address when the host is behind a NAT.
 */
public final class UdpUnderlay implements Underlay {

  private static final Logger LOG = LoggerFactory.getLogger(UdpUnderlay.class.getName());

  private final LocalAS localAS;
  private final DatagramChannel channel;
  // Created lazily.
  private final AtomicReference<NatMapping> natMapping = new AtomicReference<>();

  /**
   * @param localAS the local AS, or {@code null}
   * @param channel the channel, or {@code null} for a new one
   */
  public UdpUnderlay(LocalAS localAS, DatagramChannel channel) throws IOException {
    this.localAS = localAS;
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
    if (localAS != null) {
      getNatMapping();
    }
  }

  /**
   * Determine the IPs that should be used as SRC address in a SCION header. These may differ from
   * the external IP in case we are behind a NAT. The source address should be the NAT mapped
   * address.
   *
   * @return Mapping of external addresses, potentially one for each border router.
   */
  private NatMapping getNatMapping() {
    NatMapping mapping = natMapping.get();
    if (mapping != null) {
      return mapping;
    }
    if (localAS == null) {
      throw new IllegalStateException("This operation requires a ScionService.");
    }
    synchronized (natMapping) {
      if (natMapping.get() == null) {
        List<InetSocketAddress> interfaces =
            localAS.getBorderRouters().stream()
                .map(LocalAS.BorderRouter::getInternalAddress)
                .collect(Collectors.toList());
        mapping = NatMapping.createMapping(channel, interfaces);
        natMapping.set(mapping);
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
    if (localAS != null) {
      int pathPos = ScionHeaderParser.extractPathHeaderPosition(buffer);
      // If we have a path we need to use it to get the return address.
      // If we don't have a path (local AS) we need to use the underlay IP address.
      if (pathPos > 0) {
        int interfaceId = PathRawParserLight.extractLastInterfaceID(buffer, pathPos);
        long isdAs = ScionHeaderParser.extractDestinationIsdAs(buffer);
        InetSocketAddress firstHop = localAS.getBorderRouterAddress(isdAs, interfaceId);
        if (firstHop == null) {
          LOG.info(
              "Dropping packet from {}: no border router for ISD-AS {} and interface ID {}",
              srcAddress,
              ScionUtil.toStringIA(isdAs),
              interfaceId);
        }
        return firstHop;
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
    if (localAS != null && path.getRawPath().length == 0) {
      // For intra-AS traffic we need to send packets directly to the originating underlay address.
      // This is necessary to handle NAT.
      // Unfortunately this does not work if:
      // - We received the original packet via SHIM
      // - we don't have a ScionService
      // The first-hop address may ba a SHIM, so we need to send directly to the remote address.
      remoteHost = path.getRemoteSocketAddress();

      // For intra-AS traffic we also need to respect the port range and use 30041 when applicable
      // (the remote host may be running a dispatcher).
      remoteHost = localAS.getPortRange().mapToLocalPort(remoteHost);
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
