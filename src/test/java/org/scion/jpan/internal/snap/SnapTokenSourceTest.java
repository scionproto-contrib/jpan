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
import org.junit.jupiter.api.Test;
import org.scion.jpan.testutil.MockSnapApiTokenService;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.TestUtil;

class SnapTokenSourceTest {

  private static final String KEY = MockSnapApiTokenService.API_KEY;

  @Test
  void parseJwtExpiry() {
    Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
    String header = enc.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
    String payload = enc.encodeToString("{\"exp\":1234567}".getBytes(StandardCharsets.UTF_8));
    assertEquals(1234567000L, SnapTokenSource.parseJwtExpiryMillis(header + "." + payload));
    assertEquals(
        1234567000L, SnapTokenSource.parseJwtExpiryMillis(header + "." + payload + ".sig"));

    String noExp = enc.encodeToString("{\"sub\":\"x\"}".getBytes(StandardCharsets.UTF_8));
    assertEquals(-1, SnapTokenSource.parseJwtExpiryMillis(header + "." + noExp + ".sig"));
    assertEquals(-1, SnapTokenSource.parseJwtExpiryMillis("snap_token_from_aa"));
    assertEquals(-1, SnapTokenSource.parseJwtExpiryMillis("a.!!!.c"));
    assertEquals(-1, SnapTokenSource.parseJwtExpiryMillis(null));
  }

  @Test
  void nonJwtToken_isNotRenewed() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.start()) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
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
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
      AtomicInteger renewals = new AtomicInteger();
      source.addRenewalListener(renewals::incrementAndGet);
      try {
        long expiry = SnapTokenSource.parseJwtExpiryMillis(initial);
        TestUtil.waitFor(() -> renewals.get() >= 1, 5000, "renewal");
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
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
      try {
        SnapControlClient client = new SnapControlClient(snap.getControlUrl(), source);
        assertNotNull(client.getDataPlane());
        assertEquals(initial, snap.getControlRequestTokens().get(0));

        // Wait until the initial token has expired
        long expiry = SnapTokenSource.parseJwtExpiryMillis(initial);
        TestUtil.waitFor(() -> System.currentTimeMillis() > expiry + 200, 5000, "token expiry");
        assertNotNull(client.getDataPlane());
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
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      aa.failNextRequests(2);
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial, 100);
      try {
        // Not aa.getIssuedTokenCount(): the AA service counts a token before the source has it, and
        // getToken() does not wait for a renewal while the current token is valid.
        TestUtil.waitFor(() -> !initial.equals(source.getToken()), 5000, "renewal");
        assertTrue(aa.getIssuedTokenCount() >= 2);
        String renewed = source.getToken();
        assertFalse(MockSnapApiTokenService.isExpiredJwt(renewed));
      } finally {
        source.close();
      }
    }
  }

  @Test
  void rejectedApiKey_isNotRetried() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(0)) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      aa.rejectApiKey();
      int before = aa.getRequestCount();
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial, 50);
      try {
        TestUtil.sleep(500);
        // Before, a rejected key was retried after every retry delay, forever.
        assertEquals(1, aa.getRequestCount() - before);
        // Also getToken() does not retry it, although the token has expired.
        source.getToken();
        assertEquals(1, aa.getRequestCount() - before);
      } finally {
        source.close();
      }
    }
  }

  @Test
  void expiredTokens_areNotRenewedInATightLoop() throws IOException {
    // Every token is already expired when it is issued (lifetime 0, e.g. clock skew).
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(0)) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial, 100);
      try {
        TestUtil.sleep(1000);
        int issued = aa.getIssuedTokenCount();
        // About one renewal per retry delay (100 ms), not one per round trip.
        assertTrue(issued >= 3, "expected retries, got " + issued);
        assertTrue(issued <= 20, "renewing in a tight loop: " + issued + " tokens in 1 s");
      } finally {
        source.close();
      }
    }
  }

  @Test
  void getToken_validToken_doesNotWaitForRenewal() throws IOException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(3)) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      // The background renewal (after ~1.5 s) hangs in a slow AA service.
      aa.setResponseDelayMillis(3000);
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
      try {
        TestUtil.waitFor(() -> aa.getRequestCount() >= 2, 5000, "background renewal");

        long start = System.nanoTime();
        assertEquals(initial, source.getToken());
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < 500, "getToken() waited " + millis + " ms for the renewal");
      } finally {
        source.close();
      }
    }
  }

  @Test
  void close_stopsRenewal() throws IOException, InterruptedException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(1)) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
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
}
