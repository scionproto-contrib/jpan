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

package org.scion.jpan.internal.util;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.internal.util.Config.UnderlayType;

/** Parsing of the underlay mode: "udp", "snap" or "auto". */
class ConfigTest {

  @AfterEach
  void afterEach() {
    System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
  }

  @Test
  void underlayMode_default_isUdp() {
    assertEquals(Collections.singletonList(UnderlayType.UDP), Config.getUnderlayTypes());
    assertFalse(Config.isUnderlaySnapOnly());
  }

  @Test
  void underlayMode_snap_isSnapOnly() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
    assertEquals(Collections.singletonList(UnderlayType.SNAP), Config.getUnderlayTypes());
    assertTrue(Config.isUnderlaySnapOnly());
  }

  @Test
  void underlayMode_auto_isSnapThenUdp() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "auto");
    assertEquals(Arrays.asList(UnderlayType.SNAP, UnderlayType.UDP), Config.getUnderlayTypes());
    assertFalse(Config.isUnderlaySnapOnly());
  }

  @Test
  void underlayMode_whitespaceAndCase_areIgnored() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, " Auto ");
    assertEquals(Arrays.asList(UnderlayType.SNAP, UnderlayType.UDP), Config.getUnderlayTypes());
    assertEquals("auto", Config.getUnderlayMode());
  }

  @Test
  void underlayMode_unknown_throws() {
    for (String mode : new String[] {"snapp", "snap;udp", "udp;snap", ""}) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, mode);
      Exception e = assertThrows(UnsupportedOperationException.class, Config::getUnderlayTypes);
      assertTrue(e.getMessage().contains(Constants.PROPERTY_UNDERLAY_MODE), e.getMessage());
      assertThrows(UnsupportedOperationException.class, Config::isUnderlaySnapOnly, mode);
    }
  }
}
