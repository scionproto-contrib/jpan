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

import java.security.SecureRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.scion.jpan.ScionRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The client's static identity: a key pair that is generated once and reused across re-handshakes
 * and re-registrations, and the PSK share that the SNAP control plane returns when the public key
 * is registered. Like the Rust client's {@code SnapTunEndpoint}, all tunnels to a SNAP data plane
 * share one identity (see {@link SnapDataPlane}), so it is registered only once.
 *
 * <p>Without a control client, nothing is registered and the PSK is all zeros.
 */
final class SnapIdentity {

  private static final Logger log = LoggerFactory.getLogger(SnapIdentity.class);

  /** Exponential backoff for registration: 1s, 1.2s, 1.44s, ..., at most 20s. */
  static final long REGISTRATION_MIN_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(1);

  private static final long REGISTRATION_MAX_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(20);
  private static final double REGISTRATION_BACKOFF_FACTOR = 1.2;

  /** The Rust client uses half of its 10 attempts for the initial registration. */
  static final int REGISTRATION_MAX_ATTEMPTS = 5;

  // How often a caller waiting for another caller's registration checks its cancel latch.
  private static final long LOCK_POLL_MILLIS = 50;

  final X25519PrivateKeyParameters staticPrivate;
  final byte[] staticPublic;
  private final SnapControlClient controlClient;
  private final long registrationMinDelayMillis;
  private final Runnable tokenRenewalListener = this::onTokenRenewed;
  // Serializes registrations; see ensureRegistered().
  private final ReentrantLock registrationLock = new ReentrantLock();
  private volatile boolean closed;
  // PSK share from the last registration; null until registered. Replaced after a token renewal,
  // see onTokenRenewed().
  private volatile byte[] presharedKey;
  // Whether the token was renewed since the last successful registration, i.e. the registration
  // should be repeated with the new token: a re-registration failed, or the token was renewed
  // while the first registration was in progress. See ensureRegistered().
  private volatile boolean registrationStale;

  /**
   * @param controlClient the client for registering the identity; {@code null} if there is none.
   */
  SnapIdentity(SnapControlClient controlClient) {
    this(controlClient, REGISTRATION_MIN_DELAY_MILLIS);
  }

  /** For testing: with a shorter registration backoff. */
  SnapIdentity(SnapControlClient controlClient, long registrationMinDelayMillis) {
    this.controlClient = controlClient;
    this.registrationMinDelayMillis = registrationMinDelayMillis;
    this.staticPrivate = new X25519PrivateKeyParameters(new SecureRandom());
    this.staticPublic = staticPrivate.generatePublicKey().getEncoded();
    if (controlClient != null) {
      // Like the Rust client: re-register the identity after every token renewal.
      controlClient.getTokenSource().addRenewalListener(tokenRenewalListener);
    }
  }

  /** Stops re-registering after token renewals. */
  void close() {
    closed = true;
    if (controlClient != null) {
      controlClient.getTokenSource().removeRenewalListener(tokenRenewalListener);
    }
  }

  /**
   * Registers the identity if it is not registered yet. Like the Rust client, every failure is
   * retried with exponential backoff. Concurrent callers (other tunnels) wait until it is done, or
   * until their {@code cancel} is counted down.
   *
   * <p>If the identity is registered, but the registration is stale (see {@link #onTokenRenewed}),
   * it is re-registered once, without backoff. If that fails, the current PSK is kept and the next
   * call tries again.
   *
   * @param cancel ends the backoff between attempts (or the wait for another caller) as soon as it
   *     is counted down
   * @return {@code true} if registered, {@code false} if {@code cancel} was counted down first.
   * @throws SnapHandshakeException if the registration failed {@code REGISTRATION_MAX_ATTEMPTS}
   *     times.
   * @throws InterruptedException if the thread was interrupted during the backoff or the wait.
   */
  boolean ensureRegistered(CountDownLatch cancel)
      throws SnapHandshakeException, InterruptedException {
    // Not `synchronized`: a tunnel waiting here for another tunnel's registration (which may take a
    // whole backoff) must still end the wait when it is closed or interrupted.
    while (!registrationLock.tryLock(LOCK_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
      if (cancel.getCount() == 0) {
        return false;
      }
    }
    try {
      return ensureRegisteredLocked(cancel);
    } finally {
      registrationLock.unlock();
    }
  }

  private boolean ensureRegisteredLocked(CountDownLatch cancel)
      throws SnapHandshakeException, InterruptedException {
    if (controlClient == null) {
      if (presharedKey == null) {
        presharedKey = new byte[32];
      }
      return true;
    }
    if (presharedKey != null) {
      if (registrationStale) {
        reRegister("stale registration");
      }
      return true;
    }
    long delayMillis = registrationMinDelayMillis;
    for (int attempt = 1; ; attempt++) {
      try {
        // A token renewal during the call marks the registration stale again.
        registrationStale = false;
        presharedKey = controlClient.registerSnapTunIdentity(staticPublic);
        log.debug("Registered identity");
        return true;
      } catch (ScionRuntimeException e) {
        if (attempt >= REGISTRATION_MAX_ATTEMPTS) {
          throw new SnapHandshakeException(
              "SNAP identity registration failed after " + attempt + " attempts", false, e);
        }
        log.warn(
            "SNAP identity registration failed (attempt {}), retrying in {}ms: {}",
            attempt,
            delayMillis,
            e.getMessage());
      }
      // Unlike Thread.sleep(), this returns as soon as `cancel` is counted down.
      if (cancel.await(delayMillis, TimeUnit.MILLISECONDS)) {
        return false;
      }
      delayMillis =
          Math.min(
              (long) (delayMillis * REGISTRATION_BACKOFF_FACTOR), REGISTRATION_MAX_DELAY_MILLIS);
    }
  }

  /**
   * @return the PSK share of the last registration; only valid after {@link #ensureRegistered}.
   */
  byte[] presharedKey() {
    return presharedKey;
  }

  /**
   * Called (on the token source's thread) after the SNAP token has been renewed: re-registers the
   * (unchanged) static identity with the new token so that the registration on the SNAP control
   * plane stays valid.
   *
   * <p>If that fails, or if the first registration is still in progress (it may use the old token),
   * the registration is marked stale and {@link #ensureRegistered}, which runs before every
   * handshake, repeats it.
   *
   * <p>This deliberately does not take the registration lock: {@link #ensureRegistered} may hold it
   * during a whole backoff and must not delay (or be delayed by) the token source's thread. Only
   * the PSK changes, and it is replaced atomically. If this races with a re-registration in {@link
   * #ensureRegistered}, the worst case is one registration too many.
   */
  private void onTokenRenewed() {
    if (closed) {
      return;
    }
    if (presharedKey == null) {
      // Not registered yet, or the first registration is in progress with the old token.
      registrationStale = true;
      return;
    }
    reRegister("token renewal");
  }

  /** Registers again with the current token; on failure, marks the registration stale. */
  private void reRegister(String reason) {
    registrationStale = false;
    try {
      presharedKey = controlClient.registerSnapTunIdentity(staticPublic);
      log.debug("Re-registered identity after {}", reason);
    } catch (RuntimeException e) {
      registrationStale = true;
      log.warn("Re-registering identity after {} failed: {}", reason, e.toString());
    }
  }

  /** For testing. */
  boolean isRegistrationStale() {
    return registrationStale;
  }
}
