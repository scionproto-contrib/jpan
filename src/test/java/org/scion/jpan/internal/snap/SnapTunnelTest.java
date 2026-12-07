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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.testutil.MockSnapService;
import org.scion.jpan.testutil.TestUtil;

/**
 * {@link SnapTunnel} against a {@link MockSnapService}. By default, the mock echoes every data
 * packet back to the client.
 */
class SnapTunnelTest {

  private MockSnapService mockSnapService;
  private final List<SnapTunnel> tunnels = new ArrayList<>();
  private final ExecutorService pool = Executors.newCachedThreadPool();
  // Session age clock for tunnels from clockedTunnel(); keepalives and retransmissions use real
  // time.
  private final AtomicLong now = new AtomicLong(1_000_000_000L);

  @BeforeEach
  void beforeEach() {
    mockSnapService = MockSnapService.start(MockSnapService.ADDRESS);
  }

  @AfterEach
  void afterEach() {
    tunnels.forEach(SnapTunnel::close);
    pool.shutdownNow();
    mockSnapService.close();
    // The mock checks mac1 and the timestamp of every init, like a real data plane.
    assertEquals(0, mockSnapService.getRejectedInitCount());
  }

  private SnapTunnel.Builder tunnel() {
    return SnapTunnel.builder(
        mockSnapService.getDataplaneAddress(), mockSnapService.getStaticPublicKey());
  }

  /** A tunnel builder whose session age is controlled by {@link #now}. */
  private SnapTunnel.Builder clockedTunnel() {
    return tunnel().nanoClock(now::get);
  }

  /** A tunnel builder with short retry timings, so that retry tests run fast. */
  private SnapTunnel.Builder fastTunnel() {
    return clockedTunnel().rekeyTimeout(50).rekeyAttemptTime(300).rehandshakeBudget(60_000);
  }

  /**
   * Builds a non-blocking tunnel (tests that need blocking mode set it explicitly); it is closed
   * after the test.
   */
  private SnapTunnel build(SnapTunnel.Builder builder) {
    SnapTunnel tunnel = builder.build();
    tunnels.add(tunnel);
    tunnel.configureBlocking(false);
    return tunnel;
  }

  private SnapTunnel newTunnel() {
    return build(tunnel());
  }

  /** An identity that registers with the mock, with a short registration backoff. */
  private SnapIdentity registeringIdentity(long registrationMinDelayMillis) {
    SnapControlClient client = new SnapControlClient(mockSnapService.getControlUrl(), null);
    return new SnapIdentity(client, registrationMinDelayMillis);
  }

  /** Makes the next ensureConnected() re-handshake by advancing the clock to the rekey time. */
  private void expireSession() {
    now.addAndGet(SnapTunnel.REKEY_AFTER_NANOS);
  }

  /** Starts a (blocking) receivePacket() in another thread and waits until it is blocked. */
  private Future<InetSocketAddress> receiveInBackground(SnapTunnel tunnel, ByteBuffer buffer) {
    Future<InetSocketAddress> future = pool.submit(() -> tunnel.receivePacket(buffer));
    TestUtil.sleep(100);
    return future;
  }

  private static byte[] payload(ByteBuffer buffer) {
    buffer.flip();
    byte[] payload = new byte[buffer.remaining()];
    buffer.get(payload);
    return payload;
  }

