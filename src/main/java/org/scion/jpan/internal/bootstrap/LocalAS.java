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

import java.util.*;
import org.scion.jpan.internal.snap.SnapTokenSource;

/**
 * Information about the control plane of the local AS: where to get paths from, and properties of
 * the AS that are needed to build paths. The underlays that connect to the AS (UDP to the border
 * routers, or SNAP tunnels) are not part of it, see {@link BootstrapResult}.
 */
public class LocalAS {

  private final List<ServiceNode> controlServices;
  private final List<ServiceNode> discoveryServices;
  private final List<Long> localIsdAs;
  private final boolean isCoreAs;
  private final int localMtu;
  private final SnapTokenSource snapTokenSource;
  private final TrcStore trcStore;

  /**
   * @param localIsdAs the ISD/ASes that the control plane serves. With an endhost API, these are
   *     the ISD/ASes of all its underlays; each underlay has its own, see {@code
   *     UnderlayProvider.getLocalIsdAses()}.
   * @param snapTokenSource source of the SNAP auth token; {@code null} if there is none.
   */
  protected LocalAS(
      List<Long> localIsdAs,
      boolean isCoreAs,
      int localMtu,
      List<ServiceNode> controlServices,
      List<ServiceNode> discoveryServices,
      SnapTokenSource snapTokenSource,
      TrcStore trcStore) {
    this.localIsdAs = Collections.unmodifiableList(localIsdAs);
    this.isCoreAs = isCoreAs;
    this.localMtu = localMtu;
    this.controlServices = controlServices == null ? Collections.emptyList() : controlServices;
    this.discoveryServices =
        discoveryServices == null ? Collections.emptyList() : discoveryServices;
    this.snapTokenSource =
        snapTokenSource != null ? snapTokenSource : SnapTokenSource.ofStatic(null);
    this.trcStore = trcStore;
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
   * @return the ISD/AS numbers that the control plane serves
   */
  public List<Long> getIsdAses() {
    return localIsdAs;
  }

  /**
   * @return mtu
   * @deprecated This is not available in the new endhost API
   */
  @Deprecated
  public int getMtu() {
    return this.localMtu;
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
}
