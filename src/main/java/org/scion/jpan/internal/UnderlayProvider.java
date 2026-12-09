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

package org.scion.jpan.internal;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;
import java.util.List;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.ScionUnderlay;
import org.scion.jpan.internal.udp.DispatcherPortRange;

/**
 * One underlay of a service: everything about it that does not depend on a channel. It creates the
 * per-channel {@link Underlay} instances. A service has one provider per available underlay.
 */
public interface UnderlayProvider {

  ScionUnderlay.Type getType();

  /**
   * @return the ISD/ASes of the local AS(es) as seen through this underlay.
   */
  List<Long> getLocalIsdAses();

  /**
   * @return the addresses of the SNAP control services (backups of each other), in order of
   *     preference; empty for UDP.
   */
  List<String> getAddresses();

  /**
   * @param metadata a path from the local AS
   * @return the first hop of a request path, or {@code null} if the underlay does not need it.
   * @throws org.scion.jpan.ScionRuntimeException if the first hop cannot be determined.
   */
  InetSocketAddress getFirstHop(PathMetadata metadata, InetAddress dstIP, int dstPort);

  /**
   * @return the dispatcher port range that channels should bind to; empty if there is none.
   */
  DispatcherPortRange getPortRange();

  /**
   * @param channel the channel to use, or {@code null} for a new one
   * @return a new underlay for one channel.
   * @throws IOException e.g. if the SNAP data plane cannot be resolved
   */
  Underlay createUnderlay(DatagramChannel channel) throws IOException;

  /** Releases resources that the provider holds, e.g. the registration of a SNAP identity. */
  void close();
}
