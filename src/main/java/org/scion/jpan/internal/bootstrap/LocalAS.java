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

package org.scion.jpan.internal.bootstrap;

import java.net.InetSocketAddress;
import java.util.*;
import org.scion.jpan.Constants;
import org.scion.jpan.internal.snap.SnapTokenSource;
import org.scion.jpan.internal.util.IPHelper;

/** Information about local AS. */
public class LocalAS {

  private final List<ServiceNode> controlServices;
  private final List<ServiceNode> discoveryServices;
  private final List<BorderRouter> borderRouters;
  private final List<String> snapControlAddresses;
  private final Map<Integer, BorderRouter> interfaceIDs;
  private final List<Long> localIsdAs;
  // The ISD-AS of the UDP border routers, if localIsdAs was taken from a SNAP entry; see
  // withoutSnap().
  private final List<Long> udpIsdAs;
  private final boolean isCoreAs;
  private final int localMtu;
  private final DispatcherPortRange portRange;
  private final SnapTokenSource snapTokenSource;
  private final TrcStore trcStore;

  /**
   * @param snapTokenSource source of the SNAP auth token; {@code null} if there is none.
   */
  protected LocalAS(
      List<Long> localIsdAs,
      boolean isCoreAs,
      int localMtu,
      DispatcherPortRange portRange,
      List<ServiceNode> controlServices,
      List<ServiceNode> discoveryServices,
      List<BorderRouter> borderRouters,
      List<String> snapControlAddresses,
      SnapTokenSource snapTokenSource,
      TrcStore trcStore) {
    this(
        localIsdAs,
        isCoreAs,
        localMtu,
        portRange,
        controlServices,
        discoveryServices,
        borderRouters,
        snapControlAddresses,
        snapTokenSource,
        trcStore,
        localIsdAs);
  }

  /**
   * @param udpIsdAs the ISD-AS of the UDP border routers, if it differs from {@code localIsdAs}
   *     (taken from a SNAP entry)
   */
  protected LocalAS(
      List<Long> localIsdAs,
      boolean isCoreAs,
      int localMtu,
      DispatcherPortRange portRange,
      List<ServiceNode> controlServices,
      List<ServiceNode> discoveryServices,
      List<BorderRouter> borderRouters,
      List<String> snapControlAddresses,
      SnapTokenSource snapTokenSource,
      TrcStore trcStore,
      List<Long> udpIsdAs) {
    this.localIsdAs = Collections.unmodifiableList(localIsdAs);
    this.udpIsdAs = udpIsdAs;
    this.isCoreAs = isCoreAs;
    this.localMtu = localMtu;
    this.portRange = portRange;
    this.controlServices = controlServices;
    this.discoveryServices = discoveryServices;
    this.borderRouters = borderRouters;
    this.snapControlAddresses = snapControlAddresses;
    this.interfaceIDs = initInterfaceIDs(borderRouters);
    this.snapTokenSource =
        snapTokenSource != null ? snapTokenSource : SnapTokenSource.ofStatic(null);
    this.trcStore = trcStore;
  }

  /**
   * @return this AS for the UDP underlay, used if the SNAP data plane is not available: with the
   *     ISD-AS of the UDP border routers (the SNAP AS may differ) and without SNAP control nodes.
   */
  public LocalAS withoutSnap() {
    if (udpIsdAs.isEmpty() || (udpIsdAs.equals(localIsdAs) && snapControlAddresses.isEmpty())) {
      return this;
    }
    return new LocalAS(
        udpIsdAs,
        isCoreAs,
        localMtu,
        portRange,
        controlServices,
        discoveryServices,
        borderRouters,
        Collections.emptyList(),
        snapTokenSource,
        trcStore,
        udpIsdAs);
  }

  private static Map<Integer, LocalAS.BorderRouter> initInterfaceIDs(
      List<LocalAS.BorderRouter> borderRouters) {
    Map<Integer, LocalAS.BorderRouter> interfaceIDs = new HashMap<>();
    for (LocalAS.BorderRouter br : borderRouters) {
      for (Integer brIfId : br.getInterfaces()) {
        interfaceIDs.put(brIfId, br);
      }
    }
    return interfaceIDs;
  }

