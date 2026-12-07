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
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.scion.jpan.testutil.MockSnapApiTokenService;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.TestUtil;

/** Re-registration of the {@link SnapIdentity} after token renewals. */
class SnapIdentityTest {

  private static final String KEY = MockSnapApiTokenService.API_KEY;

  @Test
  void reRegistrationAfterRenewalFails_isRepeatedByNextEnsureRegistered() throws Exception {
    // Tokens are renewed after 1.5 s.
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(3);
        MockSnapService snap = MockSnapService.start(MockSnapService.ADDRESS)) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
      SnapIdentity identity = new SnapIdentity(new SnapControlClient(snap.getControlUrl(), source));
      // Listeners run in order, so this one runs after the identity's.
      AtomicInteger renewals = new AtomicInteger();
      source.addRenewalListener(renewals::incrementAndGet);
      try {
        assertTrue(identity.ensureRegistered(new CountDownLatch(1)));
        assertEquals(1, snap.getRegisterIdentityCallCount());

        snap.failIdentityRegistrations(1);
        TestUtil.waitFor(() -> renewals.get() >= 1, 5000, "token renewal");
        assertEquals(2, snap.getRegisterIdentityCallCount());
        assertTrue(identity.isRegistrationStale());

        // Before, the failed re-registration was never repeated.
        assertTrue(identity.ensureRegistered(new CountDownLatch(1)));
        assertEquals(3, snap.getRegisterIdentityCallCount());
        assertFalse(identity.isRegistrationStale());
        List<String> tokens = snap.getRegisterIdentityTokens();
        assertNotEquals(initial, tokens.get(tokens.size() - 1));

        // Not stale: no further registration.
        assertTrue(identity.ensureRegistered(new CountDownLatch(1)));
        assertEquals(3, snap.getRegisterIdentityCallCount());
      } finally {
        identity.close();
        source.close();
      }
    }
  }

  @Test
  void renewalBeforeFirstRegistration_registersOnlyOnce() throws IOException, InterruptedException {
    try (MockSnapApiTokenService aa = MockSnapApiTokenService.startWithJwt(3);
        MockSnapService snap = MockSnapService.start(MockSnapService.ADDRESS)) {
      String initial = AAClient.fetch(KEY, aa.getBaseUrl()).snapToken;
      SnapTokenSource source = SnapTokenSource.fromApiKey(KEY, aa.getBaseUrl(), initial);
      SnapIdentity identity = new SnapIdentity(new SnapControlClient(snap.getControlUrl(), source));
      AtomicInteger renewals = new AtomicInteger();
      source.addRenewalListener(renewals::incrementAndGet);
      try {
        // Also the case while the first registration is in progress (with the old token).
        TestUtil.waitFor(() -> renewals.get() >= 1, 5000, "token renewal");
        assertTrue(identity.isRegistrationStale());
        assertEquals(0, snap.getRegisterIdentityCallCount());

        assertTrue(identity.ensureRegistered(new CountDownLatch(1)));
        assertEquals(1, snap.getRegisterIdentityCallCount());
        assertFalse(identity.isRegistrationStale());
      } finally {
        identity.close();
        source.close();
      }
    }
  }
}
