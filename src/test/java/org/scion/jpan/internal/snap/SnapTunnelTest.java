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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.util.HashSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.testutil.MockEchoServer;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.TestUtil;

class SnapTunnelTest {

  private MockSnapService mockSnapService;

  @BeforeEach
  void beforeEach() {
    mockSnapService = MockSnapService.start(MockSnapService.ADDRESS);
  }

  @AfterEach
  void afterEach() {
    mockSnapService.close();
  }

  /** No HTTP control client needed for the handshake unless a test says otherwise. */
  private SnapTunnel newSession() {
    return tunnel().build();
  }

  private SnapTunnel.Builder tunnel() {
    return SnapTunnel.builder(
        mockSnapService.getDataplaneAddress(), mockSnapService.getStaticPublicKey());
  }

  /** A tunnel with short retry timings, so that retry tests run fast. */
  private SnapTunnel.Builder fastTunnel() {
    return tunnel().rekeyTimeout(50).rekeyAttemptTime(300).rehandshakeBudget(60_000);
  }

  /** An identity that registers with the mock, with a short registration backoff. */
  private SnapIdentity registeringIdentity(long registrationMinDelayMillis) {
    SnapControlClient client = new SnapControlClient(mockSnapService.getControlUrl(), null);
    return new SnapIdentity(client, registrationMinDelayMillis);
  }

  /** Makes the next ensureConnected() re-handshake by advancing the clock to the session expiry. */
  private static void expireSession(AtomicLong now) {
    now.addAndGet(SnapTunnel.REKEY_AFTER_NANOS);
  }

  @Test
  void sendPacket_returnsScionByteCount_notWireGuardWireSize() throws IOException {
    SnapTunnel session = newSession();

    byte[] scionPacket = new byte[123];
    int sent = session.sendPacket(scionPacket);

    // Must return the number of SCION-level bytes sent, not the WireGuard-encrypted wire size
    // (32 bytes larger, for the data header + AEAD tag): callers like ScionDatagramChannel.send()
    // subtract their own header size from this return value to report "payload bytes sent" to the
    // API user.
    assertEquals(scionPacket.length, sent);
  }

  @Test
  void sendPacket_zeroLengthPacket_returnsZero() throws IOException {
    SnapTunnel session = newSession();

    int sent = session.sendPacket(new byte[0]);

    assertEquals(0, sent);
  }

  @Test
  void receivePacket_decryptsRealDataPacketFromDataPlane() throws IOException {
    // No other SnapTunnel test receives a real post-handshake WireGuard data packet (they only
    // send), so decrypt() is otherwise unexercised. MockSnapService relays every data packet
    // through an internal MockEchoServer by default, letting receivePacket() drive the real
    // AEAD-decrypt path.
    SnapTunnel session = newSession();

    // Triggers the handshake, then sends one data packet so the mock has a peer index to reply to.
    byte[] sent = {1, 2, 3};
    session.sendPacket(sent);

    // Wait for the mock's relayed reply, then read and decrypt it.
    session.awaitReadable(2000);
    ByteBuffer received = ByteBuffer.allocate(1024);
    InetSocketAddress from = session.receivePacket(received);

    assertNotNull(from, "expected a relayed reply from the mock SNAP dataplane");
    received.flip();
    byte[] payload = new byte[received.remaining()];
    received.get(payload);
    assertArrayEquals(sent, payload);
  }

  @Test
  void decrypt_replayedDataPacket_isRejected() throws IOException {
    SnapTunnel session = newSession();
    session.sendPacket(new byte[] {1, 2, 3});
    session.awaitReadable(2000);
    assertNotNull(session.receivePacket(ByteBuffer.allocate(1024)));

    byte[] captured = mockSnapService.getLastDataReply();
    assertNotNull(captured);
    // The packet was already delivered once by receivePacket() above.
    assertNull(session.decrypt(captured), "replayed packet must be rejected");
  }

  @Test
  void receivePacket_replayedDataPacket_isNotDeliveredAgain() throws IOException {
    SnapTunnel session = newSession();
    byte[] sent = {4, 5, 6};
    session.sendPacket(sent);
    session.awaitReadable(2000);
    assertNotNull(session.receivePacket(ByteBuffer.allocate(1024)));

    // An on-path attacker re-injects the captured packet from the dataplane address.
    InetSocketAddress client =
        new InetSocketAddress(
            "127.0.0.1",
            ((InetSocketAddress) session.transportChannel().getLocalAddress()).getPort());
    mockSnapService.sendRawFromDataplane(mockSnapService.getLastDataReply(), client);
    session.awaitReadable(2000);

    // Non-blocking: the replayed packet is read and dropped, nothing else is pending.
    assertNull(session.receivePacket(ByteBuffer.allocate(1024)));

    // Fresh packets are still delivered.
    session.sendPacket(sent);
    session.awaitReadable(2000);
    ByteBuffer received = ByteBuffer.allocate(1024);
    assertNotNull(session.receivePacket(received));
    assertEquals(sent.length, received.position());
  }

