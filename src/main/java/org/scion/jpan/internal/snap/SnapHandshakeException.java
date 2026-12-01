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

import java.io.IOException;

/**
 * Thrown when the SNAP tunnel handshake (including the preceding identity registration) could not
 * be completed, e.g. because no handshake response arrived within the retransmission period.
 *
 * <p>Internal: applications only see an {@link IOException}.
 */
final class SnapHandshakeException extends IOException {

  private final boolean permanent;

  SnapHandshakeException(String message, boolean permanent, Throwable cause) {
    super(message, cause);
    this.permanent = permanent;
  }

  /**
   * @return {@code true} if retrying is not expected to help, e.g. because the handshake response
   *     could not be authenticated (wrong key) or the underlay socket has the wrong address family.
   */
  boolean isPermanent() {
    return permanent;
  }
}
