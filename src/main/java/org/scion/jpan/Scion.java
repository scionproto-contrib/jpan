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

import java.io.Closeable;

public final class Scion {

  private Scion() {}

  /**
   * Returns the default instance of the ScionService. The default instance is connected to the
   * daemon that is specified by the default properties or environment variables.
   *
   * <p>If no default instance is available, it will try to create an instance as follows:<br>
   * - CHeck and try daemon port/host<br>
   * - Check and try properties/environment for topology file location<br>
   * - Check and try properties/environment for bootstrap server IP address<br>
   * - Check and try properties/environment for DNS NAPTR record entry name<br>
   *
   * @return default instance
   */
  public static ScionService defaultService() {
    return ScionService.defaultService();
  }

  public static void closeDefault() {
    ScionService.closeDefault();
  }

  /**
   * Create a new service instance that connects to a daemon. Services created with this method will
   * never be returned by {@link #defaultService()}.
   *
   * @param hostAndPort of the local daemon in the form of IP:port
   * @return new ScionService instance
   */
  public static CloseableService newServiceWithDaemon(String hostAndPort) {
    return CloseableService.create(hostAndPort, ScionService.Mode.DAEMON);
  }

  /**
   * Create a new service instance that uses DNS NAPTR entries to connect to a control service.
   * Services created with this method will never be returned by {@link #defaultService()}.
   *
   * @param hostName of the host whose DNS entry contains hints for control service etc.
   * @return new ScionService instance
   */
  public static CloseableService newServiceWithDNS(String hostName) {
    return CloseableService.create(hostName, ScionService.Mode.BOOTSTRAP_VIA_DNS);
  }

  /**
   * Create a new service instance that uses a bootstrap server host/port to locate a control
   * server. Services created with this method will never be returned by {@link #defaultService()}.
   *
   * @param hostAndPort of the bootstrap server.
   * @return new ScionService instance
   */
  public static CloseableService newServiceWithBootstrapServer(String hostAndPort) {
    return CloseableService.create(hostAndPort, ScionService.Mode.BOOTSTRAP_SERVER_IP);
  }

  /**
   * Create a new service instance that reads a topology file to determine the address of a control
   * server. Services created with this method will never be returned by {@link #defaultService()}.
   *
   * @param filePath name (and location) of the topology json file.
   * @return new ScionService instance
   */
  public static CloseableService newServiceWithTopologyFile(String filePath) {
    return CloseableService.create(filePath, ScionService.Mode.BOOTSTRAP_TOPO_FILE);
  }

  /**
   * Create a new service instance that uses an endhost-API path service (the new SCION
   * control-plane API) to bootstrap. Services created with this method will never be returned by
   * {@link #defaultService()}.
   *
   * <p>If SNAP is enabled ({@code SCION_UNDERLAY_MODE}), the SNAP data plane is resolved when the
   * service is created. A configured SNAP token ({@code SCION_SNAP_AUTH_TOKEN}) is used, but no
   * token is obtained with an API key.
   *
   * @param pathServiceAddress address (or {@code ;}-joined candidate list) of the endhost-API path
   *     service.
   * @return new ScionService instance
   */
  public static CloseableService newServiceWithEndhostApi(String pathServiceAddress) {
    return CloseableService.create(pathServiceAddress, ScionService.Mode.BOOTSTRAP_PATH_SERVICE);
  }

  public static class CloseableService extends ScionService implements Closeable {

    static CloseableService create(String address, Mode mode) {
      return ScionService.create(address, mode, new Builder());
    }

    private CloseableService(Builder builder) {
      super(builder);
    }

    static class Builder extends ScionService.Builder<CloseableService> {
      public CloseableService build() {
        return new CloseableService(this);
      }
    }
  }
}
