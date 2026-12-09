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

package org.scion.jpan.internal.snap;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.DatagramChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.ScionUnderlay;
import org.scion.jpan.internal.Underlay;
import org.scion.jpan.internal.UnderlayProvider;
import org.scion.jpan.internal.udp.DispatcherPortRange;

/**
 * One SNAP underlay: one or more SNAP control services that serve the same ISD/ASes (i.e. backups
 * of each other), and the data plane that the first of them that answers advertises. The data plane
 * is retrieved lazily, see {@link #resolve()}, and then shared by all channels of this underlay,
 * including the client identity.
 */
public final class SnapUnderlayProvider implements UnderlayProvider {

  // In order of preference.
  private final List<SnapControlClient> controlClients;
  private final List<String> addresses;
  private final List<Long> localIsdAses;
  // Serializes resolve(), see there. Must be acquired before "this", never after.
  private final Object resolveLock = new Object();
  // Guarded by "this".
  private SnapDataPlane dataPlane;
  private boolean isClosed = false;

  /**
   * @param controlAddresses the addresses of the SNAP control services, in order of preference
   * @param localIsdAses the ISD/ASes that the SNAP serves
   * @param tokenSource source of the SNAP auth token; {@code null} if there is none.
   */
  public SnapUnderlayProvider(
      List<String> controlAddresses, List<Long> localIsdAses, SnapTokenSource tokenSource) {
    if (controlAddresses.isEmpty()) {
      throw new IllegalArgumentException("No SNAP control address");
    }
    List<SnapControlClient> clients = new ArrayList<>();
    List<String> urls = new ArrayList<>();
    for (String address : controlAddresses) {
      SnapControlClient client = new SnapControlClient(address, tokenSource);
      clients.add(client);
      urls.add(client.getUrl());
    }
    this.controlClients = Collections.unmodifiableList(clients);
    this.addresses = Collections.unmodifiableList(urls);
    this.localIsdAses = Collections.unmodifiableList(new ArrayList<>(localIsdAses));
  }

  @Override
  public ScionUnderlay.Type getType() {
    return ScionUnderlay.Type.SNAP;
  }

  @Override
  public List<Long> getLocalIsdAses() {
    return localIsdAses;
  }

  @Override
  public List<String> getAddresses() {
    return addresses;
  }

  /** All packets go through the SNAP tunnel, the client does not know the border routers. */
  @Override
  public InetSocketAddress getFirstHop(PathMetadata metadata, InetAddress dstIP, int dstPort) {
    return null;
  }

  /**
   * SNAP has no port range. Binding to one is not necessary for SNAP, and binding may actually fail
   * because SNAP needs some time to free up previously used ports.
   *
   * <p>The data plane ties a local socket address to the static identity that first used it. All
   * channels of one SNAP underlay share an identity, but a new service has a new one: if it binds a
   * fixed local port that a previous service used, the data plane does not answer its handshakes
   * until the tunnel of the old identity expires, which takes several minutes. Use a new (e.g.
   * ephemeral) port, or keep the service.
   */
  @Override
  public DispatcherPortRange getPortRange() {
    return DispatcherPortRange.createEmpty();
  }

  /**
   * Retrieves the data plane from the first SNAP control service that answers, unless that has
   * already happened.
   *
   * <p>The (blocking) requests to the control services are made without holding the lock that
   * guards the state of this provider, so {@link #close()} and {@link #getDataPlaneIfResolved()} do
   * not wait for them. Concurrent calls to this method are serialized, so that only one data plane
   * is retrieved.
   *
   * @return the data plane, or {@code null} if it could not be retrieved (the reason is logged). A
   *     later call tries again.
   * @throws IllegalStateException if this provider has been closed.
   */
  public SnapDataPlane resolve() {
    synchronized (resolveLock) {
      synchronized (this) {
        checkOpen();
        if (dataPlane != null) {
          return dataPlane;
        }
      }
      SnapDataPlane dp = null;
      for (SnapControlClient client : controlClients) {
        dp = client.getDataPlane();
        if (dp != null) {
          SnapControlClient.logDataPlane(client, dp);
          break;
        }
      }
      synchronized (this) {
        if (isClosed) {
          // Closed while we were waiting for the control service.
          if (dp != null) {
            dp.close();
          }
          checkOpen();
        }
        dataPlane = dp;
        return dp;
      }
    }
  }

  private void checkOpen() {
    if (isClosed) {
      throw new IllegalStateException("The SNAP underlay has been closed: " + addresses);
    }
  }

  /**
   * @return the data plane, or {@code null} if it has not been retrieved (yet).
   */
  public synchronized SnapDataPlane getDataPlaneIfResolved() {
    return dataPlane;
  }

  @Override
  public Underlay createUnderlay(DatagramChannel channel) throws IOException {
    SnapDataPlane dp;
    try {
      dp = resolve();
    } catch (IllegalStateException e) {
      throw new IOException(e.getMessage(), e);
    }
    if (dp == null) {
      throw new IOException("The SNAP data plane could not be retrieved from " + addresses);
    }
    return SnapUnderlay.create(dp, channel);
  }

  @Override
  public synchronized void close() {
    isClosed = true;
    if (dataPlane != null) {
      dataPlane.close();
    }
  }

  @Override
  public String toString() {
    return "SnapUnderlayProvider{" + addresses + ", isdAses=" + localIsdAses + '}';
  }
}
