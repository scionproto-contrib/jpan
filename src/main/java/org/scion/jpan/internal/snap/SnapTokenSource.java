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

/**
 * Source of the SNAP bearer token used for the SNAP control API and the endhost (path service) API.
 * A token source may renew its token over time, so callers should call {@link #getToken()} for
 * every request instead of caching the token.
 */
public interface SnapTokenSource {

  /**
   * @return the current token, or {@code null} if no token is available.
   */
  String getToken();

  /**
   * Registers a listener that is called (on an internal thread) after the token has been renewed.
   * Static token sources never call their listeners.
   */
  default void addRenewalListener(Runnable listener) {}

  default void removeRenewalListener(Runnable listener) {}

  /** Stops any background renewal. */
  default void close() {}

  /**
   * @param token a fixed token, may be {@code null}
   * @return a token source that always returns the given token
   */
  static SnapTokenSource ofStatic(String token) {
    return () -> token;
  }
}