  public String getControlServerAddress() {
    return controlServices.get(0).ipString;
  }

  /**
   * @return 'true' if the local AS is a core AS
   * @deprecated This is not available in the new endhost API
   */
  @Deprecated
  public boolean isCoreAs() {
    return isCoreAs;
  }

  /**
   * @return the ISD/AS number of the local AS
   * @deprecated This is not available in the new endhost API
   */
  @Deprecated
  public long getIsdAs() {
    // Just pick a random ISD/AS
    return localIsdAs.iterator().next();
  }

  /**
   * @return the ISD/AS numbers of the local AS
   */
  public List<Long> getIsdAses() {
    return localIsdAs;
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

  /**
   * @return mtu
   * @deprecated This is not available in the new endhost API
   */
  @Deprecated
  public int getMtu() {
    return this.localMtu;
  }

  public DispatcherPortRange getPortRange() {
    return portRange;
  }

  public SnapTokenSource getSnapTokenSource() {
    return snapTokenSource;
  }

  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder();
    sb.append("ISD/AS: ").append(localIsdAs).append('\n');
    sb.append("Core: ").append(isCoreAs).append('\n');
    sb.append("MTU: ").append(localMtu).append('\n');
    for (ServiceNode sn : controlServices) {
      sb.append("Control server:   ").append(sn).append('\n');
    }
    for (ServiceNode sn : discoveryServices) {
      sb.append("Discovery server: ").append(sn).append('\n');
    }
    return sb.toString();
  }

  public List<ServiceNode> getControlServices() {
    return Collections.unmodifiableList(controlServices);
  }

  public List<BorderRouter> getBorderRouters() {
    return Collections.unmodifiableList(borderRouters);
  }

  public List<String> getSnapControlAddresses() {
    return Collections.unmodifiableList(snapControlAddresses);
  }

  public static class BorderRouter {
    private final InetSocketAddress internalAddress;
    private final List<Integer> interfaces = new ArrayList<>();

    BorderRouter(String addr) {
      this.internalAddress = IPHelper.toInetSocketAddress(addr);
    }

    public InetSocketAddress getInternalAddress() {
      return internalAddress;
    }

    public Iterable<Integer> getInterfaces() {
      return interfaces;
    }

    void addInterface(Integer borderRouterInterface) {
      interfaces.add(borderRouterInterface);
    }
  }

  public static class ServiceNode {
    final String name;
    final String ipString;

    protected ServiceNode(String name, String ipString) {
      this.name = name;
      this.ipString = ipString;
    }

    public String getIpString() {
      return ipString;
    }

    @Override
    public String toString() {
      return "{" + "name='" + name + '\'' + ", ipString='" + ipString + '\'' + '}';
    }
  }

  public static class DispatcherPortRange {
    private final int portMin;
    private final int portMax;

    protected DispatcherPortRange(int min, int max) {
      portMin = min;
      portMax = max;
    }

    public static DispatcherPortRange create(int min, int max) {
      return new DispatcherPortRange(min, max);
    }

    public static DispatcherPortRange createAll() {
      return new DispatcherPortRange(1, 65535);
    }

    public static DispatcherPortRange createEmpty() {
      return new DispatcherPortRange(-1, -2);
    }

    public boolean hasPortRange() {
      return portMin >= 1 && portMax <= 65535 && portMax >= portMin;
    }

    public boolean hasPortRangeALL() {
      return portMin == 1 && portMax == 65535;
    }

    public InetSocketAddress mapToLocalPort(InetSocketAddress address) {
      if (address.getPort() == Constants.SCMP_PORT
          || (address.getPort() >= portMin && address.getPort() <= portMax)) {
        return address;
      }
      return new InetSocketAddress(address.getAddress(), Constants.DISPATCHER_PORT);
    }

    public int getPortMin() {
      return portMin;
    }

    public int getPortMax() {
      return portMax;
    }
  }
}
