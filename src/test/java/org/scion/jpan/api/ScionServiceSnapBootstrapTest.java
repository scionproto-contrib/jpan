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

package org.scion.jpan.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.PackageVisibilityHelper;
import org.scion.jpan.Scion;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionService;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.MockSnapService;

/** Bootstrapping a {@link ScionService} with SNAP configuration. */
class ScionServiceSnapBootstrapTest {

  @AfterEach
  void afterEach() {
    Scion.closeDefault();
    System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
    System.clearProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN);
    System.clearProperty(Constants.PROPERTY_SNAP_CONTROL_PLANE);
  }

  @Test
  void snapMode_withoutPathService_failsAtServiceCreation() {
    // Only the path service advertises a SNAP data plane, so a service bootstrapped from a topology
    // file can never use SNAP. That must fail when creating the service, not when opening a
    // channel.
    try (MockNetwork2 nw = MockNetwork2.start(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
      Exception e = assertThrows(ScionRuntimeException.class, Scion::defaultService);
      assertTrue(e.getMessage().contains("BOOTSTRAP_TOPO_FILE"), e.getMessage());
    }
  }

  @Test
  void explicitToken_withoutAuthService_isUsed() {
    // MockNetwork2 configures an explicit SNAP token, but no auth service or API key.
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      assertNull(System.getProperty(Constants.PROPERTY_SNAP_AUTH_SERVICE));
      assertNull(System.getProperty(Constants.PROPERTY_SNAP_AUTH_KEY));
      ScionService service = Scion.defaultService();
      assertNotNull(PackageVisibilityHelper.getSnapDataPlaneAddress(service));

      List<String> tokens = nw.getSnapService().getControlRequestTokens();
      assertFalse(tokens.isEmpty());
      for (String token : tokens) {
        assertEquals(MockSnapService.SNAP_TOKEN, token);
      }
    }
  }

  @Test
  void builderToken_takesPrecedenceOverConfiguredToken() {
    try (MockNetwork2 nw = MockNetwork2.startSnap(MockNetwork2.Topology.TINY4B, "ASff00_0_112")) {
      System.setProperty(Constants.PROPERTY_SNAP_AUTH_TOKEN, "configured-token");
      ScionService.Builder<ScionService> builder =
          ScionService.Builder.create().snapApiToken("builder-token");
      ScionService service = PackageVisibilityHelper.bootstrapService(builder);
      try {
        assertNotNull(PackageVisibilityHelper.getSnapDataPlaneAddress(service));
        List<String> tokens = nw.getSnapService().getControlRequestTokens();
        assertFalse(tokens.isEmpty());
        for (String token : tokens) {
          assertEquals("builder-token", token);
        }
      } finally {
        service.close();
      }
    }
  }
}
