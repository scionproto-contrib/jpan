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

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.scion.jpan.testutil.MockSnapApiTokenService;
import org.scion.jpan.testutil.MockSnapService;

class ApiKeySnapTokenSourceTest {

  private static final String KEY = MockSnapApiTokenService.API_KEY;

  @Test
  void parseJwtExpiry() {
    Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
    String header = enc.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
    String payload = enc.encodeToString("{\"exp\":1234567}".getBytes(StandardCharsets.UTF_8));
    assertEquals(1234567000L, ApiKeySnapTokenSource.parseJwtExpiryMillis(header + "." + payload));
    assertEquals(
        1234567000L, ApiKeySnapTokenSource.parseJwtExpiryMillis(header + "." + payload + ".sig"));

    String noExp = enc.encodeToString("{\"sub\":\"x\"}".getBytes(StandardCharsets.UTF_8));
    assertEquals(-1, ApiKeySnapTokenSource.parseJwtExpiryMillis(header + "." + noExp + ".sig"));
    assertEquals(-1, ApiKeySnapTokenSource.parseJwtExpiryMillis("snap_token_from_aa"));
    assertEquals(-1, ApiKeySnapTokenSource.parseJwtExpiryMillis("a.!!!.c"));
    assertEquals(-1, ApiKeySnapTokenSource.parseJwtExpiryMillis(null));
  }

  @Test
  void nonJwtToken_isNotRenewed() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.start()) {
      String initial = AAClient.fetchAll(KEY, aa.getBaseUrl()).snapToken;
      ApiKeySnapTokenSource source = new ApiKeySnapTokenSource(KEY, aa.getBaseUrl(), initial);
      try {
        assertEquals(initial, source.getToken());
        assertEquals(1, aa.getIssuedTokenCount());
      } finally {
        source.close();
      }
    }
  }

  @Test
  void tokenIsRenewedBeforeExpiry_andListenersAreCalled() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(3)) {
      String initial = AAClient.fetchAll(KEY, aa.getBaseUrl()).snapToken;
      ApiKeySnapTokenSource source = new ApiKeySnapTokenSource(KEY, aa.getBaseUrl(), initial);
      AtomicInteger renewals = new AtomicInteger();
      source.addRenewalListener(renewals::incrementAndGet);
      try {
        long expiry = ApiKeySnapTokenSource.parseJwtExpiryMillis(initial);
        assertTrue(waitFor(() -> renewals.get() >= 1, 5000));
        // Renewal must happen before the old token expires
        assertTrue(System.currentTimeMillis() < expiry, "renewed too late");
        String renewed = source.getToken();
        assertNotEquals(initial, renewed);
        assertFalse(MockSnapApiTokenService.isExpiredJwt(renewed));
      } finally {
        source.close();
      }
    }
  }

  @Test
  void controlClient_usesRenewedToken() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(2);
        MockSnapService snap = MockSnapService.start(MockSnapService.ADDRESS)) {
      snap.rejectExpiredJwt();
      String initial = AAClient.fetchAll(KEY, aa.getBaseUrl()).snapToken;
      ApiKeySnapTokenSource source = new ApiKeySnapTokenSource(KEY, aa.getBaseUrl(), initial);
      try {
        SnapControlClient client = SnapControlClient.create(snap.getControlUrl(), source);
        assertNotNull(client.getDataPlaneAddress(true));
        assertEquals(initial, snap.getControlRequestTokens().get(0));

        // Wait until the initial token has expired
        long expiry = ApiKeySnapTokenSource.parseJwtExpiryMillis(initial);
        assertTrue(waitFor(() -> System.currentTimeMillis() > expiry + 200, 5000));
        assertNotNull(client.getDataPlaneAddress(true));
        String used = snap.getControlRequestTokens().get(1);
        assertNotEquals(initial, used);
        assertTrue(aa.getIssuedTokenCount() >= 2);
      } finally {
        source.close();
      }
    }
  }

  @Test
  void renewalFailure_isRetried() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(2)) {
      String initial = AAClient.fetchAll(KEY, aa.getBaseUrl()).snapToken;
      aa.failNextRequests(2);
      ApiKeySnapTokenSource source = new ApiKeySnapTokenSource(KEY, aa.getBaseUrl(), initial, 100);
      try {
        assertTrue(waitFor(() -> aa.getIssuedTokenCount() >= 2, 5000));
        String renewed = source.getToken();
        assertNotEquals(initial, renewed);
        assertFalse(MockSnapApiTokenService.isExpiredJwt(renewed));
      } finally {
        source.close();
      }
    }
  }

  @Test
  void close_stopsRenewal() throws IOException, InterruptedException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(1)) {
      String initial = AAClient.fetchAll(KEY, aa.getBaseUrl()).snapToken;
      ApiKeySnapTokenSource source = new ApiKeySnapTokenSource(KEY, aa.getBaseUrl(), initial);
      source.close();
      Thread.sleep(1500);
      assertEquals(1, aa.getIssuedTokenCount());
      assertEquals(initial, source.getToken());
    }
  }

  @Test
  void staticTokenSource() {
    assertEquals("abc", SnapTokenSource.ofStatic("abc").getToken());
    assertNull(SnapTokenSource.ofStatic(null).getToken());
  }

  private static boolean waitFor(BooleanSupplier condition, long timeoutMillis) {
    long end = System.currentTimeMillis() + timeoutMillis;
    while (System.currentTimeMillis() < end) {
      if (condition.getAsBoolean()) {
        return true;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return condition.getAsBoolean();
  }
}
