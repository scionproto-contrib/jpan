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

import java.net.InetSocketAddress;
import org.scion.jpan.Constants;

/** The range of ports that a local AS delivers to directly, without dispatcher/SHIM. */
public class DispatcherPortRange {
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
