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
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Constants;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.proto.snap.aa.AuthServiceOuterClass;
import org.scion.jpan.testutil.MockSnapApiTokenService;

class AAClientTest {

  @Test
  void fetch_withoutDiscoveryUrl_discoveryUrlIsNull() throws IOException {
    try (MockSnapApiTokenService aaService = MockSnapApiTokenService.start()) {
      AAClient.Result result =
          AAClient.fetch(MockSnapApiTokenService.API_KEY, aaService.getBaseUrl());

      assertEquals(MockSnapApiTokenService.SNAP_TOKEN, result.snapToken);
      assertNull(result.endhostApiDiscoveryUrl);
    }
  }

  @Test
  void fetch_plainHttp_isRefused() {
    // Before, the API key was sent in cleartext.
    Exception e =
        assertThrows(
            ScionRuntimeException.class,
            () -> AAClient.fetch(MockSnapApiTokenService.API_KEY, "http://auth.example.net"));
    assertTrue(e.getMessage().contains("https"), e.getMessage());
  }

  @Test
  void fetch_redirect_isNotFollowed() throws IOException {
    try (MockWebServer server = new MockWebServer();
        MockWebServer target = new MockWebServer()) {
      server.enqueue(
          new MockResponse().setResponseCode(307).addHeader("Location", target.url("/x")));
      // Before, OkHttp re-sent the request (with the API key) to the new location.
      assertThrows(
          ScionRuntimeException.class,
          () -> AAClient.fetch(MockSnapApiTokenService.API_KEY, server.url("/").toString()));
      assertEquals(0, target.getRequestCount());
    }
  }

  @Test
  void fetch_slowServer_timesOut() throws IOException {
    System.setProperty(Constants.PROPERTY_CONTROL_PLANE_TIMEOUT_MS, "200");
    try (MockSnapApiTokenService aaService = MockSnapApiTokenService.start()) {
      aaService.setResponseDelayMillis(3000);
      long start = System.nanoTime();
      // Before, OkHttp had no overall call timeout.
      assertThrows(
          ScionRuntimeException.class,
          () -> AAClient.fetch(MockSnapApiTokenService.API_KEY, aaService.getBaseUrl()));
      assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(2000));
    } finally {
      System.clearProperty(Constants.PROPERTY_CONTROL_PLANE_TIMEOUT_MS);
    }
  }

  @Test
  void fetch_withDiscoveryUrl_returnsIt() throws IOException {
    String discoveryUrl = "https://discovery.example.com:5001";
    try (MockSnapApiTokenService aaService = MockSnapApiTokenService.start(discoveryUrl)) {
      AAClient.Result result =
          AAClient.fetch(MockSnapApiTokenService.API_KEY, aaService.getBaseUrl());

      assertEquals(MockSnapApiTokenService.SNAP_TOKEN, result.snapToken);
      assertEquals(discoveryUrl, result.endhostApiDiscoveryUrl);
    }
  }

  @Test
  void fetch_responseWithoutToken_throws() throws IOException {
    try (MockWebServer server = new MockWebServer()) {
      byte[] body =
          AuthServiceOuterClass.AuthenticateByKeyResponse.getDefaultInstance().toByteArray();
      server.enqueue(
          new MockResponse()
              .addHeader("Content-Type", "application/proto")
              .setBody(new Buffer().write(body)));
      server.start();
      String url = "http://127.0.0.1:" + server.getPort();

      assertThrows(ScionRuntimeException.class, () -> AAClient.fetch("key", url));
    }
  }
}
