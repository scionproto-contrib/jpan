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

package org.scion.jpan.internal.bootstrap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.scion.jpan.internal.UnderlayProvider;
import org.scion.jpan.internal.snap.SnapUnderlayProvider;
import org.scion.jpan.internal.udp.UdpUnderlayProvider;

/** What bootstrapping found: the control plane of the local AS, and the underlays to reach it. */
public final class BootstrapResult {

  private final LocalAS localAS;
  private final UdpUnderlayProvider udp;
  private final List<SnapUnderlayProvider> snaps;

  /**
   * @param udp the UDP underlay, or {@code null} if there is none
   * @param snaps the SNAP underlays, in order of preference
   */
  public BootstrapResult(
      LocalAS localAS, UdpUnderlayProvider udp, List<SnapUnderlayProvider> snaps) {
    this.localAS = localAS;
    this.udp = udp;
    this.snaps = Collections.unmodifiableList(new ArrayList<>(snaps));
  }

  public LocalAS getLocalAS() {
    return localAS;
  }

  /**
   * @return the UDP underlay, or {@code null} if there is none.
   */
  public UdpUnderlayProvider getUdp() {
    return udp;
  }

  /**
   * @return the SNAP underlays, in order of preference.
   */
  public List<SnapUnderlayProvider> getSnaps() {
    return snaps;
  }

  /**
   * @return all underlays: UDP first (if any), then the SNAPs.
   */
  public List<UnderlayProvider> getUnderlays() {
    List<UnderlayProvider> list = new ArrayList<>();
    if (udp != null) {
      list.add(udp);
    }
    list.addAll(snaps);
    return list;
  }
}