  @Test
  void receivePacket_relaysThroughPlainMirrorServer() throws IOException {
    // Unlike the default-echo test above, this proves the mock can be pointed at a *different*
    // plain (non-SNAP) UDP mirror via relayTo(): the mock decrypts what the client sent, forwards
    // the plaintext verbatim to that mirror, and re-encrypts whatever it sends back -- so the
    // bytes received here must match exactly what was sent, not a fixed constant.
    try (MockEchoServer mirror = MockEchoServer.start()) {
      mockSnapService.relayTo(mirror.getAddress());

      SnapTunnel session = newSession();

      byte[] sent = {9, 8, 7, 6, 5};
      session.sendPacket(sent);

      session.awaitReadable(2000);
      ByteBuffer received = ByteBuffer.allocate(1024);
      InetSocketAddress from = session.receivePacket(received);

      assertNotNull(from, "expected a relayed reply via the mirror server");
      received.flip();
      byte[] payload = new byte[received.remaining()];
      received.get(payload);
      assertArrayEquals(sent, payload);
    }
  }

  @Test
  void receivePacket_payloadLargerThanBuffer_isDropped() throws IOException {
    // A packet that does not fit into the receive buffer must not abort receive(): any remote
    // sender could otherwise make receive() throw. The packet is dropped and the next packet that
    // fits is returned.
    SnapTunnel session = newSession();
    session.configureBlocking(true);

    session.sendPacket(new byte[100]); // the default echo relays back exactly these 100 bytes
    byte[] small = {1, 2, 3, 4, 5};
    session.sendPacket(small);

    ByteBuffer buffer = ByteBuffer.allocate(50);
    assertNotNull(session.receivePacket(buffer));
    buffer.flip();
    byte[] received = new byte[buffer.remaining()];
    buffer.get(received);
    assertArrayEquals(small, received);
  }

  @Test
  void receivePacket_payloadLargerThanBuffer_nonBlocking_returnsNull() throws IOException {
    SnapTunnel session = newSession();

    session.sendPacket(new byte[100]); // the default echo relays back exactly these 100 bytes
    session.awaitReadable(2000);

    ByteBuffer tooSmall = ByteBuffer.allocate(50);
    assertNull(session.receivePacket(tooSmall));
    assertEquals(0, tooSmall.position(), "buffer must be untouched when the packet is dropped");
  }

  @Test
  void ensureConnected_ipv6BoundChannel_failsFastInsteadOfTimingOut() {
    // An explicit INET6 channel is guaranteed to end up bound to an IPv6 local address (unlike a
    // family-unspecified DatagramChannel.open(), whose resolved family is platform-dependent),
    // while still being able to send() to the mock's IPv4 dataplane address without throwing --
    // JDK INET6 channels are dual-stack-capable. This deterministically reproduces the
    // address-family mismatch a caller-supplied channel can trigger, without depending on a
    // particular platform's default channel family.
    DatagramChannel ipv6Channel;
    try {
      ipv6Channel = DatagramChannel.open(StandardProtocolFamily.INET6);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    SnapTunnel session = tunnel().underlay(ipv6Channel).build();

    long startNanos = System.nanoTime();
    SnapHandshakeException ex =
        assertThrows(SnapHandshakeException.class, () -> session.sendPacket(new byte[] {1, 2, 3}));
    assertTrue(ex.isPermanent());
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

    assertTrue(ex.getMessage().contains("IPv4"), "unexpected message: " + ex.getMessage());
    // The response from the IPv4-only mock never matches on an IPv6-bound socket, so this must
    // fail fast rather than only after the handshake-response timeout.
    assertTrue(elapsedMs < 2000, "expected a fast failure, took " + elapsedMs + "ms");
  }

  @Test
  void receivePacket_blockingMode_waitsForDataInsteadOfReturningNull() throws Exception {
    SnapTunnel session = newSession();
    session.configureBlocking(true);
    assertTrue(session.isBlocking());

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      // Nothing has been sent yet, so this call must block (not return null) until data arrives.
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));

      // Give the background thread a moment to actually enter the blocking wait before triggering
      // the handshake + send (which the mock echoes back) from this thread.
      TestUtil.sleep(100);
      byte[] sent = {7, 7, 7};
      session.sendPacket(sent);

