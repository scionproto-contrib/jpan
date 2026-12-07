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
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.scion.jpan.ScionRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SNAP tunnel session using the SNAP-specific WireGuard handshake from ana-gotatun.
 *
 * <p>Once closed (see {@link #isClosed()}), the tunnel stays closed: {@link #sendPacket} and {@link
 * #receivePacket} fail with a {@link java.nio.channels.ClosedChannelException}, and the application
 * must open a new channel. This mirrors the Rust {@code snap-tun} client, where receiving then
 * fails with {@code ReceiveQueueClosed} and sending with {@code ConnectionReset}.
 */
final class SnapTunnel {

  private static final Logger log = LoggerFactory.getLogger(SnapTunnel.class);

  /**
   * Re-handshake before the server's REJECT_AFTER_TIME (180s). Use 120s to match REKEY_AFTER_TIME.
   */
  static final long REKEY_AFTER_NANOS = TimeUnit.SECONDS.toNanos(120);

  /**
   * Persistent keepalive interval, matching the Rust SNAP client's {@code
   * PERSISTENT_KEEPALIVE_SECONDS}. Keeps NAT mappings between this client and the SNAP data plane
   * open even if the application only receives.
   */
  static final long DEFAULT_KEEPALIVE_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(10);

  /**
   * After a re-handshake, the previous session is still accepted for decryption until it is this
   * old -- like WireGuard's REJECT_AFTER_TIME -- so that packets in flight are not lost.
   */
  static final long REJECT_AFTER_NANOS = TimeUnit.SECONDS.toNanos(180);

  /** Max number of decrypted packets buffered while a handshake reads from the channel. */
  private static final int MAX_QUEUED_PACKETS = 256;

  private static final int MAX_DATAGRAM_SIZE = 65535;

  // Handshake retry timings, mirroring gotatun's timers and the scion-sdk SNAP client. Tests can
  // shorten them with a Builder. Unlike the session lifetime (see nanoClock),
  // these are timeouts of real waits and are measured with System.nanoTime(), so they
  // also work while a test freezes or fast-forwards nanoClock.

  /** REKEY_TIMEOUT: a handshake init is retransmitted if no response arrived within this time. */
  private static final long REKEY_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(5);

  /** REKEY_ATTEMPT_TIME: a single handshake gives up after this time. */
  private static final long REKEY_ATTEMPT_TIME_MILLIS = TimeUnit.SECONDS.toMillis(90);

  /**
   * KEEPALIVE_TIMEOUT + REKEY_TIMEOUT: like scion-sdk (wgx-proto timers), if data was sent and
   * nothing at all was received for this long, the data plane may have lost the session (e.g. after
   * a restart), so a new handshake is started.
   */
  static final long DEAD_PEER_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10 + 5);

  // Upper bound for one wait in awaitWritable(); the loop re-checks close and interrupt.
  private static final long WRITABLE_POLL_MILLIS = 100;

  /**
   * REHANDSHAKE_BUDGET: how long a previously established tunnel keeps trying to re-establish its
   * session before it is closed for good.
   */
  private static final long REHANDSHAKE_BUDGET_MILLIS = TimeUnit.SECONDS.toMillis(600);

  private final long rekeyTimeoutMillis;
  private final long rekeyAttemptTimeMillis;
  private final long rehandshakeBudgetMillis;

  private final DatagramChannel channel;
  private final Selector selector;
  // Used only by the handshake waiter in ensureConnected() (which runs under the instance lock), so
  // it never contends with a receivePacket() thread blocked in a select() on `selector`.
  private final Selector handshakeSelector;
  // For waiting until the channel is writable, see sendPacket(). Registered for OP_WRITE.
  private final Selector writeSelector;
  private final InetSocketAddress dataPlaneAddress;
  private final byte[] peerStatic;
  // For the ephemeral keys of handshake inits.
  private final SecureRandom random = new SecureRandom();
  private final SnapIdentity identity;

  // The upper 24 bits are random, so that an off-path attacker cannot guess the index of a pending
  // handshake (see incrementLocalIndex()).
  private int nextIndex;
  // The current and the previous session, replaced together so that decrypt() never sees a
  // mixture of an old and a new pair.
  private volatile Sessions sessions = Sessions.NONE;
  // Time source for session expiry; replaceable in tests, see Builder.
  private final LongSupplier nanoClock;

  // Persistent keepalive: once established, an empty (keepalive) data packet is sent whenever
  // nothing has been sent for keepaliveIntervalNanos. The timer thread is started lazily after the
  // first handshake and stopped in close().
  private final long keepaliveIntervalNanos;
  private volatile long lastSendNanos;
  // For dead-peer detection, see DEAD_PEER_TIMEOUT_NANOS: the last data (not keepalive) packet
  // sent,
  // the last authenticated packet received, and whether a handshake is wanted (set by sending data,
  // cleared by receiving; consumed when the handshake is requested).
  private volatile long lastDataSentNanos;
  private volatile long lastReceivedNanos;
  private volatile boolean wantHandshake;
  // Set when the peer seems dead: the next ensureConnected() re-handshakes although the session is
  // not due for rekey yet.
  private volatile boolean forceRehandshake;
  private volatile ScheduledExecutorService keepaliveTimer;
  // Whether a background renewal (see requestRenewal()) is scheduled or running.
  private final AtomicBoolean renewalScheduled = new AtomicBoolean();
  // Counted down by close(), which also happens when the tunnel is closed for good (see
  // closedCause). Afterwards, the keepalive timer stops and ensureConnected() throws. A
  // registration backoff waits on it, so that close() ends the backoff at once.
  private final CountDownLatch closedLatch = new CountDownLatch(1);
  // Non-null if the tunnel was closed for good because its session could not be re-established;
  // always written before closedLatch is counted down.
  private volatile SnapHandshakeException closedCause;
  // Start (System.nanoTime()) of the current series of failed re-handshakes, or -1 if there is
  // none. Guarded by the instance lock.
  private long rehandshakeStartNanos = -1;

  // Guards the handshake hand-over and the receive queue below. Unlike the instance lock (held
  // during a whole handshake), this lock is only ever held briefly, so a receivePacket() thread can
  // always hand over what it read without waiting for a handshake to finish.
  private final Object stateLock = new Object();
  // Whichever thread reads a datagram from the channel processes it: handshake responses are
  // handed to the waiting handshake, data packets read by the handshake waiter are queued for
  // receivePacket().
  private boolean handshakePending;
  private int handshakeIndex;
  // The pending handshake init. A response is only handed over once it has been authenticated
  // against it, so a forged response (anyone can send one with a matching index) can neither
  // displace the real one nor fail the handshake.
  private NoiseHandshake.Initiation handshakeInit;
  private AuthenticatedResponse handshakeResult;
  // Responses with a matching index that failed authentication during the current handshake.
  private int unauthenticatedResponses;
  // A cookie reply to the pending handshake init, handed over like handshakeResult. Only the
  // handshake waiter decrypts it and resends the init.
  private WireGuardPacket.CookieReply handshakeCookieReply;
  private final ArrayDeque<byte[]> receivedQueue = new ArrayDeque<>();

  // Reused for reading datagrams from the channel, instead of allocating 64 KB per packet. The
  // handshake waiter's buffer is only used under the instance lock. The receive buffer is shared by
  // concurrent receivePacket() calls, which lock it only for the (non-blocking) read itself.
  private final ByteBuffer handshakeBuffer = ByteBuffer.allocate(MAX_DATAGRAM_SIZE);
  private final ByteBuffer receiveBuffer = ByteBuffer.allocate(MAX_DATAGRAM_SIZE);

  // Last cookie received in a cookie reply, used to compute mac2 of handshake inits while the
  // data plane is under load, see validCookie(). Only accessed under the instance lock.
  private byte[] cookie;
  private long cookieReceivedNanos;

  // Whether checkIPv4Bound() has seen the bound channel. Only accessed under the instance lock.
  private boolean channelFamilyChecked;

  // Emulated blocking mode for receivePacket() -- see configureBlocking(). The real channel
  // always stays non-blocking at the OS/NIO level; this only controls whether
  // receivePacket() waits (via the selector) instead of returning null immediately.
  // Blocking by default, like a DatagramChannel.
  private volatile boolean blocking = true;
  // External selectors that wait on channel(); woken when a packet is queued, see
  // addWakeupSelector().
  private final List<Selector> wakeupSelectors = new CopyOnWriteArrayList<>();

  /**
   * @param dataPlaneAddress the address of the SNAP data plane
   * @param peerStatic the static public key of the SNAP data plane
   */
  static Builder builder(InetSocketAddress dataPlaneAddress, byte[] peerStatic) {
    return new Builder(dataPlaneAddress, peerStatic);
  }

  private SnapTunnel(Builder builder) {
    this.dataPlaneAddress = builder.dataPlaneAddress;
    this.peerStatic = builder.peerStatic;
    this.nanoClock = builder.nanoClock;
    this.keepaliveIntervalNanos = TimeUnit.MILLISECONDS.toNanos(builder.keepaliveIntervalMillis);
    this.rekeyTimeoutMillis = builder.rekeyTimeoutMillis;
    this.rekeyAttemptTimeMillis = builder.rekeyAttemptTimeMillis;
    this.rehandshakeBudgetMillis = builder.rehandshakeBudgetMillis;
    this.identity = builder.identity != null ? builder.identity : new SnapIdentity(null);
    this.nextIndex = random.nextInt() & ~0xff;
    try {
      // SNAP requires an IPv4 channel: the data plane is IPv4-only, but a platform-default
      // DatagramChannel.open() can come back IPv6/dual-stack depending on the JVM/platform. That
      // mismatch would otherwise only surface as a slow handshake timeout.
      this.channel =
          builder.channel != null
              ? builder.channel
              : DatagramChannel.open(StandardProtocolFamily.INET);
      this.channel.configureBlocking(false);
      this.selector = Selector.open();
      this.channel.register(this.selector, SelectionKey.OP_READ);
      this.handshakeSelector = Selector.open();
      this.channel.register(this.handshakeSelector, SelectionKey.OP_READ);
      this.writeSelector = Selector.open();
      this.channel.register(this.writeSelector, SelectionKey.OP_WRITE);
    } catch (IOException e) {
      throw new ScionRuntimeException("failed to open SNAP tunnel socket", e);
    }
  }

  /**
   * Configures whether {@link #receivePacket} blocks until data is available or returns {@code
   * null} immediately -- mirrors {@link DatagramChannel#configureBlocking}. The real channel always
   * stays non-blocking at the OS/NIO level; "blocking" is emulated at this level.
   */
  void configureBlocking(boolean block) {
    this.blocking = block;
    // A receivePacket() that is already blocked re-checks the mode.
    selector.wakeup();
  }

  boolean isBlocking() {
    return blocking;
  }

  /**
   * Blocks (without busy-polling) until the channel may have data ready, or the timeout elapses.
   * Callers loop on {@link #receivePacket} and retry after this returns, since a non-blocking
   * {@code receive()} returning {@code null} doesn't mean no data will ever arrive.
   */
  void awaitReadable(long timeoutMillis) throws IOException {
    try {
      // If close() runs concurrently, Selector.close() wakes this blocked select() immediately
      // (per its javadoc) rather than waiting out the timeout.
      selector.select(Math.max(1, timeoutMillis));
      selector.selectedKeys().clear();
    } catch (ClosedSelectorException e) {
      // The tunnel was closed before or during the select(). Return, like after a wakeup; the next
      // receive throws ClosedChannelException. Checking isOpen() first would not help, because
      // close() may run between the check and the select().
    }
  }

  /**
   * Returns the real, OS-backed channel carrying encrypted SNAP traffic, for registration with an
   * external {@link Selector}. Never read/write it directly -- use {@link #sendPacket}/{@link
   * #receivePacket}, which handle encryption; this is only a readiness signal. It is not a complete
   * one: packets that a handshake read from the channel are queued, see {@link
   * #hasPendingPackets()} and {@link #addWakeupSelector(Selector)}.
   */
  DatagramChannel channel() {
    return channel;
  }

  /**
   * @return whether {@link #receivePacket} has queued packets. They were already read from {@link
   *     #channel()}, so a selector on the channel does not report them.
   */
  boolean hasPendingPackets() {
    synchronized (stateLock) {
      return !receivedQueue.isEmpty();
    }
  }

  /**
   * @param selector a selector that waits on {@link #channel()}; it is woken whenever a packet is
   *     queued, see {@link #hasPendingPackets()}.
   */
  void addWakeupSelector(Selector selector) {
    wakeupSelectors.add(selector);
  }

  void removeWakeupSelector(Selector selector) {
    wakeupSelectors.remove(selector);
  }

  /**
   * Releases the channel, its selectors and the keepalive timer. Safe to call twice. Afterwards,
   * {@link #ensureConnected()} throws {@link ClosedChannelException}.
   */
  void close() {
    closedLatch.countDown();
    ScheduledExecutorService timer = keepaliveTimer;
    if (timer != null) {
      timer.shutdownNow();
    }
    try {
      selector.close();
    } catch (IOException e) {
      log.warn("Error closing SNAP tunnel selector", e);
    }
    try {
      handshakeSelector.close();
    } catch (IOException e) {
      log.warn("Error closing SNAP tunnel handshake selector", e);
    }
    try {
      writeSelector.close();
    } catch (IOException e) {
      log.warn("Error closing SNAP tunnel write selector", e);
    }
    try {
      channel.close();
    } catch (IOException e) {
      log.warn("Error closing SNAP tunnel channel", e);
    }
  }

  /**
   * Closes the tunnel for good after its session could not be re-established. Like {@link
   * #close()}, this stops the keepalive timer and releases the channel, so that a concurrently
   * blocked {@link #receivePacket} terminates; later calls throw a {@link ClosedChannelException}
   * whose cause is {@code cause}.
   */
  private void closeForGood(SnapHandshakeException cause) {
    closedCause = cause;
    close();
  }

  /**
   * @throws ClosedChannelException if the tunnel has been closed; if it was closed for good, the
   *     cause is the handshake failure that closed it.
   */
  private void ensureOpen() throws ClosedChannelException {
    if (isClosed()) {
      throw closedException();
    }
  }

  private ClosedChannelException closedException() {
    ClosedChannelException e = new ClosedChannelException();
    SnapHandshakeException cause = closedCause;
    if (cause != null) {
      e.initCause(cause);
    }
    return e;
  }

  /** Closes the tunnel, like an interruptible NIO channel does when its thread is interrupted. */
  private ClosedByInterruptException closeByInterrupt() {
    close();
    return new ClosedByInterruptException();
  }

  /** Registers the identity if necessary. Called under the instance lock. */
  private void ensureIdentityRegistered() throws IOException {
    boolean registered;
    try {
      registered = identity.ensureRegistered(closedLatch);
    } catch (InterruptedException e) {
      // await() cleared the interrupt status. Restore it: like an interruptible NIO channel, a
      // ClosedByInterruptException leaves the thread's interrupt status set.
      Thread.currentThread().interrupt();
      throw closeByInterrupt();
    }
    if (!registered) {
      ensureOpen(); // closed during the registration backoff
    }
  }

  /**
   * Returns whether this tunnel is closed, i.e. {@link #sendPacket} and {@link #receivePacket} fail
   * with a {@link ClosedChannelException}. This happens when:
   *
   * <ul>
   *   <li>{@link #close()} was called, or
   *   <li>the tunnel was closed for good because its session could not be re-established (see
   *       {@link #ensureConnected()}); the cause of the {@link ClosedChannelException} is then the
   *       handshake failure. This includes a re-handshake that yields a different assigned address:
   *       peers that know the previous address would keep replying to it, so the application must
   *       open a new channel (which performs a fresh initial handshake).
   * </ul>
   */
  boolean isClosed() {
    return closedLatch.getCount() == 0;
  }

  /**
   * Makes sure that there is a session for sending and receiving. Unlike {@link
   * #ensureConnected()}, this blocks only if there is no usable session: before the first
   * handshake, or if the current session is so old that the data plane rejects it ({@code
   * REJECT_AFTER_NANOS}) because its renewal has failed for too long. A session that is merely due
   * for rekey ({@code REKEY_AFTER_NANOS}) stays in use while it is renewed in the background, like
   * in WireGuard, so that sending does not stall for a handshake round trip.
   *
   * @throws ClosedChannelException if the tunnel has been closed.
   * @throws IOException if a (blocking) handshake failed.
   */
  void ensureUsableSession() throws IOException {
    ensureOpen();
    SnapSession session = sessions.current;
    if (session != null) {
      long ageNanos = session.ageNanos(nanoClock.getAsLong());
      if (ageNanos < REJECT_AFTER_NANOS) {
        if (ageNanos >= REKEY_AFTER_NANOS) {
          requestRenewal();
        }
        return;
      }
    }
    ensureConnected();
  }

  /**
   * Renews the session on the keepalive thread, unless a renewal is already scheduled or running.
   * Requested by sending, receiving and the keepalive tick. Failures are logged; the next request
   * tries again, until the tunnel is closed for good (see {@link #ensureConnected()}).
   */
  private void requestRenewal() {
    ScheduledExecutorService timer = keepaliveTimer;
    if (timer == null || !renewalScheduled.compareAndSet(false, true)) {
      return;
    }
    try {
      timer.execute(
          () -> {
            try {
              ensureConnected();
            } catch (IOException | RuntimeException e) {
              if (!isClosed()) {
                log.warn("SNAP session renewal failed: {}", e.toString());
              }
            } finally {
              renewalScheduled.set(false);
            }
          });
    } catch (RejectedExecutionException e) {
      renewalScheduled.set(false); // close() shut the timer down concurrently
    }
  }

  /**
   * Performs the (re-)handshake if there is no session yet or if the current one is due for rekey,
   * and waits for it. The current session stays usable for receiving (and the previous one for
   * packets in flight) until the new one is established; packets arriving meanwhile are not lost.
   *
   * <p>A handshake retransmits a fresh handshake initiation every {@code REKEY_TIMEOUT_MILLIS} (5
   * s) until a response arrives or {@code REKEY_ATTEMPT_TIME_MILLIS} (90 s) have elapsed. Failure
   * semantics follow the Rust SNAP client:
   *
   * <ul>
   *   <li>Initial connect: a failure throws an {@link IOException}; the tunnel stays usable and the
   *       next call starts a new handshake.
   *   <li>Re-handshake: a failure throws an {@link IOException} and the next call (or keepalive
   *       tick) tries again, until the failures have lasted for {@code REHANDSHAKE_BUDGET_MILLIS}
   *       (600 s) or a failure is permanent. Then the tunnel is closed for good (like {@link
   *       #close()}) and every subsequent call throws a {@link ClosedChannelException} whose cause
   *       is the failure.
   *   <li>A re-handshake that yields a different assigned address than the current session is a
   *       permanent failure (like the Rust client's {@code StopReason::AddressChanged}): the new
   *       session is not installed and the tunnel is closed for good.
   * </ul>
   *
   * @throws ClosedChannelException if the tunnel has been closed.
   * @throws IOException if the handshake or identity registration failed, or on other I/O errors.
   */
  synchronized void ensureConnected() throws IOException {
    ensureOpen();
    SnapSession session = sessions.current;
    if (session != null) {
      long ageNanos = session.ageNanos(nanoClock.getAsLong());
      if (forceRehandshake) {
        log.info("SNAP data plane seems unresponsive, re-handshaking");
      } else if (ageNanos < REKEY_AFTER_NANOS) {
        return;
      } else {
        log.info(
            "SNAP session expired after {}s, re-handshaking",
            TimeUnit.NANOSECONDS.toSeconds(ageNanos));
      }
    }
    forceRehandshake = false;

    long attemptStartNanos = System.nanoTime();
    try {
      handshake();
      rehandshakeStartNanos = -1;
    } catch (SnapHandshakeException e) {
      if (session != null) {
        if (rehandshakeStartNanos == -1) {
          rehandshakeStartNanos = attemptStartNanos;
        }
        long failingMillis =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rehandshakeStartNanos);
        if (e.isPermanent() || failingMillis >= rehandshakeBudgetMillis) {
          log.error("Cannot re-establish SNAP tunnel, closing it: {}", e.getMessage());
          closeForGood(e);
        }
      }
      throw e;
    }
  }

  private void handshake() throws IOException {
    ensureIdentityRegistered();
    synchronized (stateLock) {
      unauthenticatedResponses = 0;
    }

    long attemptDeadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(rekeyAttemptTimeMillis);
    IOException lastSendError = null;
    NoiseHandshake.Initiation state = null;
    try {
      for (int attempt = 1; ; attempt++) {
        // Like WireGuard, every retransmission is a fresh handshake initiation with a new sender
        // index and ephemeral key.
        NoiseHandshake.Initiation next = buildHandshakeInit();
        AuthenticatedResponse response;
        synchronized (stateLock) {
          // A response to the previous init may have been handed over just after its wait timed
          // out. Use it instead of discarding it.
          response = handshakeResult;
          if (response == null) {
            // From now on, processIncoming() ignores responses to earlier inits.
            handshakePending = true;
            handshakeIndex = next.localIndex;
            handshakeInit = next;
            handshakeCookieReply = null;
          }
        }
        if (response != null) {
          completeHandshake(response);
          return;
        }
        state = next;
        try {
          sendToDataPlane(state.packet);
          checkIPv4Bound();
        } catch (ClosedChannelException | SnapHandshakeException e) {
          throw e;
        } catch (IOException e) {
          // A transient error, e.g. network unreachable: wait until the retransmission is due.
          log.warn("Failed to send SNAP handshake initiation: {}", e.getMessage());
          lastSendError = e;
        }
        long retransmitAtNanos =
            Math.min(
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(rekeyTimeoutMillis),
                attemptDeadlineNanos);
        response = awaitHandshakeResponse(state, retransmitAtNanos);
        if (response != null) {
          completeHandshake(response);
          return;
        }
        if (System.nanoTime() - attemptDeadlineNanos >= 0) {
          int unauthenticated;
          synchronized (stateLock) {
            unauthenticated = unauthenticatedResponses;
          }
          String hint =
              unauthenticated == 0
                  ? ""
                  : " (" + unauthenticated + " responses failed authentication: wrong key or PSK?)";
          throw new SnapHandshakeException(
              "timed out waiting for SNAP handshake response after " + attempt + " attempts" + hint,
              false,
              lastSendError);
        }
        log.debug("No SNAP handshake response (attempt {}), retransmitting", attempt);
      }
    } finally {
      synchronized (stateLock) {
        handshakePending = false;
        handshakeInit = null;
        handshakeResult = null;
        handshakeCookieReply = null;
      }
    }
  }

  /** Builds a fresh handshake initiation with a new sender index and ephemeral key. */
  private NoiseHandshake.Initiation buildHandshakeInit() throws SnapHandshakeException {
    try {
      // The PSK may change meanwhile (token renewal); the init remembers the one it was built with.
      return NoiseHandshake.createInitiation(
          incrementLocalIndex(),
          peerStatic,
          identity.staticPrivate,
          identity.staticPublic,
          identity.presharedKey(),
          validCookie(),
          random);
    } catch (InvalidCipherTextException e) {
      throw new SnapHandshakeException("failed to build SNAP handshake initiation", true, e);
    }
  }

  /** A handshake response that has been authenticated against the init it answers. */
  private static final class AuthenticatedResponse {
    final NoiseHandshake.Initiation init;
    final WireGuardPacket.HandshakeResponse response;
    // null if the assigned address is invalid, see invalidAddress.
    final NoiseHandshake.Keys keys;
    final IllegalArgumentException invalidAddress;

    AuthenticatedResponse(
        NoiseHandshake.Initiation init,
        WireGuardPacket.HandshakeResponse response,
        NoiseHandshake.Keys keys,
        IllegalArgumentException invalidAddress) {
      this.init = init;
      this.response = response;
      this.keys = keys;
      this.invalidAddress = invalidAddress;
    }
  }

  /**
   * @return the authenticated response, or {@code null} if it could not be authenticated, e.g. a
   *     forged response or a wrong server key or PSK. Like WireGuard, such responses are dropped:
   *     the handshake keeps waiting and eventually times out.
   */
  private AuthenticatedResponse authenticate(
      NoiseHandshake.Initiation init, WireGuardPacket.HandshakeResponse response) {
    try {
      NoiseHandshake.Keys keys = NoiseHandshake.complete(init, response, identity.staticPrivate);
      return new AuthenticatedResponse(init, response, keys, null);
    } catch (InvalidCipherTextException e) {
      return null;
    } catch (IllegalArgumentException e) {
      // Authenticated, but not a valid address.
      return new AuthenticatedResponse(init, response, null, e);
    }
  }

  private void completeHandshake(AuthenticatedResponse authenticated)
      throws SnapHandshakeException {
    if (authenticated.invalidAddress != null) {
      // Retrying is not expected to help.
      throw new SnapHandshakeException(
          "invalid assigned SNAP address", true, authenticated.invalidAddress);
    }
    NoiseHandshake.Initiation init = authenticated.init;
    NoiseHandshake.Keys keys = authenticated.keys;
    InetSocketAddress localTunnelAddress = keys.assignedAddress;
    SnapSession established = sessions.current;
    if (established != null && !established.localTunnelAddress.equals(localTunnelAddress)) {
      // Like the Rust client (StopReason::AddressChanged): peers that know the old address would
      // keep replying to it, so silently adopting the new one would break them. The new session
      // is not installed (localTunnelAddress() keeps reporting the old address), and
      // ensureConnected() closes the tunnel for good because the failure is permanent.
      throw new SnapHandshakeException(
          "assigned address changed from "
              + established.localTunnelAddress
              + " to "
              + localTunnelAddress
              + " after re-handshake",
          true,
          null);
    }
    SnapSession next =
        new SnapSession(
            init.localIndex, authenticated.response.senderIndex, keys, nanoClock.getAsLong());
    // Keep the replaced session for decrypting packets that are still in flight.
    sessions = new Sessions(next, sessions.current);
    // The response is an authenticated packet from the data plane.
    lastReceivedNanos = nanoClock.getAsLong();
    wantHandshake = false;
    log.info("SNAP tunnel established, assigned address: {}", localTunnelAddress);
    startKeepaliveTimer();
  }

  private void checkIPv4Bound() throws IOException {
    if (channelFamilyChecked) {
      return;
    }
    // The send of the handshake init implicitly binds an unbound channel -- this is the first point
    // where a caller-supplied (or platform-default-opened) channel's actually resolved address
    // family is knowable, since a family-unspecified DatagramChannel does not reliably expose what
    // it will bind to beforehand (this is platform/JVM-dependent, see the constructor).
    // SNAP's dataplane is IPv4-only, so failing fast here with a clear error beats silently waiting
    // out the receive-timeout for a handshake response that an IPv6-bound socket will never see.
    InetSocketAddress boundAddress = (InetSocketAddress) channel.getLocalAddress();
    if (boundAddress == null) {
      return;
    }
    if (boundAddress.getAddress() instanceof Inet6Address) {
      throw new SnapHandshakeException(
          "SNAP requires an IPv4 socket, but the channel is bound to " + boundAddress, true, null);
    }
    // The address family of a bound channel does not change.
    channelFamilyChecked = true;
  }

  /**
   * Waits for the response to the pending handshake init. A concurrent {@link #receivePacket} may
   * read the response from the channel, in which case it hands it over via {@link
   * #processIncoming}. Conversely, data packets read here are queued for {@link #receivePacket}
   * rather than dropped.
   *
   * <p>If the data plane is under load, it answers the init with a cookie reply (read by either
   * thread). The init is then resent once, with a mac2 computed from the cookie.
   *
   * @param init the handshake init that was sent
   * @param deadlineNanos deadline in terms of {@link System#nanoTime()}
   * @return the response or {@code null} if none arrived before the deadline.
   */
  private AuthenticatedResponse awaitHandshakeResponse(
      NoiseHandshake.Initiation init, long deadlineNanos) throws IOException {
    boolean resentWithCookie = false;
    while (true) {
      WireGuardPacket.CookieReply cookieReply;
      synchronized (stateLock) {
        if (handshakeResult != null) {
          return handshakeResult;
        }
        cookieReply = handshakeCookieReply;
        handshakeCookieReply = null;
      }
      // The data plane is under load and demands a valid mac2: resend this init once with the
      // cookie. Further retries are left to the retransmissions, which use the stored cookie too.
      if (cookieReply != null && consumeCookieReply(cookieReply, init.mac1) && !resentWithCookie) {
        NoiseHandshake.setMac2(init.packet, validCookie());
        resentWithCookie = true;
        try {
          sendToDataPlane(init.packet);
          log.debug("Received SNAP cookie reply, resent handshake init with mac2");
        } catch (ClosedChannelException e) {
          throw e;
        } catch (IOException e) {
          // Transient, like a failed retransmission: the next retransmission tries again.
          log.warn("Failed to resend SNAP handshake initiation: {}", e.getMessage());
        }
        continue;
      }
      byte[] wg = readFromDataPlane(handshakeBuffer);
      if (wg != null) {
        byte[] scion = processIncoming(wg);
        if (scion != null) {
          enqueueReceived(scion);
        }
        continue;
      }
      long remainingNanos = deadlineNanos - System.nanoTime();
      if (remainingNanos <= 0) {
        return null;
      }
      // Blocks (no busy-polling) until data arrives, a concurrent receivePacket() hands over the
      // response (and wakes this selector), or the deadline is reached.
      try {
        handshakeSelector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
        handshakeSelector.selectedKeys().clear();
      } catch (ClosedSelectorException e) {
        // close() ran concurrently. Report it as a checked exception, like the channel would.
        throw new ClosedChannelException();
      }
      // Selector.select() returns immediately while the interrupt status is set, so stop here
      // instead of spinning until the deadline (consistent with receivePacket()).
      if (Thread.currentThread().isInterrupted()) {
        throw closeByInterrupt();
      }
    }
  }

  /**
   * Reads the next datagram from the SNAP data plane, skipping datagrams from other sources.
   *
   * @return the datagram or null if none is available.
   */
  private byte[] readFromDataPlane(ByteBuffer buf) throws IOException {
    while (true) {
      buf.clear();
      InetSocketAddress srcAddress = (InetSocketAddress) channel.receive(buf);
      if (srcAddress == null) {
        return null;
      }
      if (!dataPlaneAddress.equals(srcAddress)) {
        log.debug("SNAP receive: ignoring packet from unexpected source {}", srcAddress);
        continue;
      }
      buf.flip();
      byte[] wg = new byte[buf.remaining()];
      buf.get(wg);
      return wg;
    }
  }

  /**
   * Processes a datagram received from the data plane, regardless of which thread read it. A
   * handshake response or cookie reply is handed to the pending handshake (if it matches), a data
   * packet is decrypted.
   *
   * @return the decrypted SCION packet, or null if the datagram was not a valid data packet.
   */
  private byte[] processIncoming(byte[] wg) {
    int type = WireGuardPacket.packetType(wg);
    if (type == WireGuardPacket.TYPE_HANDSHAKE_RESPONSE) {
      WireGuardPacket.HandshakeResponse response = WireGuardPacket.parseHandshakeResponse(wg);
      NoiseHandshake.Initiation init;
      synchronized (stateLock) {
        if (response == null
            || !handshakePending
            || handshakeResult != null
            || response.receiverIndex != handshakeIndex) {
          log.debug("SNAP receive: ignoring unexpected handshake response");
          return null;
        }
        init = handshakeInit;
      }
      // Outside the lock: this is two X25519 operations.
      AuthenticatedResponse authenticated = authenticate(init, response);
      if (authenticated == null) {
        log.debug("SNAP receive: ignoring handshake response that failed authentication");
        synchronized (stateLock) {
          unauthenticatedResponses++;
        }
        return null;
      }
      synchronized (stateLock) {
        // The handshake may have moved on to a new init (or ended) meanwhile.
        if (!handshakePending || handshakeResult != null || handshakeInit != init) {
          log.debug("SNAP receive: ignoring outdated handshake response");
          return null;
        }
        handshakeResult = authenticated;
      }
      handshakeSelector.wakeup();
      return null;
    }
    if (type == WireGuardPacket.TYPE_COOKIE_REPLY) {
      WireGuardPacket.CookieReply reply = WireGuardPacket.parseCookieReply(wg);
      synchronized (stateLock) {
        if (reply != null && handshakePending && reply.receiverIndex == handshakeIndex) {
          // A newer reply replaces one the waiter has not taken yet.
          handshakeCookieReply = reply;
        } else {
          log.debug("SNAP receive: ignoring unexpected cookie reply");
          return null;
        }
      }
      handshakeSelector.wakeup();
      return null;
    }
    return decrypt(wg);
  }

  private void enqueueReceived(byte[] scion) {
    synchronized (stateLock) {
      if (receivedQueue.size() >= MAX_QUEUED_PACKETS) {
        log.debug("SNAP receive: queue full, dropping packet");
        return;
      }
      receivedQueue.add(scion);
    }
    // Wake a receivePacket() (or an external selector) that may be blocked in select() while this
    // packet was consumed here.
    selector.wakeup();
    for (Selector s : wakeupSelectors) {
      s.wakeup();
    }
  }

  private byte[] pollReceived() {
    synchronized (stateLock) {
      return receivedQueue.poll();
    }
  }

  private void startKeepaliveTimer() {
    if (keepaliveTimer != null || isClosed()) {
      return;
    }
    ScheduledThreadPoolExecutor timer =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "SNAP-keepalive-" + dataPlaneAddress);
              t.setDaemon(true);
              return t;
            });
    keepaliveTimer = timer;
    scheduleKeepalive(keepaliveIntervalNanos);
  }

  private void scheduleKeepalive(long delayNanos) {
    ScheduledExecutorService timer = keepaliveTimer;
    if (isClosed() || timer == null) {
      return;
    }
    try {
      timer.schedule(this::keepaliveTick, delayNanos, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      // close() shut the timer down concurrently.
    }
  }

  private void keepaliveTick() {
    if (isClosed() || !channel.isOpen()) {
      ScheduledExecutorService timer = keepaliveTimer;
      if (timer != null) {
        timer.shutdown();
      }
      return;
    }
    long nextDelayNanos = keepaliveIntervalNanos;
    try {
      nextDelayNanos = sendKeepaliveIfIdle();
    } catch (IOException | RuntimeException e) {
      if (isClosed()) {
        // close() was called concurrently, or the failed re-handshake closed the tunnel for good
        // (already logged by ensureConnected()). Either way the timer has been shut down.
        log.debug("SNAP keepalive stopped: {}", e.toString());
        return;
      }
      // Includes a failed session renewal (after its retransmissions); the next tick tries again
      // until the re-handshake budget is spent.
      log.warn("SNAP keepalive failed: {}", e.toString());
    }
    scheduleKeepalive(nextDelayNanos);
  }

  /**
   * Requests a renewal if the session is due for rekey or the data plane seems unresponsive (see
   * {@link #DEAD_PEER_TIMEOUT_NANOS}), otherwise sends a WireGuard keepalive (data packet with
   * empty plaintext) if nothing was sent for one keepalive interval. Like WireGuard's persistent
   * keepalive, any outgoing packet resets the idle time.
   *
   * @return nanoseconds until the next check
   */
  private long sendKeepaliveIfIdle() throws IOException {
    long intervalNanos = keepaliveIntervalNanos;
    SnapSession session = sessions.current;
    if (session == null) {
      return intervalNanos;
    }
    if (session.ageNanos(nanoClock.getAsLong()) >= REKEY_AFTER_NANOS) {
      // Otherwise, only sending, receiving and sourceAddress() request a renewal. A receive-only
      // application, e.g. one blocked in receivePacket(), never does, so without this the session
      // would expire and the keepalives would be sent with keys the data plane rejects. The
      // renewal runs on this (single) timer thread right after this tick; its handshake init
      // counts as outgoing traffic, so no keepalive is needed. A failure is retried on the next
      // tick, until the tunnel is closed for good.
      requestRenewal();
      return intervalNanos;
    }
    if (isPeerDead()) {
      log.info(
          "SNAP: no packet from the data plane for {} s after sending data",
          TimeUnit.NANOSECONDS.toSeconds(nanoClock.getAsLong() - lastReceivedNanos));
      forceRehandshake = true;
      requestRenewal();
      return intervalNanos;
    }
    long idleNanos = nanoClock.getAsLong() - lastSendNanos;
    long nextNanos;
    if (idleNanos < intervalNanos) {
      nextNanos = intervalNanos - idleNanos;
    } else {
      log.debug("SNAP sending keepalive to {}", dataPlaneAddress);
      sendToDataPlane(encrypt(new byte[0]));
      nextNanos = intervalNanos;
    }
    if (wantHandshake) {
      // Check again when the peer would count as dead.
      long untilDeadNanos = lastReceivedNanos + DEAD_PEER_TIMEOUT_NANOS - nanoClock.getAsLong();
      nextNanos = Math.min(nextNanos, Math.max(1, untilDeadNanos));
    }
    return nextNanos;
  }

  /** Records an authenticated packet (including keepalives) for dead-peer detection. */
  private byte[] recordReceived(byte[] plaintext) {
    if (plaintext != null) {
      lastReceivedNanos = nanoClock.getAsLong();
      wantHandshake = false;
    }
    return plaintext;
  }

  /**
   * Like scion-sdk (wgx-proto's Timers::decide()): data was sent after the last packet was
   * received, and nothing was received for {@link #DEAD_PEER_TIMEOUT_NANOS}. True only once per
   * such episode: the next data packet sent re-arms it, a received packet disarms it.
   */
  private boolean isPeerDead() {
    long now = nanoClock.getAsLong();
    if (wantHandshake
        && lastDataSentNanos - lastReceivedNanos > 0
        && now - lastReceivedNanos >= DEAD_PEER_TIMEOUT_NANOS) {
      wantHandshake = false;
      return true;
    }
    return false;
  }

  byte[] encrypt(byte[] scionPacket) {
    SnapSession session = sessions.current;
    if (session == null) {
      throw new IllegalStateException("SNAP tunnel not connected");
    }
    return session.encrypt(scionPacket);
  }

  // Not `synchronized`: it is called by receivePacket() while another thread may hold the instance
  // lock for a whole handshake. It only reads the (immutable, volatile) session references.
  byte[] decrypt(byte[] wireguardPacket) {
    Sessions both = sessions;
    SnapSession cur = both.current;
    SnapSession prev = both.previous;
    if (cur == null) {
      log.debug("SNAP decrypt: not established");
      return null;
    }
    WireGuardPacket.DataPacket packet = WireGuardPacket.parseDataPacket(wireguardPacket);
    if (packet == null) {
      int type = WireGuardPacket.packetType(wireguardPacket);
      log.debug("SNAP decrypt: not a data packet (type={})", type);
      return null;
    }
    if (packet.receiverIndex == cur.localIndex) {
      return recordReceived(cur.decrypt(packet));
    }
    if (prev != null
        && packet.receiverIndex == prev.localIndex
        && prev.ageNanos(nanoClock.getAsLong()) < REJECT_AFTER_NANOS) {
      return recordReceived(prev.decrypt(packet));
    }
    log.debug(
        "SNAP decrypt: receiverIndex mismatch: got {} expected {}",
        packet.receiverIndex,
        cur.localIndex);
    return null;
  }

  InetSocketAddress localTunnelAddress() {
    SnapSession session = sessions.current;
    return session == null ? null : session.localTunnelAddress;
  }

  // Not `synchronized`: a renewal holds the instance lock for a whole handshake, while sending
  // continues with the current session. SnapSession.encrypt() and the channel are thread-safe.
  int sendPacket(byte[] scionPacket) throws IOException {
    ensureUsableSession();
    byte[] datagram = encrypt(scionPacket);
    int sent = sendToDataPlane(datagram);
    // Like scion-sdk's send(): if the socket's send buffer is full, a blocking tunnel waits until
    // the socket is writable and retries; a non-blocking one reports 0 (nothing sent), like a
    // non-blocking DatagramChannel.
    while (sent == 0 && blocking) {
      awaitWritable();
      sent = sendToDataPlane(datagram);
    }
    if (sent > 0 && scionPacket.length > 0) {
      lastDataSentNanos = nanoClock.getAsLong();
      wantHandshake = true;
    }
    // The channel is non-blocking, so send() is all-or-nothing: either the whole encrypted
    // datagram went out or none of it did (sent == 0). Report the SCION-level byte count, since
    // that -- not the encrypted wire size -- is what callers (e.g. ScionDatagramChannel.send())
    // expect back.
    return sent > 0 ? scionPacket.length : sent;
  }

  /** Waits until the channel may be writable (blocking mode only). */
  private void awaitWritable() throws IOException {
    ensureOpen();
    synchronized (writeSelector) {
      try {
        writeSelector.select(WRITABLE_POLL_MILLIS);
        writeSelector.selectedKeys().clear();
      } catch (ClosedSelectorException e) {
        throw closedCause != null ? closedException() : new ClosedChannelException();
      }
    }
    if (Thread.currentThread().isInterrupted()) {
      throw closeByInterrupt();
    }
  }

  /**
   * Sends a datagram to the data plane and records the time for the keepalive.
   *
   * @return the number of bytes sent, either all or 0
   */
  private int sendToDataPlane(byte[] datagram) throws IOException {
    int sent = channel.send(ByteBuffer.wrap(datagram), dataPlaneAddress);
    if (sent > 0) {
      lastSendNanos = nanoClock.getAsLong();
    }
    return sent;
  }

  // Deliberately not `synchronized`: this method must not hold the instance lock for its whole
  // (potentially indefinite, in blocking mode) duration, or a blocked receive would starve a
  // renewal -- a plain DatagramChannel allows one concurrent reader and one writer.
  InetSocketAddress receivePacket(ByteBuffer buffer) throws IOException {
    ensureUsableSession();
    try {
      return receiveConnected(buffer);
    } catch (ClosedChannelException e) {
      // The tunnel may have been closed for good while this call was blocked.
      throw closedCause != null ? closedException() : e;
    }
  }

  private InetSocketAddress receiveConnected(ByteBuffer buffer) throws IOException {
    while (true) {
      // Packets that a concurrent handshake read from the channel come first.
      byte[] scion = pollReceived();
      if (scion == null) {
        byte[] wg;
        synchronized (receiveBuffer) {
          wg = readFromDataPlane(receiveBuffer);
        }
        if (wg == null) {
          if (!blocking) {
            return null;
          }
          // Waits (without busy-polling) until data may be available. If close() runs
          // concurrently, the selector wakes immediately and the next channel.receive() call
          // throws ClosedChannelException, propagating naturally instead of looping forever.
          awaitReadable(Long.MAX_VALUE);
          // JDK 11+'s non-blocking receive() no longer throws ClosedByInterruptException just
          // because the thread's interrupt status is set (JDK 8 did); since Selector.select() never
          // clears that status either, awaitReadable() would otherwise return instantly forever,
          // spinning this loop instead of terminating.
          if (Thread.currentThread().isInterrupted()) {
            throw closeByInterrupt();
          }
          continue;
        }
        scion = processIncoming(wg);
        if (scion == null) {
          continue;
        }
      }
      if (scion.length == 0) {
        // WireGuard keepalive: an authenticated data packet with empty plaintext. Never deliver.
        continue;
      }
      if (scion.length > buffer.remaining()) {
        // Drop the packet, like the Rust client does. Throwing here would let any remote sender
        // abort receive() with an oversized packet. A truncated SCION packet would be useless.
        log.debug(
            "SNAP receivePacket: dropping packet of {} bytes, receive buffer has only {} bytes",
            scion.length,
            buffer.remaining());
        continue;
      }
      buffer.put(scion);
      return dataPlaneAddress;
    }
  }

  /**
   * @return the cookie of the last cookie reply, or {@code null} if there is none or it has
   *     expired.
   */
  private byte[] validCookie() {
    if (cookie != null
        && nanoClock.getAsLong() - cookieReceivedNanos >= NoiseHandshake.COOKIE_VALID_NANOS) {
      cookie = null;
    }
    return cookie;
  }

  /**
   * Decrypts a cookie reply to the pending handshake init and stores the cookie. The caller has
   * already checked the receiver index.
   *
   * @param reply the cookie reply
   * @param lastMac1 mac1 of the last handshake init sent, the AAD of the encrypted cookie
   * @return true if the cookie reply could be decrypted
   */
  private boolean consumeCookieReply(WireGuardPacket.CookieReply reply, byte[] lastMac1) {
    try {
      cookie = NoiseHandshake.decryptCookie(reply, peerStatic, lastMac1);
      cookieReceivedNanos = nanoClock.getAsLong();
      return true;
    } catch (InvalidCipherTextException e) {
      log.debug("Ignoring SNAP cookie reply that failed to decrypt");
      return false;
    }
  }

  // Like the Rust client (ana-gotatun's Handshake::inc_index()): the upper 24 bits stay fixed (here
  // random, see the constructor), the low 8 bits count up cyclically.
  private int incrementLocalIndex() {
    int index = nextIndex;
    int idx8 = index & 0xff;
    nextIndex = (index & ~0xff) | ((idx8 + 1) & 0xff);
    return nextIndex;
  }

  /**
   * The current session, used for sending and receiving, and the previous one (the session before
   * the last re-handshake), used only for receiving packets that were in flight.
   */
  private static final class Sessions {
    static final Sessions NONE = new Sessions(null, null);
    final SnapSession current;
    final SnapSession previous;

    Sessions(SnapSession current, SnapSession previous) {
      this.current = current;
      this.previous = previous;
    }
  }

  /**
   * Creates tunnels. Tests can replace the clock and shorten the timings, so that they don't have
   * to wait for the defaults.
   */
  static final class Builder {
    private final InetSocketAddress dataPlaneAddress;
    private final byte[] peerStatic;
    private DatagramChannel channel;
    private SnapIdentity identity;
    private LongSupplier nanoClock = System::nanoTime;
    private long keepaliveIntervalMillis = DEFAULT_KEEPALIVE_INTERVAL_MILLIS;
    private long rekeyTimeoutMillis = REKEY_TIMEOUT_MILLIS;
    private long rekeyAttemptTimeMillis = REKEY_ATTEMPT_TIME_MILLIS;
    private long rehandshakeBudgetMillis = REHANDSHAKE_BUDGET_MILLIS;

    private Builder(InetSocketAddress dataPlaneAddress, byte[] peerStatic) {
      this.dataPlaneAddress = dataPlaneAddress;
      this.peerStatic = peerStatic;
    }

    /**
     * The real channel to carry SNAP/WireGuard traffic. Default: a fresh IPv4 channel. Either way
     * it is left unbound -- binding is always the caller's responsibility, so a caller needing a
     * specific port or the SCION dispatcher range can bind before the tunnel sends/receives.
     */
    Builder channel(DatagramChannel channel) {
      this.channel = channel;
      return this;
    }

    /**
     * The client identity; it may be shared with other tunnels and is not closed by the tunnel.
     * Default: an unregistered identity of this tunnel only.
     */
    Builder identity(SnapIdentity identity) {
      this.identity = identity;
      return this;
    }

    /**
     * Time source used to decide when the session must be renewed and when a keepalive is due;
     * default: {@link System#nanoTime()}.
     */
    Builder nanoClock(LongSupplier nanoClock) {
      this.nanoClock = nanoClock;
      return this;
    }

    Builder keepaliveInterval(long millis) {
      if (millis <= 0) {
        throw new IllegalArgumentException("keepalive interval must be positive: " + millis);
      }
      this.keepaliveIntervalMillis = millis;
      return this;
    }

    Builder rekeyTimeout(long millis) {
      this.rekeyTimeoutMillis = millis;
      return this;
    }

    Builder rekeyAttemptTime(long millis) {
      this.rekeyAttemptTimeMillis = millis;
      return this;
    }

    Builder rehandshakeBudget(long millis) {
      this.rehandshakeBudgetMillis = millis;
      return this;
    }

    SnapTunnel build() {
      return new SnapTunnel(this);
    }
  }
}
