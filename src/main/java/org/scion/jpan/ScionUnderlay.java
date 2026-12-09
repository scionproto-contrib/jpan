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

package org.scion.jpan;

import java.util.List;
import org.scion.jpan.internal.UnderlayProvider;

/**
 * One of the underlays of a {@link ScionService}: plain UDP to the border routers of the local AS,
 * or a tunnel to a SNAP. A channel uses exactly one underlay for its whole lifetime, see {@code
 * ScionDatagramChannel.Builder.underlay(ScionUnderlay)}. The available underlays are listed by
 * {@link ScionService#getUnderlays()}.
 *
 * <p>Paths are specific to an underlay: their first hop and their local ISD/AS depend on it. A path
 * that was obtained for one underlay cannot be used on a channel of another underlay.
 *
 * <p>This class is thread safe.
 */
public final class ScionUnderlay {

  /** The kind of underlay. */
  public enum Type {
    /** Plain UDP to the border routers of the local AS. */
    UDP,
    /** A tunnel to a SNAP. */
    SNAP
  }

  private final ScionService service;
  private final UnderlayProvider provider;

  ScionUnderlay(ScionService service, UnderlayProvider provider) {
    this.service = service;
    this.provider = provider;
  }

  /**
   * @return the service that this underlay belongs to.
   */
  public ScionService getService() {
    return service;
  }

  public Type getType() {
    return provider.getType();
  }

  /**
   * @return the ISD/ASes of the local AS(es) as seen through this underlay. With SNAP, they can
   *     differ from the ISD/ASes of the UDP underlay.
   */
  public List<Long> getLocalIsdAses() {
    return provider.getLocalIsdAses();
  }

  /**
   * @return the addresses of the SNAP control services of this underlay, in order of preference;
   *     empty for UDP. Several addresses are backups of each other: they serve the same ISD/ASes.
   *     Together with {@link #getLocalIsdAses()} they identify a SNAP underlay among several.
   */
  public List<String> getAddresses() {
    return provider.getAddresses();
  }

  UnderlayProvider getProvider() {
    return provider;
  }

  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder("ScionUnderlay{").append(getType());
    if (!getAddresses().isEmpty()) {
      sb.append(", addresses=").append(getAddresses());
    }
    sb.append(", localIsdAses=").append(ScionUtil.toStringIAs(getLocalIsdAses()));
    return sb.append('}').toString();
  }
}
