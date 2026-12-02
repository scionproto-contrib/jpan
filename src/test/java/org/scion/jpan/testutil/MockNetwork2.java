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

package org.scion.jpan.testutil;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionService;
import org.scion.jpan.internal.util.IPHelper;
import org.scion.jpan.proto.control_plane.Seg;

/** Mock network for larger topologies than tiny. A local daemon is _not_ supported. */
public class MockNetwork2 implements AutoCloseable {
  public static final String AS_HOST = "my-as-host-test.org";
  private final Scenario scenario;

  // Control service
  private final MockBootstrapServer topoServer;
  private final List<MockControlServer> controlServices = new ArrayList<>();
  private final MockSnapService snapService;

  // Path service
  private final List<MockPathService> pathServices = new ArrayList<>();

  // Border routers
  private final MockBorderRouterRunner routers = MockBorderRouterRunner.create();

  public enum Topology {
    DEFAULT("topologies/default/", ScenarioInitializer::addResponsesScionprotoDefault),
    MINIMAL("topologies/minimal/", ScenarioInitializer::addResponsesScionprotoMinimal),
    TINY4("topologies/tiny4/", ScenarioInitializer::addResponsesScionprotoTiny4),
    TINY4B("topologies/tiny4b/", ScenarioInitializer::addResponsesScionprotoTiny4b);

    private final String configDir;
    private final Consumer<ScenarioInitializer> initializer;

    Topology(String configDir, Consumer<ScenarioInitializer> initializer) {
      this.configDir = configDir;
      this.initializer = initializer;
    }

    public String configDir() {
      return configDir;
    }

    public Consumer<ScenarioInitializer> initializer() {
      return initializer;
    }
  }

  public static MockNetwork2 start(Topology topo, String topoOfLocalAS) {
    return new MockNetwork2(topo, new String[] {topoOfLocalAS}, false, false);
  }

  public static MockNetwork2 startPS(Topology topo, String... topoOfLocalAS) {
    // This is currently a hack. We cn provide multiple AS numbers, when instead we also want to
    // be able to provide multiple ISD numbers.
    return new MockNetwork2(topo, topoOfLocalAS, true, false);
  }

  public static MockNetwork2 startSnap(Topology topo, String... topoOfLocalAS) {
    // This is currently a hack. We cn provide multiple AS numbers, when instead we also want to
    // be able to provide multiple ISD numbers.
    return new MockNetwork2(topo, topoOfLocalAS, true, true);
  }

