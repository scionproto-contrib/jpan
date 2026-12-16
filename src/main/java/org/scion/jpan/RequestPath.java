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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import org.scion.jpan.internal.bootstrap.LocalAS;

/**
 * A RequestPath is a Path with additional meta information such as bandwidth, latency or geo
 * coordinates. RequestPaths are created/returned by the ScionService when requesting a new path
 * from the control service.
 */
public class RequestPath extends Path {

  private final PathMetadata metadata;

  static RequestPath create(
      PathMetadata metadata, InetAddress dstIP, int dstPort, InetSocketAddress firstHop) {
    return new RequestPath(metadata, firstHop, dstIP, dstPort);
  }

  static RequestPath create(
      PathMetadata metadata, InetAddress dstIP, int dstPort, LocalAS localAS, boolean isSnap) {
    // path length 0 means "local AS"
    InetSocketAddress firstHop;
    if (isSnap) {
      // With SNAP the first hop depends on the SNAP DP node that a socket uses
      firstHop = null;
    } else if (metadata.getRawPath().length == 0) {
      firstHop = new InetSocketAddress(dstIP, dstPort);
    } else {
      int interfaceId = (int) metadata.getInterfaces().get(0).getId();
      firstHop = localAS.getBorderRouterAddress(metadata.getSrcIdsAs(), interfaceId);
      if (firstHop == null) {
        throw new ScionRuntimeException(
            "No router found with ISD-AS "
                + ScionUtil.toStringIA(metadata.getSrcIdsAs())
                + " and interface ID "
                + interfaceId);
      }
    }
    return create(metadata, dstIP, dstPort, firstHop);
  }

  @Override
  public Path copy(InetAddress dstIP, int dstPort) {
    return new RequestPath(
        metadata,
        getRawPath(),
        getFirstHopAddress(),
        getLocalIsdAs(),
        getRemoteIsdAs(),
        dstIP,
        dstPort);
  }

  protected RequestPath(
      PathMetadata meta, InetSocketAddress firstHop, InetAddress dstIP, int dstPort) {
    this(meta, meta.getRawPath(), firstHop, meta.getSrcIdsAs(), meta.getDstIdsAs(), dstIP, dstPort);
  }

  protected RequestPath(
      PathMetadata metadata,
      byte[] rawPath,
      InetSocketAddress firstHop,
      long srcIsdAs,
      long dstIsdAs,
      InetAddress dstIP,
      int dstPort) {
    // Constructor that allows inserting a rawPath different from the metadata rawPath.
    super(rawPath, firstHop, srcIsdAs, dstIsdAs, dstIP, dstPort);
    this.metadata = metadata;
  }

  public PathMetadata getMetadata() {
    return metadata;
  }

  @Override
  public boolean equals(Object o) {
    // We do NOT compare the metadata.
    return super.equals(o);
  }

  @Override
  public int hashCode() {
    // We do NOT compare the metadata.
    return super.hashCode();
  }
}
