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

package org.scion.jpan.internal.udp;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;
import java.util.*;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionUnderlay;
import org.scion.jpan.internal.Underlay;
import org.scion.jpan.internal.UnderlayProvider;
import org.scion.jpan.internal.util.IPHelper;

/** The UDP underlay of a local AS: its border routers and its dispatcher port range. */
public final class UdpUnderlayProvider implements UnderlayProvider {

  private final List<Long> localIsdAses;
  private final List<BorderRouter> borderRouters;
  private final Map<Integer, BorderRouter> interfaceIDs;
  private final DispatcherPortRange portRange;

  public UdpUnderlayProvider(
      List<Long> localIsdAses, List<BorderRouter> borderRouters, DispatcherPortRange portRange) {
    this.localIsdAses = Collections.unmodifiableList(new ArrayList<>(localIsdAses));
    this.borderRouters = Collections.unmodifiableList(new ArrayList<>(borderRouters));
    this.interfaceIDs = initInterfaceIDs(borderRouters);
    this.portRange = portRange;
  }

  private static Map<Integer, BorderRouter> initInterfaceIDs(List<BorderRouter> borderRouters) {
    Map<Integer, BorderRouter> interfaceIDs = new HashMap<>();
    for (BorderRouter br : borderRouters) {
      for (Integer brIfId : br.getInterfaces()) {
        interfaceIDs.put(brIfId, br);
      }
    }
    return interfaceIDs;
  }

  @Override
  public ScionUnderlay.Type getType() {
    return ScionUnderlay.Type.UDP;
  }

  @Override
  public List<Long> getLocalIsdAses() {
    return localIsdAses;
  }

  @Override
  public List<String> getAddresses() {
    return Collections.emptyList();
  }

  @Override
  public InetSocketAddress getFirstHop(PathMetadata metadata, InetAddress dstIP, int dstPort) {
    // path length 0 means "local AS"
    if (metadata.getRawPath().length == 0) {
      return new InetSocketAddress(dstIP, dstPort);
    }
    int interfaceId = (int) metadata.getInterfaces().get(0).getId();
    InetSocketAddress firstHop = getBorderRouterAddress(interfaceId);
    if (firstHop == null) {
      throw new ScionRuntimeException("No router found with interface ID " + interfaceId);
    }
    return firstHop;
  }

  @Override
  public DispatcherPortRange getPortRange() {
    return portRange;
  }

  @Override
  public Underlay createUnderlay(DatagramChannel channel) throws IOException {
    return new UdpUnderlay(this, channel);
  }

  @Override
  public void close() {
    // nothing to do
  }

  /**
   * Address of the first hop border router for a given interface ID.
   *
   * @param interfaceId border router interface ID
   * @return The address of the border router or 'null' if the br ID is not found.
   */
  public InetSocketAddress getBorderRouterAddress(int interfaceId) {
    BorderRouter br = interfaceIDs.get(interfaceId);
    return br == null ? null : br.internalAddress;
  }

  public List<BorderRouter> getBorderRouters() {
    return borderRouters;
  }

  public static class BorderRouter {
    private final InetSocketAddress internalAddress;
    private final List<Integer> interfaces = new ArrayList<>();

    public BorderRouter(String addr) {
      this.internalAddress = IPHelper.toInetSocketAddress(addr);
    }

    public InetSocketAddress getInternalAddress() {
      return internalAddress;
    }

    public Iterable<Integer> getInterfaces() {
      return interfaces;
    }

    public void addInterface(Integer borderRouterInterface) {
      interfaces.add(borderRouterInterface);
    }
  }
}
