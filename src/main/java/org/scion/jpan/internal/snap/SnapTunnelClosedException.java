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

import java.nio.channels.ClosedChannelException;

/**
 * Thrown by every operation on a SNAP tunnel that has been closed for good because an expired
 * session could not be re-established. The cause is the handshake failure that closed the tunnel.
 */
public class SnapTunnelClosedException extends ClosedChannelException {

  SnapTunnelClosedException(Throwable cause) {
    initCause(cause);
  }

  @Override
  public String getMessage() {
    return "SNAP tunnel closed: session could not be re-established";
  }
}
