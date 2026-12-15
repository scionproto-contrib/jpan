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
import org.scion.jpan.internal.util.Config.UnderlayMode;

/** Parsing of the underlay mode: an ordered, ';'-separated list of "udp" and "snap". */
class ConfigTest {

  @AfterEach
  void afterEach() {
    System.clearProperty(Constants.PROPERTY_UNDERLAY_MODE);
  }

  @Test
  void underlayMode_default_isUdp() {
    assertEquals(Collections.singletonList(UnderlayMode.UDP), Config.getUnderlayMode());
    assertTrue(Config.isUnderlayUdpAllowed());
    assertFalse(Config.isUnderlaySnapAllowed());
    assertFalse(Config.isUnderlaySnapOnly());
  }

  @Test
  void underlayMode_snap_isSnapOnly() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap");
    assertEquals(Collections.singletonList(UnderlayMode.SNAP), Config.getUnderlayMode());
    assertTrue(Config.isUnderlaySnapAllowed());
    assertFalse(Config.isUnderlayUdpAllowed());
    assertTrue(Config.isUnderlaySnapOnly());
  }

  @Test
  void underlayMode_list_keepsOrder() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;udp");
    assertEquals(Arrays.asList(UnderlayMode.SNAP, UnderlayMode.UDP), Config.getUnderlayMode());
    assertFalse(Config.isUnderlaySnapOnly());

    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp;snap");
    assertEquals(Arrays.asList(UnderlayMode.UDP, UnderlayMode.SNAP), Config.getUnderlayMode());
    assertTrue(Config.isUnderlaySnapAllowed());
    assertTrue(Config.isUnderlayUdpAllowed());
    assertFalse(Config.isUnderlaySnapOnly());
  }

  @Test
  void underlayMode_whitespaceAndCase_areIgnored() {
    // Before, getUnderlayMode() accepted this but isUnderlaySnapAllowed() threw.
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, " SNAP ; Udp ");
    assertEquals(Arrays.asList(UnderlayMode.SNAP, UnderlayMode.UDP), Config.getUnderlayMode());
    assertTrue(Config.isUnderlaySnapAllowed());
    assertTrue(Config.isUnderlayUdpAllowed());
  }

  @Test
  void underlayMode_duplicates_areIgnored() {
    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "snap;snap");
    assertEquals(Collections.singletonList(UnderlayMode.SNAP), Config.getUnderlayMode());
    assertTrue(Config.isUnderlaySnapOnly());

    System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, "udp;snap;udp");
    assertEquals(Arrays.asList(UnderlayMode.UDP, UnderlayMode.SNAP), Config.getUnderlayMode());
  }

  @Test
  void underlayMode_unknown_throws() {
    for (String mode : new String[] {"auto", "snapp", "snap;auto", ";snap"}) {
      System.setProperty(Constants.PROPERTY_UNDERLAY_MODE, mode);
      Exception e = assertThrows(UnsupportedOperationException.class, Config::getUnderlayMode);
      assertTrue(e.getMessage().contains(Constants.PROPERTY_UNDERLAY_MODE), e.getMessage());
      assertThrows(UnsupportedOperationException.class, Config::isUnderlaySnapAllowed, mode);
    }
  }
}