  /**
   * Waits for a packet and receives it (non-blocking tunnel). awaitReadable() may return early
   * (e.g. after a wakeup), so this retries until the deadline.
   */
  private static byte[] receive(SnapTunnel tunnel) throws IOException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    while (tunnel.receivePacket(buffer) == null) {
      long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
      assertTrue(remainingMillis > 0, "expected a packet");
      tunnel.awaitReadable(remainingMillis);
    }
    return payload(buffer);
  }

  private static void assertEchoRoundTrip(SnapTunnel tunnel, byte[] sent) throws IOException {
    tunnel.sendPacket(sent);
    assertArrayEquals(sent, receive(tunnel));
  }

  private static InetSocketAddress otherTunnelAddress() throws IOException {
    return new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 0, 2}), 23456);
  }

  private void waitForKeepalives(int expected) {
    TestUtil.waitFor(() -> mockSnapService.getKeepaliveCount() >= expected, 2000, "keepalives");
  }

  /**
   * Waits until the keepalive timer has renewed the session, i.e. until the mock has answered a
   * second handshake and the client has processed the response.
   */
  private void awaitRenewalByTimer(SnapTunnel tunnel) throws IOException {
    // The mock counts an init when it arrives but counts the handshake only after it has processed
    // the init, just before it sends the response.
    TestUtil.waitFor(() -> mockSnapService.getHandshakeCount() >= 2, 2000, "session renewal");
    // The timer holds the tunnel lock during the whole handshake, so this call blocks until the
    // client has processed the response. The new session is fresh, so it starts no handshake.
    tunnel.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeInitCount());
    assertEquals(2, mockSnapService.getHandshakeCount());
  }

  /**
   * Runs ensureConnected() in a new thread, interrupts it once {@code blocked} holds and checks
   * that it behaves like an interruptible NIO channel: it throws a ClosedByInterruptException,
   * leaves the interrupt status set and closes the tunnel.
   */
  private static void assertEnsureConnectedInterruptible(
      SnapTunnel tunnel, BooleanSupplier blocked, String what) throws InterruptedException {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    AtomicBoolean interruptStatus = new AtomicBoolean();
    Thread thread =
        new Thread(
            () -> {
              try {
                tunnel.ensureConnected();
              } catch (Throwable e) {
                thrown.set(e);
              }
              interruptStatus.set(Thread.currentThread().isInterrupted());
            });
    thread.start();
    TestUtil.waitFor(blocked, 5000, what);
    thread.interrupt();
    thread.join(5000);

    assertFalse(thread.isAlive(), "ensureConnected() did not return after the interrupt");
    assertInstanceOf(ClosedByInterruptException.class, thrown.get());
    assertTrue(interruptStatus.get(), "interrupt status was cleared");
    assertTrue(tunnel.isClosed());
    assertThrows(ClosedChannelException.class, () -> tunnel.sendPacket(new byte[] {1}));
  }

  // -------------------------------------------------------------------------
  // Construction
  // -------------------------------------------------------------------------

  @Test
  void build_closedChannel_throwsScionRuntimeException() throws IOException {
    DatagramChannel channel = DatagramChannel.open(StandardProtocolFamily.INET);
    channel.close();
    ScionRuntimeException ex =
        assertThrows(ScionRuntimeException.class, () -> tunnel().channel(channel).build());
    assertInstanceOf(ClosedChannelException.class, ex.getCause());
  }

  // -------------------------------------------------------------------------
  // sendPacket() / receivePacket()
  // -------------------------------------------------------------------------

  @Test
  void sendPacket_returnsScionByteCount_notWireGuardWireSize() throws IOException {
    SnapTunnel tunnel = newTunnel();
    // Callers like ScionDatagramChannel.send() subtract their header size from this value.
    assertEquals(123, tunnel.sendPacket(new byte[123]));
    assertEquals(0, tunnel.sendPacket(new byte[0]));
  }

  @Test
  void receivePacket_decryptsDataPacket() throws IOException {
    assertEchoRoundTrip(newTunnel(), new byte[] {1, 2, 3});
  }

  @Test
  void newTunnel_isBlocking() {
    // Like a DatagramChannel.
    SnapTunnel tunnel = tunnel().build();
    tunnels.add(tunnel);
    assertTrue(tunnel.isBlocking());
  }

  @Test
  void configureBlocking_false_unblocksBlockedReceive() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();
    tunnel.configureBlocking(true);
    Future<InetSocketAddress> receive = receiveInBackground(tunnel, ByteBuffer.allocate(100));
    assertFalse(receive.isDone());

    tunnel.configureBlocking(false);

    assertNull(receive.get(2, TimeUnit.SECONDS));
  }

  @Test
  void rehandshake_dataQueuedByHandshake_wakesExternalSelector() throws Exception {
    // An external selector (e.g. ScmpSenderAsync's) waits on the tunnel's channel. If the handshake
    // reads a data packet from the channel, the selector does not see it: it must be woken and see
    // it via hasPendingPackets(). The selector here is not registered with the channel, so only the
    // tunnel's wakeup can end its select().
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.ensureConnected();
    try (Selector external = Selector.open()) {
      tunnel.addWakeupSelector(external);
      CountDownLatch selecting = new CountDownLatch(1);
      Future<Long> selectMillis =
          pool.submit(
              () -> {
                selecting.countDown();
                long start = System.nanoTime();
                external.select(5000);
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
              });
      assertTrue(selecting.await(1, TimeUnit.SECONDS));

      // A data packet of the current session is waiting on the socket when the re-handshake
      // starts; the handshake reads and queues it.
      byte[] payload = {5, 6, 7};
      mockSnapService.sendToClient(mockSnapService.encryptForClient(payload));
      tunnel.awaitReadable(2000);
      expireSession();
      tunnel.ensureConnected();

      long millis = selectMillis.get(6, TimeUnit.SECONDS);
      assertTrue(millis < 3000, "selector was not woken, waited " + millis + " ms");
      assertTrue(tunnel.hasPendingPackets());
      assertArrayEquals(payload, receive(tunnel));
      assertFalse(tunnel.hasPendingPackets());
      tunnel.removeWakeupSelector(external);
    }
  }

  @Test
  void receivePacket_noDataAvailable_returnsNullWithoutBlocking() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();

    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertNull(tunnel.receivePacket(buffer));
    assertEquals(0, buffer.position());
  }

  @Test
  void receivePacket_replayedDataPacket_isNotDeliveredAgain() throws IOException {
    SnapTunnel tunnel = newTunnel();
    byte[] sent = {4, 5, 6};
    assertEchoRoundTrip(tunnel, sent);

    // An on-path attacker re-injects the captured packet from the dataplane address.
    InetSocketAddress client =
        new InetSocketAddress(
            "127.0.0.1", ((InetSocketAddress) tunnel.channel().getLocalAddress()).getPort());
    mockSnapService.sendRawFromDataplane(mockSnapService.getLastDataReply(), client);
    tunnel.awaitReadable(2000);
    // The replayed packet is read and dropped, nothing else is pending.
    assertNull(tunnel.receivePacket(ByteBuffer.allocate(1024)));

    // Fresh packets are still delivered.
    assertEchoRoundTrip(tunnel, sent);
  }

  @Test
  void receivePacket_payloadLargerThanBuffer_isDropped() throws IOException {
    // A packet that does not fit into the receive buffer must not abort receive(): any remote
    // sender could otherwise make receive() throw. The packet is dropped and the next packet that
    // fits is returned.
    SnapTunnel tunnel = newTunnel();
    tunnel.configureBlocking(true);
    tunnel.sendPacket(new byte[100]);
    byte[] small = {1, 2, 3, 4, 5};
    tunnel.sendPacket(small);

    ByteBuffer buffer = ByteBuffer.allocate(50);
    assertNotNull(tunnel.receivePacket(buffer));
    assertArrayEquals(small, payload(buffer));
  }

  @Test
  void receivePacket_payloadLargerThanBuffer_nonBlocking_returnsNull() throws IOException {
    SnapTunnel tunnel = newTunnel();
    tunnel.sendPacket(new byte[100]);
    tunnel.awaitReadable(2000);

    ByteBuffer tooSmall = ByteBuffer.allocate(50);
    assertNull(tunnel.receivePacket(tooSmall));
    assertEquals(0, tooSmall.position(), "buffer must be untouched when the packet is dropped");
  }

  @Test
  @DisabledOnOs({OS.MAC, OS.WINDOWS})
  void receivePacket_ignoresPacketFromUnexpectedSource() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();

    InetSocketAddress tunnelLocalAddr = (InetSocketAddress) tunnel.channel().getLocalAddress();
    try (DatagramChannel spoofer = DatagramChannel.open(StandardProtocolFamily.INET)) {
      spoofer.send(ByteBuffer.wrap(new byte[] {9, 9, 9, 9}), tunnelLocalAddr);
      tunnel.awaitReadable(2000);
    }

    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertNull(tunnel.receivePacket(buffer));
    assertEquals(0, buffer.position());
  }

  @Test
  @DisabledOnOs({OS.MAC, OS.WINDOWS})
  void receivePacket_skipsUndecryptablePacketFromDataPlane() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();

    InetSocketAddress tunnelLocalAddr = (InetSocketAddress) tunnel.channel().getLocalAddress();
    byte[] garbage = WireGuardPacket.newDataPacket(Integer.MAX_VALUE, 0, 16);
    mockSnapService.sendRawFromDataplane(garbage, tunnelLocalAddr);
    tunnel.awaitReadable(2000);

    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertNull(tunnel.receivePacket(buffer));
    assertEquals(0, buffer.position());
  }

  @Test
  void receivePacket_discardsIncomingKeepalive() throws IOException {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();
    mockSnapService.sendKeepaliveToClient();
    tunnel.awaitReadable(2000);

    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertNull(tunnel.receivePacket(buffer), "keepalive must not be delivered as a packet");
    assertEquals(0, buffer.position());

    // A real packet after the keepalive is still delivered.
    assertEchoRoundTrip(tunnel, new byte[] {3, 1, 4});
  }

  // -------------------------------------------------------------------------
  // decrypt()
  // -------------------------------------------------------------------------

  @Test
  void decrypt_notEstablished_returnsNull() {
    SnapTunnel tunnel =
        build(
            SnapTunnel.builder(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 1), new byte[32]));
    assertNull(tunnel.decrypt(new byte[32]));
  }

  @Test
  void decrypt_unparseablePacket_returnsNull() throws IOException {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();
    // Shorter than the 16-byte data packet header.
    assertNull(tunnel.decrypt(new byte[10]));
  }

  @Test
  void decrypt_receiverIndexMismatch_returnsNull() throws IOException {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();
    byte[] fakePacket = WireGuardPacket.newDataPacket(Integer.MAX_VALUE, 0, 16);
    assertNull(tunnel.decrypt(fakePacket));
  }

  @Test
  void decrypt_aeadFailure_returnsNull() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.sendPacket(new byte[] {1, 2, 3});

    // Take the valid reply off the wire and corrupt only the ciphertext.
    ByteBuffer raw = ByteBuffer.allocate(4096);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (tunnel.channel().receive(raw) == null) {
      assertTrue(System.nanoTime() < deadline, "expected a reply");
      tunnel.awaitReadable(100);
    }
    byte[] tampered = payload(raw);
    tampered[tampered.length - 1] ^= 0xFF;

    assertNull(tunnel.decrypt(tampered));
  }

  // -------------------------------------------------------------------------
  // Blocking mode and concurrency
  // -------------------------------------------------------------------------

  @Test
  void receivePacket_blockingMode_waitsForData() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.configureBlocking(true);
    assertTrue(tunnel.isBlocking());

    // Nothing has been sent yet, so this call blocks until the echo arrives.
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    Future<InetSocketAddress> future = receiveInBackground(tunnel, buffer);
    byte[] sent = {7, 7, 7};
    tunnel.sendPacket(sent);

    assertNotNull(future.get(5, TimeUnit.SECONDS));
    assertArrayEquals(sent, payload(buffer));
  }

  @Test
  void receivePacket_blockingMode_doesNotBlockConcurrentSendPacket() throws Exception {
    // Like a DatagramChannel, a tunnel allows one concurrent reader and one concurrent writer.
    SnapTunnel tunnel = newTunnel();
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    Future<InetSocketAddress> future = receiveInBackground(tunnel, ByteBuffer.allocate(1024));

    long startNanos = System.nanoTime();
    tunnel.sendPacket(new byte[] {4, 5, 6});
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
    assertTrue(elapsedMs < 1000, "sendPacket() was blocked by receivePacket(): " + elapsedMs);

    assertNotNull(future.get(5, TimeUnit.SECONDS));
  }

  @Test
  void receivePacket_concurrentReceivers_eachPacketDeliveredOnce() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    int packets = 200;
    int threads = 4;
    ConcurrentLinkedQueue<Integer> received = new ConcurrentLinkedQueue<>();
    CountDownLatch done = new CountDownLatch(packets);
    Callable<Void> receiver =
        () -> {
          ByteBuffer buffer = ByteBuffer.allocate(64);
          while (true) {
            buffer.clear();
            tunnel.receivePacket(buffer);
            buffer.flip();
            received.add(buffer.getInt());
            done.countDown();
          }
        };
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
  }

  @Test
  void receivePacket_blockingMode_closeUnblocksImmediately() throws Exception {
    SnapTunnel tunnel = newTunnel();
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    Future<InetSocketAddress> future = receiveInBackground(tunnel, ByteBuffer.allocate(1024));

    tunnel.close();

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    assertInstanceOf(ClosedChannelException.class, ex.getCause());
  }

  // -------------------------------------------------------------------------
  // Keepalive
  // -------------------------------------------------------------------------

  @Test
  void keepalive_sentWhenIdle() throws IOException {
    // A receive-only client behind NAT must keep the NAT mapping alive by sending keepalives,
    // like the Rust client's PERSISTENT_KEEPALIVE_SECONDS.
    SnapTunnel tunnel = build(tunnel().keepaliveInterval(50));
    tunnel.ensureConnected();
    waitForKeepalives(3); // the first one confirms the handshake
  }

  @Test
  void keepalive_sentRightAfterHandshake() throws IOException {
    // Like scion-sdk: the data plane uses a new session only after it received data on it.
    // Before, the first keepalive was sent one keepalive interval (10 s) after the handshake.
    build(tunnel()).ensureConnected();
    waitForKeepalives(1);
  }

  @Test
  void keepalive_notSentWhileTrafficFlows() throws IOException {
    SnapTunnel tunnel = build(clockedTunnel().keepaliveInterval(50));
    tunnel.ensureConnected();
    // Sending more often than the keepalive interval resets the idle timer every time.
    for (int i = 0; i < 5; i++) {
      now.addAndGet(TimeUnit.MILLISECONDS.toNanos(30));
      tunnel.sendPacket(new byte[] {1});
      TestUtil.sleep(60); // the timer runs on real time
    }
    assertEquals(1, mockSnapService.getKeepaliveCount()); // the one after the handshake
    // Once idle, keepalives start.
    now.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
    waitForKeepalives(2);
  }

  @Test
  void deadPeer_dataSentWithoutReply_triggersOneRehandshake() throws IOException {
    // Like scion-sdk: data sent, but nothing received for KEEPALIVE + REKEY_TIMEOUT (15 s).
    SnapTunnel tunnel = build(clockedTunnel().keepaliveInterval(50));
    tunnel.ensureConnected();
    assertEquals(1, mockSnapService.getHandshakeCount());
    tunnel.sendPacket(new byte[] {1}); // the echo is never read
    now.addAndGet(SnapTunnel.DEAD_PEER_TIMEOUT_NANOS);

    // Before, the session was only renewed after REKEY_AFTER (120 s).
    awaitRenewalByTimer(tunnel);

    // Only once: nothing was sent since.
    now.addAndGet(SnapTunnel.DEAD_PEER_TIMEOUT_NANOS);
    TestUtil.sleep(300);
    assertEquals(2, mockSnapService.getHandshakeCount());

    // Sending data again re-arms the detection.
    tunnel.sendPacket(new byte[] {1});
    now.addAndGet(SnapTunnel.DEAD_PEER_TIMEOUT_NANOS);
    TestUtil.waitFor(() -> mockSnapService.getHandshakeCount() >= 3, 2000, "third handshake");
  }

  @Test
  void deadPeer_replyReceived_noRehandshake() throws IOException {
    SnapTunnel tunnel = build(clockedTunnel().keepaliveInterval(50));
    tunnel.ensureConnected();
    tunnel.sendPacket(new byte[] {1});
    assertNotNull(receive(tunnel));
    now.addAndGet(SnapTunnel.DEAD_PEER_TIMEOUT_NANOS);
    TestUtil.sleep(300);
    assertEquals(1, mockSnapService.getHandshakeCount());
  }

  @Test
  void keepalive_stopsAfterClose() throws IOException {
    SnapTunnel tunnel = build(tunnel().keepaliveInterval(50));
    tunnel.ensureConnected();
    waitForKeepalives(1);
    tunnel.close();
    TestUtil.sleep(100); // let any in-flight keepalive arrive
    int count = mockSnapService.getKeepaliveCount();
    TestUtil.sleep(300);
    assertEquals(count, mockSnapService.getKeepaliveCount());
  }

  @Test
  void keepalive_stopsWhenChannelIsClosedExternally() throws IOException {
    DatagramChannel channel = DatagramChannel.open(StandardProtocolFamily.INET);
    SnapTunnel tunnel = build(tunnel().channel(channel).keepaliveInterval(50));
    tunnel.ensureConnected();
    waitForKeepalives(1);

    // Closing the channel directly, not via tunnel.close(), must stop the timer as well.
    channel.close();
    TestUtil.sleep(100); // let any in-flight keepalive arrive
    int count = mockSnapService.getKeepaliveCount();
    TestUtil.sleep(300);
    assertEquals(count, mockSnapService.getKeepaliveCount());
    assertFalse(tunnel.isClosed());
  }

  @Test
  void keepalive_renewsExpiredSession_withoutApplicationTraffic() throws IOException {
    // A receive-only application never calls sendPacket(), so the keepalive timer must renew the
    // session. Otherwise it keeps sending keepalives with keys the data plane rejects after 180 s.
    SnapTunnel tunnel = build(clockedTunnel().keepaliveInterval(50));
    tunnel.ensureConnected();
    assertEquals(1, mockSnapService.getHandshakeInitCount());

    expireSession();
    awaitRenewalByTimer(tunnel);

    // Keepalives continue with the new session: the mock only knows the new keys.
    int keepalives = mockSnapService.getKeepaliveCount();
    now.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
    waitForKeepalives(keepalives + 1);
  }

  @Test
  void keepalive_renewsExpiredSession_whileReceivePacketBlocks() throws Exception {
    // receivePacket() checks the session only once, before it blocks. The session must still be
    // renewed, and the blocked receive must get data of the new session.
    SnapTunnel tunnel = build(clockedTunnel().keepaliveInterval(50));
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    Future<InetSocketAddress> future = receiveInBackground(tunnel, buffer);

    expireSession();
    awaitRenewalByTimer(tunnel);

    byte[] payload = {4, 5, 6};
    mockSnapService.sendToClient(mockSnapService.encryptForClient(payload));
    assertNotNull(future.get(5, TimeUnit.SECONDS));
    assertArrayEquals(payload, payload(buffer));
  }

  @Test
  void keepalive_rehandshakeFailsForGood_closesTunnelAndStopsTimer() throws IOException {
    // The keepalive timer renews the expired session. If that fails for good, the tunnel is closed
    // and the timer stops (no more handshake inits or keepalives).
    SnapTunnel tunnel = build(fastTunnel().rehandshakeBudget(0).keepaliveInterval(50));
    tunnel.ensureConnected();
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    expireSession();

    TestUtil.waitFor(tunnel::isClosed, 5000, "tunnel closed for good");
    // Initial handshake plus the timer's re-handshake with retransmissions.
    int inits = mockSnapService.getHandshakeInitCount();
    assertTrue(inits >= 3, "expected retransmissions, got " + inits);
    ClosedChannelException ex =
        assertThrows(ClosedChannelException.class, () -> tunnel.sendPacket(new byte[] {1}));
    assertFalse(((SnapHandshakeException) ex.getCause()).isPermanent());

    int keepalives = mockSnapService.getKeepaliveCount();
    TestUtil.sleep(300); // several keepalive intervals
    assertEquals(inits, mockSnapService.getHandshakeInitCount());
    assertEquals(keepalives, mockSnapService.getKeepaliveCount());
  }

  @Test
  void keepalive_renewalWithDifferentAddress_closesTunnel() throws Exception {
    // If the timer's re-handshake detects an address change, a receive blocked in another thread
    // must wake up and throw, and the application's next send must fail as well.
    SnapTunnel tunnel = build(clockedTunnel().keepaliveInterval(50));
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    Future<InetSocketAddress> future = receiveInBackground(tunnel, ByteBuffer.allocate(1024));

    InetSocketAddress newAddress = otherTunnelAddress();
    mockSnapService.setAssignedTunnelAddress(newAddress);
    expireSession();

    // Only the timer can trigger the renewal here; the receive is already blocked.
    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    assertInstanceOf(ClosedChannelException.class, ex.getCause());
    assertInstanceOf(SnapHandshakeException.class, ex.getCause().getCause());
    assertTrue(ex.getCause().getCause().getMessage().contains(newAddress.toString()));
    assertTrue(tunnel.isClosed());
    assertEquals(2, mockSnapService.getHandshakeInitCount());
    assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, tunnel.localTunnelAddress());

    assertThrows(ClosedChannelException.class, () -> tunnel.sendPacket(new byte[] {1}));
    assertThrows(
        ClosedChannelException.class, () -> tunnel.receivePacket(ByteBuffer.allocate(1024)));
  }

  // -------------------------------------------------------------------------
  // Handshake and re-handshake
  // -------------------------------------------------------------------------

  @Test
  void ensureConnected_ipv6BoundChannel_failsFastInsteadOfTimingOut() throws IOException {
    // An INET6 channel can send to the IPv4 mock, but never matches its response.
    DatagramChannel ipv6Channel = DatagramChannel.open(StandardProtocolFamily.INET6);
    SnapTunnel tunnel = build(tunnel().channel(ipv6Channel));

    long startNanos = System.nanoTime();
    SnapHandshakeException ex =
        assertThrows(SnapHandshakeException.class, () -> tunnel.sendPacket(new byte[] {1, 2, 3}));
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
    assertTrue(ex.isPermanent());
    assertTrue(ex.getMessage().contains("IPv4"), "unexpected message: " + ex.getMessage());
    assertTrue(elapsedMs < 2000, "expected a fast failure, took " + elapsedMs + "ms");
  }

  @Test
  void ensureConnected_droppedHandshakeInits_retransmitsFreshInit() throws IOException {
    // The session clock is frozen: retransmission timing must use real time.
    mockSnapService.dropHandshakeInits(2);
    SnapTunnel tunnel = build(fastTunnel().rekeyAttemptTime(5_000));

    tunnel.ensureConnected();

    assertEquals(3, mockSnapService.getHandshakeInitCount());
    assertEquals(1, mockSnapService.getHandshakeCount());
    assertNotNull(tunnel.localTunnelAddress());
    assertEquals(3, tunnel.sendPacket(new byte[] {1, 2, 3}));
  }

  @Test
  void ensureConnected_noResponse_throwsCheckedExceptionAndRetriesOnNextCall() throws IOException {
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    SnapTunnel tunnel = build(fastTunnel());

    SnapHandshakeException ex =
        assertThrows(SnapHandshakeException.class, () -> tunnel.sendPacket(new byte[] {1}));
    assertFalse(ex.isPermanent());
    assertTrue(
        mockSnapService.getHandshakeInitCount() >= 3,
        "expected retransmissions, got " + mockSnapService.getHandshakeInitCount());
    assertThrows(SnapHandshakeException.class, () -> tunnel.receivePacket(ByteBuffer.allocate(8)));

    // A failed initial connect does not close the tunnel: the next call starts a new handshake.
    mockSnapService.dropHandshakeInits(0);
    assertEquals(1, tunnel.sendPacket(new byte[] {1}));
  }

  @Test
  void ensureConnected_afterClose_throwsClosedChannelException() throws IOException {
    SnapTunnel tunnel = newTunnel();
    tunnel.ensureConnected();
    tunnel.close();
    ClosedChannelException ex =
        assertThrows(ClosedChannelException.class, () -> tunnel.sendPacket(new byte[] {1}));
    assertNull(ex.getCause());
  }

  @Test
  void ensureConnected_interruptedWhileAwaitingHandshakeResponse_closesTunnel()
      throws InterruptedException {
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    SnapTunnel tunnel = build(tunnel());
    assertEnsureConnectedInterruptible(
        tunnel, () -> mockSnapService.getHandshakeInitCount() >= 1, "handshake init");
  }

  @Test
  void ensureConnected_underLoad_answersCookieReplyWithMac2() throws IOException {
    // Under load the data plane answers a handshake init without a valid mac2 with a cookie
    // reply and drops it. The client must decrypt the cookie and send the next init with
    // mac2 = MAC(cookie, init[0:offsetof(mac2)]); otherwise the handshake times out.
    mockSnapService.setUnderLoad(true);
    SnapTunnel tunnel = build(fastTunnel());

    tunnel.ensureConnected();

    assertNotNull(tunnel.localTunnelAddress());
    assertEquals(1, mockSnapService.getCookieReplyCount());
    assertEquals(2, mockSnapService.getHandshakeInitCount());
    assertEchoRoundTrip(tunnel, new byte[] {4, 2});
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ensureConnected_forgedResponseBeforeRealOne_isIgnored(boolean lowOrderEphemeral)
      throws IOException {
    // Anyone who can spoof the data plane's address can send a response with a matching index. It
    // must neither fail the handshake nor displace the real response (no retransmission needed).
    mockSnapService.forgeHandshakeResponses(1, lowOrderEphemeral);
    SnapTunnel tunnel = newTunnel();

    long startNanos = System.nanoTime();
    tunnel.ensureConnected();
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;

    assertEquals(1, mockSnapService.getHandshakeInitCount());
    assertTrue(elapsedMs < 2000, "expected no retransmission, took " + elapsedMs + "ms");
    assertEchoRoundTrip(tunnel, new byte[] {1, 2, 3});
  }

  @Test
  void rehandshake_forgedResponseBeforeRealOne_keepsTunnelOpen() throws IOException {
    // Before, a forged response during a re-handshake was a permanent failure that closed the
    // tunnel for good.
    SnapTunnel tunnel = build(clockedTunnel());
    assertEchoRoundTrip(tunnel, new byte[] {1, 2, 3});

    mockSnapService.forgeHandshakeResponses(1, false);
    expireSession();
    tunnel.ensureConnected();

    assertFalse(tunnel.isClosed());
    assertEquals(2, mockSnapService.getHandshakeInitCount());
    assertEquals(2, mockSnapService.getHandshakeCount());
    assertEchoRoundTrip(tunnel, new byte[] {4, 5, 6});
  }

  @Test
  void ensureConnected_responseToPreviousInit_isAccepted() throws IOException {
    // The response arrives after the retransmission. Like WireGuard, it is still accepted.
    // Before, only a response to the latest init was accepted, so with a round trip longer than
    // the retransmission time the handshake never completed.
    mockSnapService.setHandshakeResponseDelayMillis(80);
    SnapTunnel tunnel = build(fastTunnel());
    tunnel.ensureConnected();
    assertNotNull(tunnel.localTunnelAddress());
    assertTrue(mockSnapService.getHandshakeInitCount() >= 2);
  }

  @Test
  void ensureConnected_responseWithBadMac1_isIgnored() throws IOException {
    mockSnapService.sendResponsesWithBadMac1(1);
    SnapTunnel tunnel = build(fastTunnel());
    tunnel.ensureConnected();
    // Before, mac1 was not checked and the first response was accepted.
    assertEquals(2, mockSnapService.getHandshakeInitCount());
    assertEchoRoundTrip(tunnel, new byte[] {1, 2});
  }

  @Test
  void localIndex_isNotPredictable() throws IOException {
    newTunnel().ensureConnected();
    newTunnel().ensureConnected();

    List<Integer> indices = mockSnapService.getHandshakeInitSenderIndices();
    assertEquals(2, indices.size());
    // The upper 24 bits are random per tunnel (equal by chance with probability 2^-24).
    assertNotEquals(indices.get(0) & ~0xff, indices.get(1) & ~0xff, indices.toString());
  }

  @Test
  void rehandshake_atRekeyTime_keepsAddressAndWorks() throws IOException {
    SnapTunnel tunnel = build(clockedTunnel());
    assertEchoRoundTrip(tunnel, new byte[] {1, 2, 3});
    assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, tunnel.localTunnelAddress());

    // Just before the rekey time: the session is reused.
    now.addAndGet(SnapTunnel.REKEY_AFTER_NANOS - 1);
    tunnel.ensureConnected();
    assertEquals(1, mockSnapService.getHandshakeInitCount());

    now.addAndGet(1);
    tunnel.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());
    assertEchoRoundTrip(tunnel, new byte[] {4, 5, 6});
    assertFalse(tunnel.isClosed());
    assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, tunnel.localTunnelAddress());
  }

  @Test
  void rehandshake_whileReceivePacketBlocks_succeeds() throws Exception {
    // A receivePacket() blocked in another thread must not swallow the handshake response (or
    // block the handshake from waiting for it): the re-handshake must succeed quickly and the
    // blocked receive must then deliver data of the new session.
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    Future<InetSocketAddress> future = receiveInBackground(tunnel, buffer);

    expireSession();
    long startNanos = System.nanoTime();
    tunnel.ensureConnected();
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
    assertTrue(elapsedMs < 2000, "re-handshake took " + elapsedMs + "ms");
    assertEquals(2, mockSnapService.getHandshakeCount());

    byte[] sent = {1, 2, 3};
    tunnel.sendPacket(sent); // encrypted with (and echoed via) the new session
    assertNotNull(future.get(5, TimeUnit.SECONDS));
    assertArrayEquals(sent, payload(buffer));
  }

  @Test
  void rehandshake_underLoad_whileReceivePacketBlocks_answersCookieReply() throws Exception {
    // The cookie reply may be read by a receivePacket() blocked in another thread. It must be
    // handed to the handshake, so that the next init carries mac2.
    SnapTunnel tunnel = build(fastTunnel());
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    Future<InetSocketAddress> future = receiveInBackground(tunnel, buffer);

    mockSnapService.setUnderLoad(true);
    expireSession();
    tunnel.ensureConnected();
    assertEquals(1, mockSnapService.getCookieReplyCount());
    assertEquals(3, mockSnapService.getHandshakeInitCount());
    assertEquals(2, mockSnapService.getHandshakeCount());

    byte[] sent = {7, 7};
    tunnel.sendPacket(sent); // encrypted with (and echoed via) the new session
    assertNotNull(future.get(5, TimeUnit.SECONDS));
    assertArrayEquals(sent, payload(buffer));
  }

  @Test
  void rehandshake_doesNotDropDataQueuedBeforeHandshake() throws Exception {
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.ensureConnected();

    // A data packet of the current session is waiting on the socket when the re-handshake starts.
    byte[] payload = {5, 6, 7};
    mockSnapService.sendToClient(mockSnapService.encryptForClient(payload));
    tunnel.awaitReadable(2000);

    expireSession();
    tunnel.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());
    assertArrayEquals(payload, receive(tunnel));
  }

  @Test
  void rehandshake_packetOfPreviousSessionIsStillDecrypted() throws Exception {
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.ensureConnected();
    // Encrypted with the first session, but only arrives after the re-handshake (in flight).
    byte[] payload = {8, 9};
    byte[] oldPacket = mockSnapService.encryptForClient(payload);

    expireSession();
    tunnel.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());

    mockSnapService.sendToClient(oldPacket);
    assertArrayEquals(payload, receive(tunnel));
  }

  @Test
  void rehandshake_previousSessionStillRejectsReplays() throws Exception {
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.ensureConnected();
    // Two packets of the first session (counters 0 and 1).
    byte[] oldPacket0 = mockSnapService.encryptForClient(new byte[] {1});
    byte[] oldPacket1 = mockSnapService.encryptForClient(new byte[] {2});
    assertNotNull(tunnel.decrypt(oldPacket0));

    expireSession();
    tunnel.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());

    // The previous session keeps its replay window.
    assertNull(tunnel.decrypt(oldPacket0), "replay of previous session must be rejected");
    assertNotNull(tunnel.decrypt(oldPacket1), "in-flight packet of previous session lost");
    assertNull(tunnel.decrypt(oldPacket1), "replay of previous session must be rejected");

    // The new session has its own window: counter 0 is accepted once.
    byte[] newPacket0 = mockSnapService.encryptForClient(new byte[] {3});
    assertNotNull(tunnel.decrypt(newPacket0));
    assertNull(tunnel.decrypt(newPacket0), "replay of current session must be rejected");
  }

  @Test
  void rehandshake_failsWithinBudget_retriesOnNextCall() throws IOException {
    SnapTunnel tunnel = build(fastTunnel());
    tunnel.ensureConnected();

    expireSession();
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    assertThrows(SnapHandshakeException.class, tunnel::ensureConnected);

    mockSnapService.dropHandshakeInits(0);
    tunnel.ensureConnected();
    assertEquals(2, mockSnapService.getHandshakeCount());
    assertEquals(1, tunnel.sendPacket(new byte[] {1}));
  }

  @Test
  void rehandshake_budgetExhausted_closesTunnelForGood() throws IOException {
    SnapTunnel tunnel = build(fastTunnel().rehandshakeBudget(0));
    tunnel.ensureConnected();

    expireSession();
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE);
    SnapHandshakeException cause =
        assertThrows(SnapHandshakeException.class, tunnel::ensureConnected);

    // Even though the server would answer now, the tunnel stays closed and fails immediately.
    mockSnapService.dropHandshakeInits(0);
    int initCount = mockSnapService.getHandshakeInitCount();
    ClosedChannelException ex =
        assertThrows(ClosedChannelException.class, () -> tunnel.sendPacket(new byte[] {1}));
    assertSame(cause, ex.getCause());
    assertThrows(ClosedChannelException.class, () -> tunnel.receivePacket(ByteBuffer.allocate(8)));
    assertEquals(initCount, mockSnapService.getHandshakeInitCount());
  }

  @Test
  void rehandshake_differentAssignedAddress_closesTunnel() throws IOException {
    SnapTunnel tunnel = build(clockedTunnel());
    assertEchoRoundTrip(tunnel, new byte[] {1, 2, 3});

    InetSocketAddress newAddress = otherTunnelAddress();
    mockSnapService.setAssignedTunnelAddress(newAddress);
    expireSession();

    // Peers that know the old address would keep replying to it, so the tunnel must not
    // silently adopt the new address but close for good (like the Rust client's AddressChanged).
    // The call that detects it reports the permanent handshake failure.
    SnapHandshakeException cause =
        assertThrows(SnapHandshakeException.class, tunnel::ensureConnected);
    assertTrue(cause.isPermanent());
    assertTrue(cause.getMessage().contains(newAddress.toString()), cause.getMessage());
    assertTrue(tunnel.isClosed());
    assertEquals(2, mockSnapService.getHandshakeCount());
    assertEquals(MockSnapService.TUNNEL_ASSIGNED_ADDRESS, tunnel.localTunnelAddress());

    // Stays closed: no further re-handshake, send and receive keep failing.
    mockSnapService.setAssignedTunnelAddress(MockSnapService.TUNNEL_ASSIGNED_ADDRESS);
    expireSession();
    ClosedChannelException ex =
        assertThrows(ClosedChannelException.class, () -> tunnel.sendPacket(new byte[] {5}));
    assertSame(cause, ex.getCause());
    ByteBuffer buffer = ByteBuffer.allocate(1024);
    assertThrows(ClosedChannelException.class, () -> tunnel.receivePacket(buffer));
    tunnel.configureBlocking(true);
    assertThrows(ClosedChannelException.class, () -> tunnel.receivePacket(buffer));
    assertEquals(2, mockSnapService.getHandshakeInitCount());
  }

  @Test
  void rehandshake_differentAssignedAddress_unblocksBlockedReceive() throws Exception {
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.configureBlocking(true);
    tunnel.ensureConnected();
    Future<InetSocketAddress> future = receiveInBackground(tunnel, ByteBuffer.allocate(1024));

    mockSnapService.setAssignedTunnelAddress(otherTunnelAddress());
    expireSession();
    assertThrows(SnapHandshakeException.class, tunnel::ensureConnected);
    assertTrue(tunnel.isClosed());

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    assertInstanceOf(ClosedChannelException.class, ex.getCause());
    assertInstanceOf(SnapHandshakeException.class, ex.getCause().getCause());
  }

  // -------------------------------------------------------------------------
  // Renewal while sending
  // -------------------------------------------------------------------------

  @Test
  void sendPacket_sessionDueForRekey_doesNotWaitAndRenewsInBackground() throws IOException {
    // Like WireGuard, sending continues with the current session while it is renewed.
    SnapTunnel tunnel = build(fastTunnel().rekeyAttemptTime(5_000));
    tunnel.ensureConnected();
    expireSession();
    mockSnapService.dropHandshakeInits(Integer.MAX_VALUE); // the renewal cannot complete yet

    long startNanos = System.nanoTime();
    assertEquals(1, tunnel.sendPacket(new byte[] {1}));
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
    assertTrue(elapsedMs < 1000, "sendPacket() waited for the renewal: " + elapsedMs + "ms");

    TestUtil.waitFor(
        () -> mockSnapService.getHandshakeInitCount() >= 2, 2000, "background renewal");
    mockSnapService.dropHandshakeInits(0);
    TestUtil.waitFor(() -> mockSnapService.getHandshakeCount() >= 2, 2000, "renewed session");
    tunnel.ensureConnected(); // barrier: the renewal holds the tunnel lock until it is done
    assertEquals(1, tunnel.sendPacket(new byte[] {2}));
  }

  @Test
  void sendPacket_sessionPastRejectAfter_handshakesBeforeSending() throws IOException {
    // The data plane rejects a session that is this old, so sending must wait for a new one.
    SnapTunnel tunnel = build(clockedTunnel());
    tunnel.ensureConnected();
    now.addAndGet(SnapTunnel.REJECT_AFTER_NANOS);

    assertEquals(1, tunnel.sendPacket(new byte[] {1}));
    assertEquals(2, mockSnapService.getHandshakeCount());
  }

  // -------------------------------------------------------------------------
  // Identity registration
  // -------------------------------------------------------------------------

  @Test
  void ensureConnected_identityRegistrationFails_isRetried() throws IOException {
    mockSnapService.failIdentityRegistrations(2);
    SnapTunnel tunnel = build(fastTunnel().identity(registeringIdentity(10)));

    tunnel.ensureConnected();

    assertEquals(3, mockSnapService.getRegisterIdentityCallCount());
    assertNotNull(tunnel.localTunnelAddress());
  }

  @Test
  void ensureConnected_sharedIdentity_isRegisteredOnlyOnce() throws IOException {
    // Like the Rust client, all tunnels of a service share one identity and one registration.
    SnapIdentity identity = registeringIdentity(10);
    try {
      SnapTunnel first = build(tunnel().identity(identity));
      SnapTunnel second = build(tunnel().identity(identity));
      first.ensureConnected();
      second.ensureConnected();

      assertEquals(1, mockSnapService.getRegisterIdentityCallCount());
      assertEquals(2, mockSnapService.getHandshakeCount());

      // Closing one tunnel does not affect the identity of the other one.
      first.close();
      assertEquals(1, second.sendPacket(new byte[] {1}));
    } finally {
      identity.close();
    }
  }

  @Test
  void ensureConnected_closeDuringRegistrationBackoff_endsBackoffImmediately() throws Exception {
    mockSnapService.failIdentityRegistrations(Integer.MAX_VALUE);
    SnapTunnel tunnel = build(tunnel().identity(registeringIdentity(60_000)));

    Future<?> future =
        pool.submit(
            () -> {
              tunnel.ensureConnected();
              return null;
            });
    TestUtil.waitFor(
        () -> mockSnapService.getRegisterIdentityCallCount() >= 1, 5000, "registration");
    tunnel.close();

    // Without the close(), the backoff would last 60 s.
    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
    assertInstanceOf(ClosedChannelException.class, ex.getCause());
    assertEquals(1, mockSnapService.getRegisterIdentityCallCount());
  }

  @Test
  void ensureConnected_interruptedDuringRegistrationBackoff_closesTunnel()
      throws InterruptedException {
    mockSnapService.failIdentityRegistrations(Integer.MAX_VALUE);
    SnapTunnel tunnel = build(tunnel().identity(registeringIdentity(60_000)));
    // Without the interrupt, the backoff would last 60 s.
    assertEnsureConnectedInterruptible(
        tunnel, () -> mockSnapService.getRegisterIdentityCallCount() >= 1, "registration");
    assertEquals(1, mockSnapService.getRegisterIdentityCallCount());
  }

  @Test
  void ensureConnected_identityRegistrationFailsTooOften_throwsCheckedException() {
    mockSnapService.failIdentityRegistrations(Integer.MAX_VALUE);
    SnapTunnel tunnel = build(fastTunnel().identity(registeringIdentity(10)));

    SnapHandshakeException ex =
        assertThrows(SnapHandshakeException.class, () -> tunnel.sendPacket(new byte[] {1}));
    assertInstanceOf(ScionRuntimeException.class, ex.getCause());
    assertEquals(
        SnapIdentity.REGISTRATION_MAX_ATTEMPTS, mockSnapService.getRegisterIdentityCallCount());
    assertEquals(0, mockSnapService.getHandshakeInitCount());
  }
}
