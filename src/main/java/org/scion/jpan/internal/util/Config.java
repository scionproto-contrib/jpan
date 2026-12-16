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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionUtil;

public class Config {

  private Config() {}

  public enum UnderlayType {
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

  /**
   * @return the configured underlay mode: "udp", "snap" or "auto" (not validated)
   */
  public static String getUnderlayMode() {
    return ScionUtil.getPropertyOrEnv(
            PROPERTY_UNDERLAY_MODE, ENV_UNDERLAY_MODE, DEFAULT_UNDERLAY_MODE)
        .trim()
        .toLowerCase(Locale.ROOT);
  }

  /**
   * @return the underlay types that the configured underlay mode allows, in order of preference:
   *     "udp" → UDP, "snap" → SNAP, "auto" → SNAP, then UDP.
   */
  public static List<UnderlayType> getUnderlayTypes() {
    String mode = getUnderlayMode();
    switch (mode) {
      case "udp":
        return Collections.singletonList(UnderlayType.UDP);
      case "snap":
        return Collections.singletonList(UnderlayType.SNAP);
      case "auto":
        return Arrays.asList(UnderlayType.SNAP, UnderlayType.UDP);
      default:
        throw new UnsupportedOperationException(
            "Unknown underlay mode for " + PROPERTY_UNDERLAY_MODE + ": \"" + mode + "\"");
    }
  }

  /** Whether SNAP is the only underlay type, i.e. SNAP is required. */
  public static boolean isUnderlaySnapOnly() {
    return getUnderlayTypes().equals(Collections.singletonList(UnderlayType.SNAP));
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
