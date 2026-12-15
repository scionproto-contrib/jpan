// Copyright 2024 ETH Zurich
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

import static org.scion.jpan.Constants.*;

import org.scion.jpan.Constants;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.snap.SnapControlClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class Config {

  private static final Logger LOG = LoggerFactory.getLogger(Config.class.getName());

  private Config() {}

  public enum UnderlayMode {
    UDP,
    SNAP
  }

  public static int getControlPlaneTimeoutMs() {
    double milliSeconds =
        ScionUtil.getPropertyOrEnv(
            PROPERTY_CONTROL_PLANE_TIMEOUT_MS,
            ENV_CONTROL_PLANE_TIMEOUT_MS,
            DEFAULT_CONTROL_PLANE_TIMEOUT_MS);
    return (int) (milliSeconds);
  }

  public static String getPathService() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_BOOTSTRAP_PATH_SERVICE, ENV_BOOTSTRAP_PATH_SERVICE);
  }

  public static List<UnderlayMode> getUnderlayMode() {
    String m =
        ScionUtil.getPropertyOrEnv(PROPERTY_UNDERLAY_MODE, ENV_UNDERLAY_MODE, DEFAULT_UNDERLAY_MODE)
            .toLowerCase();
    String[] entries = m.split(";");
    List<UnderlayMode> result = new ArrayList<>();
    Set<UnderlayMode> set = new HashSet<>();
    for (String entry : entries) {
      String e = entry.trim();
      switch (e) {
        case "udp":
          checkedAdd(UnderlayMode.UDP, m, result, set);
          break;
        case "snap":
          checkedAdd(UnderlayMode.SNAP, m, result, set);
          break;
        default:
          throw new UnsupportedOperationException(
              "Unknown underlay mode for " + PROPERTY_UNDERLAY_MODE + ": \"" + m + "\"");
      }
    }
    return result;
  }

  private static void checkedAdd(
      UnderlayMode mode,
      String message,
      List<UnderlayMode> result,
      Set<UnderlayMode> set) {
    if (set.add(mode)) {
      result.add(mode);
    } else {
      LOG.warn("Duplicate entry in underlay mode config: {}", message);
    }
  }

  private static String getUnderlayString() {
    String m =
        ScionUtil.getPropertyOrEnv(PROPERTY_UNDERLAY_MODE, ENV_UNDERLAY_MODE, DEFAULT_UNDERLAY_MODE)
            .toLowerCase();
    String[] entries = m.split(";");
    for (int i = 0; i < entries.length; i++) {
      String e = entries[i].trim();
      switch (e) {
        case "udp":
        case "snap":
          break;
        default:
          throw new UnsupportedOperationException(
              "Unknown underlay mode for " + PROPERTY_UNDERLAY_MODE + ": \"" + m + "\"");
      }
    }
    return m;
  }

  public static boolean isUnderlaySnapOnly() {
    return getUnderlayString().equals("snap");
  }

  public static boolean isUnderlaySnapAllowed() {
    return getUnderlayString().contains("snap");
  }

  public static boolean isUnderlayUdpAllowed() {
    return getUnderlayString().contains("udp");
  }

  public static String getSnapControlPlaneAddress() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_SNAP_CONTROL_PLANE, ENV_SNAP_CONTROL_PLANE);
  }

  /**
   * Whether a SNAP control service is configured explicitly, see {@link
   * #getSnapControlPlaneAddress()}.
   */
  public static boolean hasSnapControlPlaneAddress() {
    String address = getSnapControlPlaneAddress();
    return address != null && !address.isEmpty();
  }

  public static String getSnapAuthToken() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_SNAP_AUTH_TOKEN, ENV_SNAP_AUTH_TOKEN);
  }

  public static String getSnapAuthKey() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_SNAP_AUTH_KEY, ENV_SNAP_AUTH_KEY);
  }

  public static String getSnapAuthenticationService() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_SNAP_AUTH_SERVICE, ENV_SNAP_AUTH_SERVICE);
  }

  public static String getSnapPathServiceDiscovery() {
    return ScionUtil.getPropertyOrEnv(
        PROPERTY_SNAP_PATH_SERVICE_DISCOVERY, ENV_SNAP_PATH_SERVICE_DISCOVERY);
  }

  public static String getNat() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_NAT, ENV_NAT, DEFAULT_NAT).toUpperCase();
  }

  public static boolean useNatMappingKeepAlive() {
    return ScionUtil.getPropertyOrEnv(
        PROPERTY_NAT_MAPPING_KEEPALIVE, ENV_NAT_MAPPING_KEEPALIVE, DEFAULT_NAT_MAPPING_KEEPALIVE);
  }

  public static int getNatMappingTimeoutMs() {
    double seconds =
        ScionUtil.getPropertyOrEnv(
            PROPERTY_NAT_MAPPING_TIMEOUT, ENV_NAT_MAPPING_TIMEOUT, DEFAULT_NAT_MAPPING_TIMEOUT);
    return (int) (seconds * 1000.);
  }

  public static String getNatStunServer() {
    return ScionUtil.getPropertyOrEnv(PROPERTY_NAT_STUN_SERVER, ENV_NAT_STUN_SERVER);
  }

  public static int getStunTimeoutMs() {
    return ScionUtil.getPropertyOrEnv(
        Constants.PROPERTY_NAT_STUN_TIMEOUT_MS,
        Constants.ENV_NAT_STUN_TIMEOUT_MS,
        Constants.DEFAULT_NAT_STUN_TIMEOUT_MS);
  }

  public static int getPathExpiryMarginSeconds() {
    return ScionUtil.getPropertyOrEnv(
        PROPERTY_PATH_EXPIRY_MARGIN, ENV_PATH_EXPIRY_MARGIN, DEFAULT_PATH_EXPIRY_MARGIN);
  }

  public static int getPathPollingIntervalSeconds() {
    return ScionUtil.getPropertyOrEnv(
        PROPERTY_PATH_POLLING_INTERVAL_SEC,
        ENV_PATH_POLLING_INTERVAL_SEC,
        DEFAULT_PATH_POLLING_INTERVAL);
  }

  public static String getNApiSegmentServiceName() {
    return ScionUtil.getPropertyOrEnv(
        PROPERTY_NAPI_SEGMENT_SERVICE_NAME,
        ENV_NAPI_SEGMENT_SERVICE_NAME,
        DEFAULT_NAPI_SEGMENT_SERVICE_NAME);
  }
}
