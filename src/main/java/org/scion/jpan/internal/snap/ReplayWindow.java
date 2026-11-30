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

import java.util.Arrays;

/**
 * Sliding-window replay filter for WireGuard data packet counters (RFC 6479 style), mirroring
 * {@code ReceivingKeyCounterValidator} in ana-gotatun's {@code noise/session.rs}.
 *
 * <p>Counters are treated as unsigned 64-bit values. A counter is rejected if it was already seen,
 * if it lies more than {@link #WINDOW_BITS} behind the highest counter seen so far, or if it is
 * {@code >=} {@link #REJECT_AFTER_MESSAGES}.
 *
 * <p>Usage: call {@link #willAccept} before decrypting (cheap pre-check), and {@link #markReceived}
 * only AFTER the packet has been successfully authenticated, so that forged packets cannot advance
 * the window. Not thread-safe; callers must synchronize.
 */
class ReplayWindow {

  private static final int WORD_BITS = 64;
  private static final int WORDS = 16; // same as ana-gotatun: tolerates 1024 reordered packets

  /** Size of the window in bits. */
  static final long WINDOW_BITS = (long) WORD_BITS * WORDS;

  /** WireGuard's REJECT_AFTER_MESSAGES = 2^64 - 2^13 - 1 (unsigned). */
  static final long REJECT_AFTER_MESSAGES = -(1L << 13) - 1;

  private final long[] bitmap = new long[WORDS];

  /** One more than the highest counter seen so far (unsigned). */
  private long next;

  /** Forgets all received counters, e.g. when a new session is established. */
  void reset() {
    Arrays.fill(bitmap, 0);
    next = 0;
  }

  /** Returns true if {@code counter} has not been seen yet and is not too old. */
  boolean willAccept(long counter) {
    if (Long.compareUnsigned(counter, REJECT_AFTER_MESSAGES) >= 0) {
      return false;
    }
    if (Long.compareUnsigned(counter, next) >= 0) {
      return true;
    }
    if (isTooOld(counter)) {
      return false;
    }
    return !checkBit(counter);
  }

  /**
   * Marks {@code counter} as received. Must only be called after the packet was successfully
   * authenticated.
   *
   * @return false if the counter must be rejected (duplicate, too old or too large)
   */
  boolean markReceived(long counter) {
    if (Long.compareUnsigned(counter, REJECT_AFTER_MESSAGES) >= 0) {
      return false;
    }
    if (isTooOld(counter)) {
      return false;
    }
    if (counter == next) {
      // Common case: in-order packet.
      setBit(counter);
      next++;
      return true;
    }
    if (Long.compareUnsigned(counter, next) < 0) {
      // Out of order, but within the window.
      if (checkBit(counter)) {
        return false;
      }
      setBit(counter);
      return true;
    }
    // Counter jumped ahead: clear the bits of the skipped counters (they may be reused from
    // counters one window ago).
    if (Long.compareUnsigned(counter - next, WINDOW_BITS) >= 0) {
      Arrays.fill(bitmap, 0);
    } else {
      for (long i = next; i != counter; i++) {
        clearBit(i);
      }
    }
    setBit(counter);
    next = counter + 1;
    return true;
  }

  private boolean isTooOld(long counter) {
    // counter + WINDOW_BITS cannot overflow because counter < REJECT_AFTER_MESSAGES.
    return Long.compareUnsigned(counter + WINDOW_BITS, next) < 0;
  }

  private void setBit(long counter) {
    int bit = (int) (counter & (WINDOW_BITS - 1));
    bitmap[bit / WORD_BITS] |= 1L << (bit % WORD_BITS);
  }

  private void clearBit(long counter) {
    int bit = (int) (counter & (WINDOW_BITS - 1));
    bitmap[bit / WORD_BITS] &= ~(1L << (bit % WORD_BITS));
  }

  private boolean checkBit(long counter) {
    int bit = (int) (counter & (WINDOW_BITS - 1));
    return (bitmap[bit / WORD_BITS] & (1L << (bit % WORD_BITS))) != 0;
  }
}
