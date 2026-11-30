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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ReplayWindowTest {

  private static final long N = ReplayWindow.WINDOW_BITS;

  private static void accept(ReplayWindow w, long counter) {
    assertTrue(w.willAccept(counter), "willAccept " + counter);
    assertTrue(w.markReceived(counter), "markReceived " + counter);
  }

  private static void reject(ReplayWindow w, long counter) {
    assertFalse(w.willAccept(counter), "willAccept " + counter);
    assertFalse(w.markReceived(counter), "markReceived " + counter);
  }

  @Test
  void inOrder() {
    ReplayWindow w = new ReplayWindow();
    for (long i = 0; i < 3 * N; i++) {
      accept(w, i);
      reject(w, i);
    }
  }

  @Test
  void outOfOrderWithinWindow() {
    ReplayWindow w = new ReplayWindow();
    accept(w, 0);
    accept(w, 1);
    accept(w, 63);
    accept(w, 15);
    reject(w, 15);
    accept(w, 2);
    accept(w, 62);
    reject(w, 62);
    reject(w, 63);
  }

  @Test
  void duplicates() {
    ReplayWindow w = new ReplayWindow();
    accept(w, 5);
    reject(w, 5);
    accept(w, 3);
    reject(w, 3);
    accept(w, 4);
    reject(w, 4);
    reject(w, 5);
  }

  @Test
  void tooOld() {
    ReplayWindow w = new ReplayWindow();
    accept(w, 0);
    accept(w, N + 10);
    // next == N + 11: 11 is the oldest counter still inside the window
    accept(w, 11);
    reject(w, 10);
    reject(w, 0);
    reject(w, 1);
  }

  @Test
  void largeJump() {
    ReplayWindow w = new ReplayWindow();
    for (long i = 0; i < 100; i++) {
      accept(w, i);
    }
    // Jump by more than a window: bitmap must be cleared, so old aliasing bits do not block.
    long jump = 5 * N + 7;
    accept(w, jump);
    reject(w, jump);
    accept(w, jump - 1);
    accept(w, jump - N + 1);
    reject(w, 99);
    // Jump by less than a window: skipped counters (aliasing old bits) must be accepted.
    long next = jump + N / 2;
    accept(w, next);
    for (long i = jump + 1; i < next; i++) {
      assertTrue(w.willAccept(i), "skipped counter " + i);
    }
    accept(w, jump + 1);
    reject(w, jump + 1);
  }

  @Test
  void maxCounter() {
    ReplayWindow w = new ReplayWindow();
    long last = ReplayWindow.REJECT_AFTER_MESSAGES - 1;
    // Counters are unsigned: 2^64 - 1 and REJECT_AFTER_MESSAGES are rejected outright.
    reject(w, ReplayWindow.REJECT_AFTER_MESSAGES);
    reject(w, -1L);
    // 2^63 (negative as a signed long) is a valid counter.
    accept(w, Long.MIN_VALUE);
    accept(w, Long.MAX_VALUE); // 2^63 - 1 is just behind 2^63 (unsigned), still in the window
    reject(w, Long.MAX_VALUE);
    reject(w, 1L << 62); // far behind 2^63
    accept(w, last);
    reject(w, last);
    accept(w, last - 1);
    reject(w, ReplayWindow.REJECT_AFTER_MESSAGES);
    reject(w, -1L);
  }

  @Test
  void reset() {
    ReplayWindow w = new ReplayWindow();
    accept(w, 0);
    accept(w, 1000);
    w.reset();
    accept(w, 0);
    accept(w, 1);
  }

  @Test
  void willAcceptDoesNotMark() {
    ReplayWindow w = new ReplayWindow();
    assertTrue(w.willAccept(7));
    assertTrue(w.willAccept(7));
    accept(w, 7);
    reject(w, 7);
  }
}