  private MockNetwork2(
      Topology topo, String[] toposOfLocalAS, boolean usePathService, boolean useSnap) {
    try {
      if (usePathService) {
        topoServer = null;
        List<AsInfo> localAsInfos = new ArrayList<>();
        for (String topoOfLocalAS : toposOfLocalAS) {
          Path path = Paths.get(topo.configDir + topoOfLocalAS);
          localAsInfos.add(JsonFileParser.parseTopology(path));
        }
        pathServices.add(MockPathService.start(localAsInfos));
        pathServices.add(MockPathService.start(localAsInfos));
        String ps0 = "[::1]:" + pathServices.get(0).getPort();
        String ps1 = "127.0.0.1:" + pathServices.get(1).getPort();
        System.setProperty(Constants.PROPERTY_BOOTSTRAP_PATH_SERVICE, ps0 + ";" + ps1);
      } else {
        topoServer = MockBootstrapServer.start(topo.configDir, toposOfLocalAS[0]);
        InetSocketAddress topoAddr = topoServer.getAddress();
        DNSUtil.bootstrapNAPTR(AS_HOST, topoAddr.getAddress().getAddress(), topoAddr.getPort());
        for (InetSocketAddress csAddress : topoServer.getControlServerAddresses()) {
          controlServices.add(MockControlServer.start(csAddress));
        }
        String topoFileOfLocalAS = topo.configDir + toposOfLocalAS[0] + "/topology.json";
        System.setProperty(Constants.PROPERTY_BOOTSTRAP_TOPO_FILE, topoFileOfLocalAS);
      }

      if (useSnap) {
        System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "SNAP");
        System.setProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN, MockSnapService.SNAP_TOKEN);
        snapService = MockSnapService.start(MockSnapService.ADDRESS);
        // Must be the explicit http:// URL, not the bare host:port from getControlAddress():
        // SnapControlClient defaults a bare address to https://, but MockSnapService's control
        // server only speaks plain HTTP.
        System.setProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE, snapService.getControlUrl());
      } else {
        snapService = null;
      }

      // Initialize segments
      scenario = ScenarioInitializer.init(topo, this);
    } catch (RuntimeException | Error e) {
      // Without this, servers started before the failure would keep their ports and make every
      // later test in this JVM fail, since close() is never called for a failed constructor.
      close();
      throw e;
    }
  }

  public void startBorderRouters() {
    Map<Long, AsInfo> allAsInfos =
        scenario.createAsInfos().stream().collect(Collectors.toMap(AsInfo::getIsdAs, as -> as));

    for (AsInfo asInfoLocal : allAsInfos.values()) {
      for (AsInfo.BorderRouter br : asInfoLocal.getBorderRouters()) {
        for (AsInfo.BorderRouterInterface brIf : br.getInterfaces()) {
          AsInfo.BorderRouterInterface remoteInterface = brIf.getRemoteInterface();
          if (remoteInterface == null) {
            throw new IllegalStateException(
                "No remote interface for AS " + asInfoLocal.getIsdAs() + " if " + brIf.id);
          }

          String remote = remoteInterface.getBorderRouter().getInternalAddress();
          int remoteId = remoteInterface.id;
          InetSocketAddress bind1 = IPHelper.toInetSocketAddress(br.getInternalAddress());
          InetSocketAddress bind2 = IPHelper.toInetSocketAddress(remote);
          if (bind1.getPort() < bind2.getPort()) {
            routers.add(bind1, bind2, brIf.id, remoteId);
          }
        }
      }
    }

    routers.start();
  }

  public void reset() {
    routers.getAndResetForwardCounters();
    controlServices.forEach(MockControlServer::clearSegments);
    controlServices.forEach(MockControlServer::getAndResetCallCount);
    pathServices.forEach(MockPathService::clearSegments);
    pathServices.forEach(MockPathService::getAndResetCallCount);
    if (topoServer != null) {
      topoServer.getAndResetCallCount();
    }
  }

  @Override
  public void close() {
    controlServices.forEach(MockControlServer::close);
    controlServices.clear();
    pathServices.forEach(MockPathService::close);
    pathServices.clear();
    if (topoServer != null) {
      topoServer.close();
    }
    if (snapService != null) {
      snapService.close();
    }
    DNSUtil.clear();
    System.clearProperty(Constants.PROPERTY_BOOTSTRAP_TOPO_FILE);
    System.clearProperty(Constants.PROPERTY_BOOTSTRAP_PATH_SERVICE);
    System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_KEY);
    System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
    // Defensive clean up
    ScionService.closeDefault();

    routers.stop();
  }

  public MockBootstrapServer getTopoServer() {
    return topoServer;
  }

  /**
   * Makes the next service bootstrap obtain its SNAP token from {@code aaService} with the API key,
   * instead of using the explicit token that {@link #startSnap} configures.
   */
  public void useSnapApiKey(MockSnapApiTokenService aaService) {
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN);
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE, aaService.getBaseUrl());
    System.setProperty(Constants.PROPERTY_SNAP_AUTH_KEY, MockSnapApiTokenService.API_KEY);
  }

  /** Non-null only after {@link #startSnap}. */
  public MockSnapService getSnapService() {
    return snapService;
  }

  public List<MockBorderRouter> getBorderRouters() {
    return routers.getBorderRouters();
  }

  public MockControlServer getControlServer() {
    return controlServices.get(0);
  }

  public List<MockControlServer> getControlServers() {
    return Collections.unmodifiableList(controlServices);
  }

  public List<MockPathService> getPathServices() {
    return pathServices;
  }

  public MockPathService getPathService() {
    return pathServices.get(0);
  }

  public void addResponse(
      long srcIA, boolean srcIsCore, long dstIA, boolean dstIsCore, Seg.SegmentsResponse response) {
    controlServices.forEach(c -> c.addResponse(srcIA, srcIsCore, dstIA, dstIsCore, response));
    pathServices.forEach(p -> p.addResponse(srcIA, srcIsCore, dstIA, dstIsCore, response));
  }
}