      InetSocketAddress from = future.get(5, TimeUnit.SECONDS);
      assertNotNull(from, "expected the blocked receivePacket() to unblock with the echoed reply");
      buffer.flip();
      byte[] received = new byte[buffer.remaining()];
      buffer.get(received);
      assertArrayEquals(sent, received);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void receivePacket_blockingMode_doesNotBlockConcurrentSendPacket() throws Exception {
    // receivePacket() must not hold a lock for its whole (potentially indefinite) blocking
    // duration, or a blocked reader thread would starve a concurrent writer thread -- unlike a
    // real (blocking) DatagramChannel, which allows one concurrent reader and one concurrent
    // writer.
    SnapTunnel session = newSession();
    session.configureBlocking(true);
    session.ensureConnected();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      TestUtil.sleep(100); // let it actually enter the blocking wait

      long startNanos = System.nanoTime();
      session.sendPacket(new byte[] {4, 5, 6});
      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
      assertTrue(
          elapsedMs < 1000,
          "sendPacket() was blocked by a concurrent blocking receivePacket(): took "
              + elapsedMs
              + "ms");

      // The blocked receive should also unblock once the mock echoes the sent packet back.
      InetSocketAddress from = future.get(5, TimeUnit.SECONDS);
      assertNotNull(from);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void receivePacket_concurrentReceivers_eachPacketDeliveredOnce() throws Exception {
    // Concurrent receivers share the tunnel's receive buffer; no packet may be lost, corrupted or
    // delivered twice.
    SnapTunnel session = newSession();
    session.configureBlocking(true);
    session.ensureConnected();
    int packets = 200;
    int threads = 4;
    ConcurrentLinkedQueue<Integer> received = new ConcurrentLinkedQueue<>();
    CountDownLatch done = new CountDownLatch(packets);
    Callable<Void> receiver =
        () -> {
          ByteBuffer buffer = ByteBuffer.allocate(64);
          while (true) {
            buffer.clear();
            session.receivePacket(buffer);
            buffer.flip();
            received.add(buffer.getInt());
            done.countDown();
          }
        };
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int i = 0; i < threads; i++) {
        pool.submit(receiver);
      }
      for (int i = 0; i < packets; i++) {
        byte[] payload = ByteBuffer.allocate(4).putInt(i).array();
        mockSnapService.sendToClient(mockSnapService.encryptForClient(payload));
      }
      assertTrue(done.await(5, TimeUnit.SECONDS), "received only " + received.size());
      assertEquals(packets, received.size());
      assertEquals(packets, new HashSet<>(received).size());
    } finally {
      session.close(); // ends the receivers
      pool.shutdownNow();
    }
  }

  @Test
  void receivePacket_blockingMode_closeUnblocksImmediately() throws IOException {
    SnapTunnel session = newSession();
    session.configureBlocking(true);
    session.ensureConnected(); // establish first so the background call goes straight into the wait

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      TestUtil.sleep(100); // let the background thread actually enter the blocking wait

      session.close();

      ExecutionException ex =
          assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
      assertInstanceOf(ClosedChannelException.class, ex.getCause());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void keepalive_sentWhenIdle() throws IOException {
    // A receive-only client behind NAT must keep the NAT mapping alive by sending keepalives,
    // like the Rust client's PERSISTENT_KEEPALIVE_SECONDS.
    SnapTunnel session = tunnel().keepaliveInterval(50).build();
    try {
      session.ensureConnected();
      waitForKeepalives(2, 2000);
      assertTrue(mockSnapService.getKeepaliveCount() >= 2);
    } finally {
      session.close();
    }
  }

  @Test
  void keepalive_notSentWhileTrafficFlows() throws IOException {
    SnapTunnel session = tunnel().keepaliveInterval(300).build();
    try {
      session.ensureConnected();
      // Sending more often than the keepalive interval resets the idle timer every time.
      for (int i = 0; i < 15; i++) {
        session.sendPacket(new byte[] {1});
        TestUtil.sleep(50);
      }
      assertEquals(0, mockSnapService.getKeepaliveCount());
      // Once idle, keepalives start.
      waitForKeepalives(1, 2000);
    } finally {
      session.close();
    }
  }

  @Test
  void keepalive_stopsAfterClose() throws IOException {
    SnapTunnel session = tunnel().keepaliveInterval(50).build();
    session.ensureConnected();
    waitForKeepalives(1, 2000);
    session.close();
    TestUtil.sleep(100); // let any in-flight keepalive arrive
    int count = mockSnapService.getKeepaliveCount();
    TestUtil.sleep(300);
    assertEquals(count, mockSnapService.getKeepaliveCount());
  }

  @Test
  void receivePacket_discardsIncomingKeepalive() throws IOException {
    SnapTunnel session = newSession();
    try {
      session.ensureConnected();
      mockSnapService.sendKeepaliveToClient();
      session.awaitReadable(2000);

      ByteBuffer buffer = ByteBuffer.allocate(1024);
      assertNull(session.receivePacket(buffer), "keepalive must not be delivered as a packet");
      assertEquals(0, buffer.position());

      // A real packet after the keepalive is still delivered.
      byte[] sent = {3, 1, 4};
      session.sendPacket(sent);
      session.awaitReadable(2000);
      assertNotNull(session.receivePacket(buffer));
      assertEquals(sent.length, buffer.position());
    } finally {
      session.close();
    }
  }

  @Test
  void keepalive_renewsExpiredSession_withoutApplicationTraffic() throws IOException {
    // A receive-only application never calls sendPacket(), so the keepalive timer must renew the
    // session. Otherwise it keeps sending keepalives with keys the data plane rejects after 180 s.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).keepaliveInterval(50).build();
    try {
      session.ensureConnected();
      assertEquals(1, mockSnapService.getHandshakeInitCount());

      now.addAndGet(SnapTunnel.REKEY_AFTER_NANOS);
      awaitRenewalByTimer(session);

      // Keepalives continue with the new session: the mock only knows the new keys.
      int keepalives = mockSnapService.getKeepaliveCount();
      now.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
      waitForKeepalives(keepalives + 1, 2000);
    } finally {
      session.close();
    }
  }

  @Test
  void keepalive_renewsExpiredSession_whileReceivePacketBlocks() throws Exception {
    // receivePacket() calls ensureConnected() only once, before it blocks. The session must still
    // be renewed, and the blocked receive must get data of the new session.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).keepaliveInterval(50).build();
    session.configureBlocking(true);
    session.ensureConnected();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      Thread.sleep(100); // let it actually enter the blocking wait

      now.addAndGet(SnapTunnel.REKEY_AFTER_NANOS);
      awaitRenewalByTimer(session);

      byte[] payload = {4, 5, 6};
      mockSnapService.sendToClient(mockSnapService.encryptForClient(payload));
      assertNotNull(future.get(5, TimeUnit.SECONDS));
      buffer.flip();
      byte[] received = new byte[buffer.remaining()];
      buffer.get(received);
      assertArrayEquals(payload, received);
    } finally {
      pool.shutdownNow();
      session.close();
    }
  }

  /**
   * Waits until the keepalive timer has renewed the session, i.e. until the mock has answered a
   * second handshake and the client has processed the response.
   */
  private void awaitRenewalByTimer(SnapTunnel session) throws IOException {
    // The mock counts an init when it arrives but counts the handshake only after it has processed
    // the init, just before it sends the response.
    waitFor(() -> mockSnapService.getHandshakeCount() >= 2, 2000, "session renewal");
    // The timer holds the tunnel lock during the whole handshake, so this call blocks until the
    // client has processed the response. The new session is fresh, so it starts no handshake.
    session.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeInitCount());
    assertEquals(2, mockSnapService.getHandshakeCount());
  }

  private static void waitFor(BooleanSupplier condition, long timeoutMillis, String what) {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (!condition.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      TestUtil.sleep(10);
    }
  }

  private void waitForKeepalives(int expected, long timeoutMillis) {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (mockSnapService.getKeepaliveCount() < expected) {
      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError(
            "expected " + expected + " keepalives, got " + mockSnapService.getKeepaliveCount());
      }
      TestUtil.sleep(10);
    }
  }

  @Test
  void rehandshake_whileReceivePacketBlocks_succeeds() throws Exception {
    // A receivePacket() blocked in another thread must not swallow the handshake response (or
    // block the handshake from waiting for it): the re-handshake must succeed quickly and the
    // blocked receive must then deliver data of the new session.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    session.configureBlocking(true);
    session.ensureConnected();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      Thread.sleep(100); // let it actually enter the blocking wait

      expireSession(now);
      long startNanos = System.nanoTime();
      session.ensureConnected();
      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
      assertTrue(elapsedMs < 2000, "re-handshake took " + elapsedMs + "ms");
      assertEquals(2, mockSnapService.getHandshakeCount());

      byte[] sent = {1, 2, 3};
      session.sendPacket(sent); // encrypted with (and echoed via) the new session
      assertNotNull(future.get(5, TimeUnit.SECONDS));
      buffer.flip();
      byte[] received = new byte[buffer.remaining()];
      buffer.get(received);
      assertArrayEquals(sent, received);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void rehandshake_doesNotDropDataQueuedBeforeHandshake() throws Exception {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    session.ensureConnected();

    // A data packet of the current session is waiting on the socket when the re-handshake starts.
    byte[] payload = {5, 6, 7};
    mockSnapService.sendToClient(mockSnapService.encryptForClient(payload));
    session.awaitReadable(2000);

    expireSession(now);
    session.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());

    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertNotNull(session.receivePacket(buffer), "packet received before re-handshake was lost");
    buffer.flip();
    byte[] received = new byte[buffer.remaining()];
    buffer.get(received);
    assertArrayEquals(payload, received);
  }

  @Test
  void rehandshake_packetOfPreviousSessionIsStillDecrypted() throws Exception {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    session.ensureConnected();
    // Encrypted with the first session, but only arrives after the re-handshake (in flight).
    byte[] payload = {8, 9};
    byte[] oldPacket = mockSnapService.encryptForClient(payload);

    expireSession(now);
    session.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());

    mockSnapService.sendToClient(oldPacket);
    session.awaitReadable(2000);
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertNotNull(session.receivePacket(buffer), "packet of previous session was rejected");
    buffer.flip();
    byte[] received = new byte[buffer.remaining()];
    buffer.get(received);
    assertArrayEquals(payload, received);
  }

  @Test
  void rehandshake_previousSessionStillRejectsReplays() throws Exception {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    session.ensureConnected();
    // Two packets of the first session (counters 0 and 1).
    byte[] oldPacket0 = mockSnapService.encryptForClient(new byte[] {1});
    byte[] oldPacket1 = mockSnapService.encryptForClient(new byte[] {2});
    assertNotNull(session.decrypt(oldPacket0));

    expireSession(now);
    session.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());

    // The previous session keeps its replay window.
    assertNull(session.decrypt(oldPacket0), "replay of previous session must be rejected");
    assertNotNull(session.decrypt(oldPacket1), "in-flight packet of previous session lost");
    assertNull(session.decrypt(oldPacket1), "replay of previous session must be rejected");

    // The new session has its own window: counter 0 is accepted once.
    byte[] newPacket0 = mockSnapService.encryptForClient(new byte[] {3});
    assertNotNull(session.decrypt(newPacket0));
    assertNull(session.decrypt(newPacket0), "replay of current session must be rejected");
  }

  @Test
  void ensureConnected_droppedHandshakeInits_retransmitsFreshInit() throws IOException {
    mockSnapService.dropHandshakeInits(2);
    SnapTunnel session = fastTunnel().rekeyAttemptTime(5_000).build();

    session.ensureConnected();

    assertEquals(3, mockSnapService.getHandshakeInitCount());
    assertNotNull(session.localTunnelAddress());
    assertEquals(3, session.sendPacket(new byte[] {1, 2, 3}));
  }

  @Test
  void ensureConnected_noResponse_throwsCheckedExceptionAndRetriesOnNextCall() throws IOException {
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    SnapTunnel session = fastTunnel().build();

    SnapHandshakeException ex =
        assertThrows(SnapHandshakeException.class, () -> session.sendPacket(new byte[] {1}));
    assertFalse(ex.isPermanent());
    assertTrue(
        mockSnapService.getHandshakeInitCount() >= 3,
        "expected retransmissions, got " + mockSnapService.getHandshakeInitCount());
    assertThrows(SnapHandshakeException.class, () -> session.receivePacket(ByteBuffer.allocate(8)));

    // A failed initial connect does not close the tunnel: the next call starts a new handshake.
    mockSnapService.dropHandshakeInits(0);
    assertEquals(1, session.sendPacket(new byte[] {1}));
  }

  @Test
  void ensureConnected_rehandshakeFailsWithinBudget_retriesOnNextCall() throws IOException {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = fastTunnel().nanoClock(now::get).build();
    session.ensureConnected();

    expireSession(now);
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    assertThrows(SnapHandshakeException.class, session::ensureConnected);

    mockSnapService.dropHandshakeInits(0);
    session.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());
    assertEquals(1, session.sendPacket(new byte[] {1}));
  }

  @Test
  void sendPacket_sessionDueForRekey_doesNotWaitAndRenewsInBackground() throws IOException {
    // Like WireGuard, sending continues with the current session while it is renewed.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = fastTunnel().rekeyAttemptTime(5_000).nanoClock(now::get).build();
    try {
      session.ensureConnected();
      expireSession(now);
      mockSnapService.dropHandshakeInits(Integer.MAX_VALUE); // the renewal cannot complete yet

      long startNanos = System.nanoTime();
      assertEquals(1, session.sendPacket(new byte[] {1}));
      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
      assertTrue(elapsedMs < 1000, "sendPacket() waited for the renewal: " + elapsedMs + "ms");

      waitFor(() -> mockSnapService.getHandshakeInitCount() >= 2, 2000, "background renewal");
      mockSnapService.dropHandshakeInits(0);
      waitFor(() -> mockSnapService.getHandshakeCount() >= 2, 2000, "renewed session");
      session.ensureConnected(); // barrier: the renewal holds the tunnel lock until it is done
      assertEquals(1, session.sendPacket(new byte[] {2}));
    } finally {
      session.close();
    }
  }

  @Test
  void sendPacket_sessionPastRejectAfter_handshakesBeforeSending() throws IOException {
    // The data plane rejects a session that is this old, so sending must wait for a new one.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    try {
      session.ensureConnected();
      now.addAndGet(SnapTunnel.REJECT_AFTER_NANOS);

      assertEquals(1, session.sendPacket(new byte[] {1}));
      assertEquals(2, mockSnapService.getHandshakeCount());
    } finally {
      session.close();
    }
  }

  @Test
  void ensureConnected_frozenNanoClock_stillRetransmits() throws IOException {
    // Retransmission timing uses real time, not the (session lifetime) nanoClock that tests freeze.
    mockSnapService.dropHandshakeInits(2);
    SnapTunnel session =
        fastTunnel().rekeyAttemptTime(5_000).nanoClock(() -> 1_000_000_000L).build();
    try {
      session.ensureConnected();
      assertEquals(3, mockSnapService.getHandshakeInitCount());
      assertEquals(1, mockSnapService.getHandshakeCount());
    } finally {
      session.close();
    }
  }

  @Test
  void keepalive_rehandshakeFailsForGood_closesTunnelAndStopsTimer() throws IOException {
    // The keepalive timer renews the expired session. If that fails for good, the tunnel is closed
    // and the timer stops (no more handshake inits or keepalives).
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session =
        fastTunnel().rehandshakeBudget(0).nanoClock(now::get).keepaliveInterval(50).build();
    try {
      session.ensureConnected();
      mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
      now.addAndGet(SnapTunnel.REKEY_AFTER_NANOS);

      waitFor(session::isClosed, 5000, "tunnel closed for good");
      // Initial handshake plus the timer's re-handshake with retransmissions.
      int inits = mockSnapService.getHandshakeInitCount();
      assertTrue(inits >= 3, "expected retransmissions, got " + inits);
      ClosedChannelException ex =
          assertThrows(ClosedChannelException.class, () -> session.sendPacket(new byte[] {1}));
      assertFalse(((SnapHandshakeException) ex.getCause()).isPermanent());

      int keepalives = mockSnapService.getKeepaliveCount();
      TestUtil.sleep(300); // several keepalive intervals
      assertEquals(inits, mockSnapService.getHandshakeInitCount());
      assertEquals(keepalives, mockSnapService.getKeepaliveCount());
    } finally {
      session.close();
    }
  }

  @Test
  void ensureConnected_afterClose_throwsClosedChannelException() throws IOException {
    SnapTunnel session = newSession();
    session.ensureConnected();
    session.close();
    ClosedChannelException ex =
        assertThrows(ClosedChannelException.class, () -> session.sendPacket(new byte[] {1}));
    assertNull(ex.getCause());
  }

  @Test
  void ensureConnected_rehandshakeBudgetExhausted_closesTunnelForGood() throws IOException {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = fastTunnel().rehandshakeBudget(0).nanoClock(now::get).build();
    session.ensureConnected();

    expireSession(now);
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    SnapHandshakeException cause =
        assertThrows(SnapHandshakeException.class, session::ensureConnected);

    // Even though the server would answer now, the tunnel stays closed and fails immediately.
    mockSnapService.dropHandshakeInits(0);
    int initCount = mockSnapService.getHandshakeInitCount();
    ClosedChannelException ex =
        assertThrows(ClosedChannelException.class, () -> session.sendPacket(new byte[] {1}));
    assertSame(cause, ex.getCause());
    assertThrows(ClosedChannelException.class, () -> session.receivePacket(ByteBuffer.allocate(8)));
    assertEquals(initCount, mockSnapService.getHandshakeInitCount());
  }

  @Test
  void ensureConnected_identityRegistrationFails_isRetried() throws IOException {
    mockSnapService.failIdentityRegistrations(2);
    SnapTunnel session = fastTunnel().identity(registeringIdentity(10)).build();

    session.ensureConnected();

    assertEquals(3, mockSnapService.getRegisterIdentityCallCount());
    assertNotNull(session.localTunnelAddress());
  }

  @Test
  void ensureConnected_sharedIdentity_isRegisteredOnlyOnce() throws IOException {
    // Like the Rust client, all tunnels of a service share one identity and one registration.
    SnapIdentity identity = registeringIdentity(10);
    SnapTunnel first = tunnel().identity(identity).build();
    SnapTunnel second = tunnel().identity(identity).build();
    try {
      first.ensureConnected();
      second.ensureConnected();

      assertEquals(1, mockSnapService.getRegisterIdentityCallCount());
      assertEquals(2, mockSnapService.getHandshakeCount());

      // Closing one tunnel does not affect the identity of the other one.
      first.close();
      assertEquals(1, second.sendPacket(new byte[] {1}));
    } finally {
      first.close();
      second.close();
      identity.close();
    }
  }

  @Test
  void ensureConnected_closeDuringRegistrationBackoff_endsBackoffImmediately() throws Exception {
    mockSnapService.failIdentityRegistrations(Integer.MAX_VALUE);
    SnapTunnel session = tunnel().identity(registeringIdentity(60_000)).build();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> future =
          pool.submit(
              () -> {
                session.ensureConnected();
                return null;
              });
      waitFor(() -> mockSnapService.getRegisterIdentityCallCount() >= 1, 5000, "registration");
      session.close();

      // Without the close(), the backoff would last 60 s.
      ExecutionException ex =
          assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
      assertInstanceOf(ClosedChannelException.class, ex.getCause());
      assertEquals(1, mockSnapService.getRegisterIdentityCallCount());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void ensureConnected_identityRegistrationFailsTooOften_throwsCheckedException() {
    mockSnapService.failIdentityRegistrations(Integer.MAX_VALUE);
    SnapTunnel session = fastTunnel().identity(registeringIdentity(10)).build();

    SnapHandshakeException ex =
        assertThrows(SnapHandshakeException.class, () -> session.sendPacket(new byte[] {1}));
    assertInstanceOf(ScionRuntimeException.class, ex.getCause());
    assertEquals(
        SnapIdentity.REGISTRATION_MAX_ATTEMPTS, mockSnapService.getRegisterIdentityCallCount());
    assertEquals(0, mockSnapService.getHandshakeInitCount());
  }

  @Test
  void ensureConnected_underLoad_answersCookieReplyWithMac2() throws IOException {
    // Under load the data plane answers a handshake init without a valid mac2 with a cookie
    // reply and drops it. The client must decrypt the cookie and resend the init with
    // mac2 = MAC(cookie, init[0:offsetof(mac2)]); otherwise the handshake times out.
    mockSnapService.setUnderLoad(true);
    SnapTunnel session = newSession();

    long startNanos = System.nanoTime();
    session.ensureConnected();
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

    assertNotNull(session.localTunnelAddress());
    assertEquals(1, mockSnapService.getCookieReplyCount());
    assertTrue(elapsedMs < 2000, "expected an immediate retry, took " + elapsedMs + "ms");

    // The tunnel is usable afterwards.
    byte[] sent = {4, 2};
    session.sendPacket(sent);
    session.awaitReadable(2000);
    ByteBuffer received = ByteBuffer.allocate(1024);
    assertNotNull(session.receivePacket(received));
    received.flip();
    byte[] payload = new byte[received.remaining()];
    received.get(payload);
    assertArrayEquals(sent, payload);
  }

  @Test
  void rehandshake_underLoad_whileReceivePacketBlocks_answersCookieReply() throws Exception {
    // The cookie reply may be read by a receivePacket() blocked in another thread. It must be
    // handed to the handshake, which then resends the init with mac2.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    session.configureBlocking(true);
    session.ensureConnected();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      Thread.sleep(100); // let it actually enter the blocking wait

      mockSnapService.setUnderLoad(true);
      expireSession(now);
      long startNanos = System.nanoTime();
      session.ensureConnected();
      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
      assertTrue(elapsedMs < 2000, "re-handshake took " + elapsedMs + "ms");
      assertEquals(1, mockSnapService.getCookieReplyCount());
      assertEquals(3, mockSnapService.getHandshakeInitCount());
      assertEquals(2, mockSnapService.getHandshakeCount());

      byte[] sent = {7, 7};
      session.sendPacket(sent); // encrypted with (and echoed via) the new session
      assertNotNull(future.get(5, TimeUnit.SECONDS));
      buffer.flip();
      byte[] received = new byte[buffer.remaining()];
      buffer.get(received);
      assertArrayEquals(sent, received);
    } finally {
      pool.shutdownNow();
      session.close();
    }
  }

  private static void assertEchoRoundTrip(SnapTunnel session, byte[] sent) throws IOException {
    session.sendPacket(sent);
    session.awaitReadable(2000);
    ByteBuffer received = ByteBuffer.allocate(1024);
    assertNotNull(session.receivePacket(received), "expected an echoed reply");
    received.flip();
    byte[] payload = new byte[received.remaining()];
    received.get(payload);
    assertArrayEquals(sent, payload);
  }

  private static InetSocketAddress otherTunnelAddress() throws IOException {
    return new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 0, 2}), 23456);
  }

  @Test
  void rehandshake_sameAssignedAddress_keepsWorking() throws IOException {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    try {
      assertEchoRoundTrip(session, new byte[] {1, 2, 3});
      assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, session.localTunnelAddress());

      expireSession(now);
      session.ensureConnected();
      assertEquals(2, mockSnapService.getHandshakeCount());
      assertEchoRoundTrip(session, new byte[] {4, 5, 6});

      assertFalse(session.isClosed());
      assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, session.localTunnelAddress());
    } finally {
      session.close();
    }
  }

  @Test
  void rehandshake_differentAssignedAddress_closesTunnel() throws IOException {
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    try {
      assertEchoRoundTrip(session, new byte[] {1, 2, 3});

      InetSocketAddress newAddress = otherTunnelAddress();
      mockSnapService.setAssignedTunnelAddress(newAddress);
      expireSession(now);

      // Peers that know the old address would keep replying to it, so the tunnel must not
      // silently adopt the new address but close for good (like the Rust client's AddressChanged).
      // The call that detects it reports the permanent handshake failure.
      SnapHandshakeException cause =
          assertThrows(SnapHandshakeException.class, session::ensureConnected);
      assertTrue(cause.isPermanent());
      assertTrue(cause.getMessage().contains(newAddress.toString()), cause.getMessage());
      assertTrue(session.isClosed());
      assertEquals(2, mockSnapService.getHandshakeCount());
      assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, session.localTunnelAddress());

      // Stays closed: no further re-handshake, send and receive keep failing.
      mockSnapService.setAssignedTunnelAddress(MockSnapService.TUNNEL_ASSIGNED_ADDRESS);
      expireSession(now);
      ClosedChannelException ex =
          assertThrows(ClosedChannelException.class, () -> session.sendPacket(new byte[] {5}));
      assertSame(cause, ex.getCause());
      assertTrue(ex.getCause().getMessage().contains(newAddress.toString()), ex.toString());
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      assertThrows(ClosedChannelException.class, () -> session.receivePacket(buffer));
      session.configureBlocking(true);
      assertThrows(ClosedChannelException.class, () -> session.receivePacket(buffer));
      assertEquals(2, mockSnapService.getHandshakeInitCount());
    } finally {
      session.close();
    }
  }

  @Test
  void receivePacket_blockingMode_addressChangeUnblocksImmediately() throws Exception {
    // A re-handshake in another thread that detects an address change must terminate a receive
    // that is blocked meanwhile.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).build();
    session.configureBlocking(true);
    session.ensureConnected();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      Thread.sleep(100); // let the background thread actually enter the blocking wait

      mockSnapService.setAssignedTunnelAddress(otherTunnelAddress());
      expireSession(now);
      assertThrows(SnapHandshakeException.class, session::ensureConnected);
      assertTrue(session.isClosed());

      ExecutionException ex =
          assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
      assertInstanceOf(ClosedChannelException.class, ex.getCause());
      assertInstanceOf(SnapHandshakeException.class, ex.getCause().getCause());
    } finally {
      pool.shutdownNow();
      session.close();
    }
  }

  @Test
  void keepalive_renewalWithDifferentAddress_closesTunnel() throws Exception {
    // The keepalive timer renews an expired session. If that re-handshake (on the timer thread)
    // detects an address change, a receive blocked in another thread must wake up and throw, and
    // the application's next send must fail as well.
    AtomicLong now = new AtomicLong(1_000_000_000L);
    SnapTunnel session = tunnel().nanoClock(now::get).keepaliveInterval(50).build();
    session.configureBlocking(true);
    session.ensureConnected();

    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      ByteBuffer buffer = ByteBuffer.allocate(1024);
      Future<InetSocketAddress> future = pool.submit(() -> session.receivePacket(buffer));
      Thread.sleep(100); // let it actually enter the blocking wait

      InetSocketAddress newAddress = otherTunnelAddress();
      mockSnapService.setAssignedTunnelAddress(newAddress);
      expireSession(now);

      // Only the timer can trigger the renewal here; the receive is already blocked.
      ExecutionException ex =
          assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
      assertInstanceOf(ClosedChannelException.class, ex.getCause());
      assertInstanceOf(SnapHandshakeException.class, ex.getCause().getCause());
      assertTrue(ex.getCause().getCause().getMessage().contains(newAddress.toString()));
      assertTrue(session.isClosed());
      assertEquals(2, mockSnapService.getHandshakeInitCount());
      assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, session.localTunnelAddress());

      assertThrows(ClosedChannelException.class, () -> session.sendPacket(new byte[] {1}));
      ByteBuffer buffer2 = ByteBuffer.allocate(1024);
      assertThrows(ClosedChannelException.class, () -> session.receivePacket(buffer2));
    } finally {
      pool.shutdownNow();
      session.close();
    }
  }
}
