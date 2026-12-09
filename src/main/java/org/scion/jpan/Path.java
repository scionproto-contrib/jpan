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

import java.net.*;
import java.util.Arrays;
import java.util.Objects;

/**
 * A Path is an InetSocketAddress/ISD/AS of a destination host plus a path to that host.
 *
 * <p>This class is thread safe.
 */
public abstract class Path {
  private final byte[] pathRaw;
  private final InetSocketAddress firstHop;
  private final long srcIsdAs;
  private final ScionPathAddress dstAddress;
  // null if unknown, e.g. for paths that were created without a ScionService.
  private final ScionUnderlay underlay;

  protected Path(
      byte[] rawPath,
      InetSocketAddress firstHop,
      long srcIsdAs,
      long dstIsdAs,
      InetAddress dstIP,
      int dstPort) {
    this(rawPath, firstHop, srcIsdAs, dstIsdAs, dstIP, dstPort, null);
  }

  protected Path(
      byte[] rawPath,
      InetSocketAddress firstHop,
      long srcIsdAs,
      long dstIsdAs,
      InetAddress dstIP,
      int dstPort,
      ScionUnderlay underlay) {
    this.pathRaw = rawPath;
    this.firstHop = firstHop;
    this.dstAddress = ScionPathAddress.from(this, dstIsdAs, dstIP, dstPort);
    this.srcIsdAs = srcIsdAs;
    this.underlay = underlay;
  }

  /**
   * Create a shallow copy of the Path with a new destination IP and port. The new object shares
   * PathMetadata and raw path with the current object.
   *
   * @param dstIP new destination IP
   * @param dstPort new destination port
   * @return new path
   */
  public abstract Path copy(InetAddress dstIP, int dstPort);

  public byte[] getRawPath() {
    return pathRaw;
  }

  public InetSocketAddress getFirstHopAddress() {
    return firstHop;
  }

  public long getLocalIsdAs() {
    return srcIsdAs;
  }

  /**
   * @return the underlay that this path was created for, or {@code null} if unknown. A path can
   *     only be used on channels of its underlay.
   */
  public ScionUnderlay getUnderlay() {
    return underlay;
  }

  public int getRemotePort() {
    return dstAddress.getPort();
  }

  public InetAddress getRemoteAddress() {
    return dstAddress.getAddress();
  }

  public long getRemoteIsdAs() {
    return dstAddress.getIsdAs();
  }

  public ScionPathAddress getRemoteSocketAddress() {
    return dstAddress;
  }

  public abstract PathMetadata getMetadata();

  @Override
  public String toString() {
    return "Path{"
        + "localIsdAs="
        + getLocalIsdAs()
        + ", rmtAddress="
        + dstAddress
        + ", firstHop="
        + getFirstHopAddress()
        + ", pathRaw="
        + Arrays.toString(getRawPath())
        + '}';
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof Path)) {
      return false;
    }
    Path path = (Path) o;
    return Objects.deepEquals(pathRaw, path.pathRaw) && Objects.equals(dstAddress, path.dstAddress);
  }

  @Override
  public int hashCode() {
    return Objects.hash(Arrays.hashCode(pathRaw), dstAddress);
  }
}
