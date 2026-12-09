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

  /**
   * @param firstHop the first hop, see {@code UnderlayProvider.getFirstHop()}
   * @param underlay the underlay that the path is for
   */
  static RequestPath create(
      PathMetadata metadata,
      InetAddress dstIP,
      int dstPort,
      InetSocketAddress firstHop,
      ScionUnderlay underlay) {
    return new RequestPath(
        metadata,
        metadata.getRawPath(),
        firstHop,
        metadata.getSrcIdsAs(),
        metadata.getDstIdsAs(),
        dstIP,
        dstPort,
        underlay);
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
        dstPort,
        getUnderlay());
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
    this(metadata, rawPath, firstHop, srcIsdAs, dstIsdAs, dstIP, dstPort, null);
  }

  protected RequestPath(
      PathMetadata metadata,
      byte[] rawPath,
      InetSocketAddress firstHop,
      long srcIsdAs,
      long dstIsdAs,
      InetAddress dstIP,
      int dstPort,
      ScionUnderlay underlay) {
    super(rawPath, firstHop, srcIsdAs, dstIsdAs, dstIP, dstPort, underlay);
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
