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

  // TODO The endhost API does not advertise an MTU for SNAP.
  private static final int DEFAULT_MTU = 1200;

  private final Type type;
  private final List<ServiceNode> controlServices;
  private final List<ServiceNode> discoveryServices;
  private final List<BorderRouter> borderRoutersList;
  // The SNAP control service; null if there is none.
  private final String snapControlAddress;
  private final Map<Long, Map<Integer, BorderRouter>> borderRoutersMap;
  private final List<Long> localIsdAs;
  private final boolean isCoreAs;
  private final Map<Long, Integer> localMtu;
  private final DispatcherPortRange portRange;
  private final SnapTokenSource snapTokenSource;
  private final TrcStore trcStore;

  public enum Type {
    E_API_UDP,
    SNAP,
    LEGACY_UDP,
    DAEMON
  }

  protected LocalAS(
      Type type,
      List<Long> localIsdAs,
      boolean isCoreAs,
      Map<Long, Integer> localMtu,
      DispatcherPortRange portRange,
      List<ServiceNode> controlServices,
      List<ServiceNode> discoveryServices,
      List<BorderRouter> borderRouters,
      String snapControlAddress,
      SnapTokenSource snapTokenSource,
      TrcStore trcStore) {
    this.type = type;
    this.localIsdAs = Collections.unmodifiableList(localIsdAs);
    this.isCoreAs = isCoreAs;
    this.localMtu = localMtu;
    this.portRange = portRange;
    this.controlServices = controlServices;
    this.discoveryServices = discoveryServices;
    this.borderRoutersList = borderRouters;
    this.snapControlAddress = snapControlAddress;
    this.borderRoutersMap = initInterfaceIDs(borderRouters);
    this.snapTokenSource =
        snapTokenSource != null ? snapTokenSource : SnapTokenSource.ofStatic(null);
    this.trcStore = trcStore;
  }

  private static Map<Long, Map<Integer, LocalAS.BorderRouter>> initInterfaceIDs(
      List<LocalAS.BorderRouter> borderRouters) {
    Map<Long, Map<Integer, LocalAS.BorderRouter>> brMap = new HashMap<>();
    for (LocalAS.BorderRouter br : borderRouters) {
      for (Integer brIfId : br.getInterfaces()) {
        brMap.compute(
            br.isdAs,
            (isdAs, map) -> {
              if (map == null) {
                map = new HashMap<>();
              }
              map.put(brIfId, br);
              return map;
            });
      }
    }
    return brMap;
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
   * Address of the first hop border router for a given interface ID. Interface IDs are only unique
   * within an AS, so the lookup also needs the local ISD-AS.
   *
   * @param isdAs the local ISD-AS that the border router belongs to
   * @param interfaceId border router interface ID
   * @return The address of the border router or 'null' if the br ID is not found.
   */
  public InetSocketAddress getBorderRouterAddress(long isdAs, int interfaceId) {
    Map<Integer, BorderRouter> map = borderRoutersMap.getOrDefault(isdAs, Collections.emptyMap());
    BorderRouter br = map.get(interfaceId);
    return br == null ? null : br.internalAddress;
  }

  /**
   * @return mtu
   */
  public int getMtu(long isdAs) {
    return this.localMtu.getOrDefault(isdAs, DEFAULT_MTU);
  }

  public DispatcherPortRange getPortRange() {
    return portRange;
  }

  public SnapTokenSource getSnapTokenSource() {
    return snapTokenSource;
  }

  public boolean isSnap() {
    return type == Type.SNAP;
  }

  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder();
    sb.append("Type: ").append(type).append('\n');
    sb.append("ISD/AS: ").append(localIsdAs).append('\n');
    sb.append("Core: ").append(isCoreAs).append('\n');
    sb.append("MTU: ").append(localMtu).append('\n');
    if (snapControlAddress != null) {
      sb.append("SNAP control:     ").append(snapControlAddress).append('\n');
    }
    if (controlServices != null) {
      for (ServiceNode sn : controlServices) {
        sb.append("Control server:   ").append(sn).append('\n');
      }
    }
    if (discoveryServices != null) {
      for (ServiceNode sn : discoveryServices) {
        sb.append("Discovery server: ").append(sn).append('\n');
      }
    }
    return sb.toString();
  }

  public List<ServiceNode> getControlServices() {
    return Collections.unmodifiableList(controlServices);
  }

  public List<BorderRouter> getBorderRouters() {
    return Collections.unmodifiableList(borderRoutersList);
  }

  /**
   * @return the SNAP control service, or {@code null} if there is none
   */
  public String getSnapControlAddress() {
    return snapControlAddress;
  }

  public static class BorderRouter {
    private final InetSocketAddress internalAddress;
    private final long isdAs;
    private final List<Integer> interfaces = new ArrayList<>();

    BorderRouter(String addr, long isdAs) {
      this.internalAddress = IPHelper.toInetSocketAddress(addr);
      this.isdAs = isdAs;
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
