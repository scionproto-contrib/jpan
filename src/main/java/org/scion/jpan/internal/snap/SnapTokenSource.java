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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Source of the SNAP bearer token used for the SNAP control API and the endhost (path service) API.
 * A token source may renew its token over time, so callers should call {@link #getToken()} for
 * every request instead of caching the token.
 *
 * <p>There are two kinds of token sources:
 *
 * <ul>
 *   <li>{@link #ofStatic(String)}: an explicitly configured token, which is never renewed.
 *   <li>{@link #fromApiKey(String, String, String)}: SNAP tokens (JWTs) that are obtained from the
 *       AA service in exchange for an API key and renewed before they expire.
 * </ul>
 *
 * <p>For tokens obtained with an API key, the expiry is taken from the JWT {@code exp} claim (the
 * signature is not verified, the token is opaque to the client). Renewal happens on a background
 * daemon thread shortly before the expiry. If renewal fails, it is retried after a delay. If the
 * token has expired anyway (e.g. after the host was suspended), {@link #getToken()} attempts a
 * synchronous renewal. Tokens without a parseable {@code exp} claim are never renewed.
 */
public final class SnapTokenSource {

  private static final Logger LOG = LoggerFactory.getLogger(SnapTokenSource.class);

  /** Renew this long before expiry (but at most after half of the token's lifetime). */
  static final long REFRESH_THRESHOLD_MILLIS = 60_000;

  static final long DEFAULT_RETRY_DELAY_MILLIS = 5_000;

  // All null/0 for a static token source.
  private final String apiKey;
  private final String serverUrl;
  private final long retryDelayMillis;
  private final ScheduledExecutorService executor;
  private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

  // Guarded by 'this'
  private String token;
  private long expiresAtMillis;
  private long lastAttemptMillis;
  private ScheduledFuture<?> scheduled;
  private boolean closed;

  /**
   * @param token a fixed token, may be {@code null}
   * @return a token source that always returns the given token and never notifies its listeners
   */
  public static SnapTokenSource ofStatic(String token) {
    return new SnapTokenSource(null, null, token, 0);
  }

  /**
   * @param apiKey the API key
   * @param serverUrl the AA service URL
   * @param initialToken a token that has just been obtained with {@link AAClient#fetch}
   * @return a token source that renews the token with the API key before it expires
   */
  public static SnapTokenSource fromApiKey(String apiKey, String serverUrl, String initialToken) {
    return fromApiKey(apiKey, serverUrl, initialToken, DEFAULT_RETRY_DELAY_MILLIS);
  }

  static SnapTokenSource fromApiKey(
      String apiKey, String serverUrl, String initialToken, long retryDelayMillis) {
    return new SnapTokenSource(apiKey, serverUrl, initialToken, retryDelayMillis);
  }

  private SnapTokenSource(
      String apiKey, String serverUrl, String initialToken, long retryDelayMillis) {
    this.apiKey = apiKey;
    this.serverUrl = serverUrl;
    this.retryDelayMillis = retryDelayMillis;
    this.executor =
        apiKey == null
            ? null
            : Executors.newSingleThreadScheduledExecutor(
                r -> {
                  Thread t = new Thread(r, "jpan-snap-token-refresh");
                  t.setDaemon(true);
                  return t;
                });
    synchronized (this) {
      lastAttemptMillis = System.currentTimeMillis();
      setToken(initialToken);
    }
  }

  /**
   * @return the current token, or {@code null} if no token is available.
   */
  public synchronized String getToken() {
    long now = System.currentTimeMillis();
    if (!closed
        && expiresAtMillis > 0
        && now >= expiresAtMillis
        && now - lastAttemptMillis >= retryDelayMillis) {
      LOG.info("SNAP token has expired, renewing synchronously.");
      renew();
    }
    return token;
  }

  /**
   * Registers a listener that is called (on an internal thread) after the token has been renewed.
   * Static token sources never call their listeners.
   */
  public void addRenewalListener(Runnable listener) {
    listeners.add(listener);
  }

  public void removeRenewalListener(Runnable listener) {
    listeners.remove(listener);
  }

  /** Stops any background renewal. */
  public synchronized void close() {
    closed = true;
    listeners.clear();
    if (executor != null) {
      executor.shutdownNow();
    }
  }

  private synchronized void renewFromTimer() {
    if (!closed) {
      renew();
    }
  }

  private synchronized void renew() {
    lastAttemptMillis = System.currentTimeMillis();
    String newToken;
    try {
      newToken = AAClient.fetch(apiKey, serverUrl).snapToken;
    } catch (IOException | RuntimeException e) {
      LOG.warn("Renewing SNAP token failed, retrying in {} ms: {}", retryDelayMillis, e.toString());
      schedule(retryDelayMillis);
      return;
    }
    LOG.debug("Renewed SNAP token.");
    setToken(newToken);
    notifyListeners();
  }

  private void setToken(String newToken) {
    long now = System.currentTimeMillis();
    token = newToken;
    if (executor == null) {
      return; // static token, never renewed
    }
    expiresAtMillis = parseJwtExpiryMillis(newToken);
    if (expiresAtMillis <= 0) {
      LOG.info("SNAP token has no 'exp' claim, it will not be renewed.");
      return;
    }
    long lifetime = expiresAtMillis - now;
    long threshold = Math.min(REFRESH_THRESHOLD_MILLIS, Math.max(0, lifetime / 2));
    schedule(Math.max(0, lifetime - threshold));
  }

  private void schedule(long delayMillis) {
    if (closed) {
      return;
    }
    if (scheduled != null) {
      scheduled.cancel(false);
    }
    try {
      scheduled = executor.schedule(this::renewFromTimer, delayMillis, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      // closed concurrently
    }
  }

  private void notifyListeners() {
    // Listeners are executed outside the lock of this token source to avoid deadlocks.
    try {
      executor.execute(
          () -> {
            for (Runnable listener : listeners) {
              try {
                listener.run();
              } catch (RuntimeException e) {
                LOG.warn("Error in SNAP token renewal listener: {}", e.toString());
              }
            }
          });
    } catch (RejectedExecutionException e) {
      // closed concurrently
    }
  }

  /**
   * Extracts the {@code exp} claim of a JWT without verifying the signature.
   *
   * @return the expiry in milliseconds since epoch or -1 if the token has no parseable {@code exp}
   *     claim.
   */
  static long parseJwtExpiryMillis(String jwt) {
    if (jwt == null) {
      return -1;
    }
    String[] parts = jwt.split("\\.");
    if (parts.length < 2) {
      return -1;
    }
    try {
      byte[] payload = Base64.getUrlDecoder().decode(parts[1]);
      JsonElement json = JsonParser.parseString(new String(payload, StandardCharsets.UTF_8));
      if (!json.isJsonObject()) {
        return -1;
      }
      JsonElement exp = ((JsonObject) json).get("exp");
      if (exp == null || !exp.isJsonPrimitive()) {
        return -1;
      }
      return exp.getAsLong() * 1000L;
    } catch (RuntimeException e) {
      return -1;
    }
  }
}
