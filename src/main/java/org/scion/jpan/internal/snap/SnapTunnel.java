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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.digests.Blake2sDigest;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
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
public class SnapTunnel {

  private static final Logger log = LoggerFactory.getLogger(SnapTunnel.class);

  private static final byte[] LABEL_MAC1 =
      "mac1----".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
  private static final byte[] LABEL_COOKIE =
      "cookie--".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
  private static final byte[] INITIAL_CHAIN_KEY =
      new byte[] {
        96,
        (byte) 226,
        109,
        (byte) 174,
        (byte) 243,
        39,
        (byte) 239,
        (byte) 192,
        46,
        (byte) 195,
        53,
        (byte) 226,
        (byte) 160,
        37,
        (byte) 210,
        (byte) 208,
        22,
        (byte) 235,
        66,
        6,
        (byte) 248,
        114,
        119,
        (byte) 245,
        45,
        56,
        (byte) 209,
        (byte) 152,
        (byte) 139,
        120,
        (byte) 205,
        54
      };
  private static final byte[] INITIAL_CHAIN_HASH =
      new byte[] {
        34,
        17,
        (byte) 179,
        97,
        8,
        26,
        (byte) 197,
        102,
        105,
        18,
        67,
        (byte) 219,
        69,
        (byte) 138,
        (byte) 213,
        50,
        45,
        (byte) 156,
        108,
        102,
        34,
        (byte) 147,
        (byte) 232,
        (byte) 183,
        14,
        (byte) 225,
        (byte) 156,
        101,
        (byte) 186,
        7,
        (byte) 158,
        (byte) 243
      };
  private static final int KEY_LEN = 32;
  private static final int TIMESTAMP_LEN = 12;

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
  private static final long REJECT_AFTER_NANOS = TimeUnit.SECONDS.toNanos(180);

  /** Max number of decrypted packets buffered while a handshake reads from the underlay. */
  private static final int MAX_QUEUED_PACKETS = 256;

  private static final int MAX_DATAGRAM_SIZE = 65535;

  /**
   * A cookie from a cookie reply is valid for 120s (the responder rotates its cookie secret every
   * two minutes); like the WireGuard reference implementation, stop using it 5s early to allow for
   * latency.
   */
  private static final long COOKIE_VALID_NANOS = TimeUnit.SECONDS.toNanos(120 - 5);

  /** Offset of mac2 in a handshake init, i.e. length of the data covered by mac2. */
  private static final int HANDSHAKE_INIT_MAC2_OFFSET = WireGuardPacket.HANDSHAKE_INIT_LEN - 16;

  // Handshake/registration retry timings, mirroring gotatun's timers and the scion-sdk SNAP
  // client. Tests can shorten them with a Builder. Unlike the session lifetime (see nanoClock),
  // these are timeouts of real waits and are measured with System.nanoTime(), so they
  // also work while a test freezes or fast-forwards nanoClock.

  /** REKEY_TIMEOUT: a handshake init is retransmitted if no response arrived within this time. */
  private static final long REKEY_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(5);

  /** REKEY_ATTEMPT_TIME: a single handshake gives up after this time. */
  private static final long REKEY_ATTEMPT_TIME_MILLIS = TimeUnit.SECONDS.toMillis(90);

  /**
   * REHANDSHAKE_BUDGET: how long a previously established tunnel keeps trying to re-establish its
   * session before it is closed for good.
   */
  private static final long REHANDSHAKE_BUDGET_MILLIS = TimeUnit.SECONDS.toMillis(600);

  /** Exponential backoff for identity registration: 1s, 1.2s, 1.44s, ..., at most 20s. */
  private static final long REGISTRATION_MIN_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(1);

  private static final long REGISTRATION_MAX_DELAY_MILLIS = TimeUnit.SECONDS.toMillis(20);
  private static final double REGISTRATION_BACKOFF_FACTOR = 1.2;

  /** The Rust client uses half of its 10 attempts for the initial registration. */
  static final int REGISTRATION_MAX_ATTEMPTS = 5;

  private final long rekeyTimeoutMillis;
  private final long rekeyAttemptTimeMillis;
  private final long rehandshakeBudgetMillis;
  private final long registrationMinDelayMillis;

  private final DatagramChannel underlay;
  private final Selector selector;
  // Used only by the handshake waiter in ensureConnected() (which runs under the instance lock), so
  // it never contends with a receivePacket() thread blocked in a select() on `selector`.
  private final Selector handshakeSelector;
  private final InetSocketAddress firstHop;
  private final byte[] peerStatic;
  private final SnapControlClient snapControlClient;
  private final SecureRandom random = new SecureRandom();

  private final Runnable tokenRenewalListener = this::onTokenRenewed;

  // Static identity — generated once, reused across re-handshakes and re-registrations (like the
  // Rust client).
  private final X25519PrivateKeyParameters localStaticPrivate;
  private final byte[] localStaticPublic;
  // PSK share from the last registration of the static identity; null until it is registered.
  // Replaced after a token renewal, see onTokenRenewed(). A handshake init uses the PSK that was
  // current when it was built, see InitState.
  private volatile byte[] presharedKey;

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
  private volatile ScheduledExecutorService keepaliveTimer;
  // Counted down by close(), which also happens when the tunnel is closed for good (see
  // closedCause). Afterwards, the keepalive timer stops and ensureConnected() throws. A
  // registration
  // backoff waits on it, so that close() ends the backoff at once.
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
  // Whichever thread reads a datagram from the underlay processes it: handshake responses are
  // handed to the waiting handshake, data packets read by the handshake waiter are queued for
  // receivePacket().
  private boolean handshakePending;
  private int handshakeIndex;
  private WireGuardPacket.HandshakeResponse handshakeResponse;
  // A cookie reply to the pending handshake init, handed over like handshakeResponse. Only the
  // handshake waiter decrypts it and resends the init.
  private WireGuardPacket.CookieReply handshakeCookieReply;
  private final ArrayDeque<byte[]> receivedQueue = new ArrayDeque<>();

  // Last cookie received in a cookie reply, used to compute mac2 of handshake inits while the
  // data plane is under load. Only accessed under the instance lock.
  private byte[] cookie;
  private long cookieReceivedNanos;

  // Emulated blocking mode for receivePacket() -- see configureBlocking(). The real underlay
  // channel always stays non-blocking at the OS/NIO level; this only controls whether
  // receivePacket() waits (via the selector) instead of returning null immediately.
  private volatile boolean blocking;

  /**
   * @param underlay The real channel to carry SNAP/WireGuard traffic; if null, a fresh one is
   *     opened. Either way it is left unbound -- binding is always the caller's responsibility, so
   *     a caller needing a specific port or the SCION dispatcher range can bind before this session
   *     sends/receives.
   */
  public SnapTunnel(
      DatagramChannel underlay,
      InetSocketAddress firstHop,
      byte[] peerStatic,
      SnapControlClient snapControlClient) {
    this(builder(firstHop, peerStatic).underlay(underlay).controlClient(snapControlClient));
  }

  /** For testing: see {@link Builder}. */
  static Builder builder(InetSocketAddress firstHop, byte[] peerStatic) {
    return new Builder(firstHop, peerStatic);
  }

  private SnapTunnel(Builder builder) {
    this.firstHop = builder.firstHop;
    this.peerStatic = builder.peerStatic;
    this.snapControlClient = builder.controlClient;
    this.nanoClock = builder.nanoClock;
    this.keepaliveIntervalNanos = TimeUnit.MILLISECONDS.toNanos(builder.keepaliveIntervalMillis);
    this.rekeyTimeoutMillis = builder.rekeyTimeoutMillis;
    this.rekeyAttemptTimeMillis = builder.rekeyAttemptTimeMillis;
    this.rehandshakeBudgetMillis = builder.rehandshakeBudgetMillis;
    this.registrationMinDelayMillis = builder.registrationMinDelayMillis;
    this.localStaticPrivate = new X25519PrivateKeyParameters(random);
    this.localStaticPublic = localStaticPrivate.generatePublicKey().getEncoded();
    if (snapControlClient != null) {
      // Like the Rust client: re-register the identity after every token renewal.
      snapControlClient.getTokenSource().addRenewalListener(tokenRenewalListener);
    }
    try {
      this.underlay =
          builder.underlay != null
              ? builder.underlay
              : DatagramChannel.open(StandardProtocolFamily.INET);
      this.underlay.configureBlocking(false);
      this.selector = Selector.open();
      this.underlay.register(this.selector, SelectionKey.OP_READ);
      this.handshakeSelector = Selector.open();
      this.underlay.register(this.handshakeSelector, SelectionKey.OP_READ);
    } catch (IOException e) {
      throw new ScionRuntimeException("failed to open SNAP underlay socket", e);
    }
  }

  /**
   * Configures whether {@link #receivePacket} blocks until data is available or returns {@code
   * null} immediately -- mirrors {@link DatagramChannel#configureBlocking}. The real underlay
   * channel always stays non-blocking at the OS/NIO level; "blocking" is emulated at this level.
   */
  public void configureBlocking(boolean block) {
    this.blocking = block;
  }

  public boolean isBlocking() {
    return blocking;
  }

  /**
   * Blocks (without busy-polling) until the channel may have data ready, or the timeout elapses.
   * Callers loop on {@link #receivePacket} and retry after this returns, since a non-blocking
   * {@code receive()} returning {@code null} doesn't mean no data will ever arrive.
   */
  public void awaitReadable(long timeoutMillis) throws IOException {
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
   * external {@link Selector} instead of polling via {@link #awaitReadable}. Never read/write it
   * directly -- use {@link #sendPacket}/{@link #receivePacket}, which handle encryption; this is
   * only a readiness signal.
   */
  public DatagramChannel transportChannel() {
    return underlay;
  }

  /**
   * Releases the underlay socket, its selectors and the keepalive timer. Safe to call twice.
   * Afterwards, {@link #ensureConnected()} throws {@link ClosedChannelException}.
   */
  public void close() {
    closedLatch.countDown();
    if (snapControlClient != null) {
      snapControlClient.getTokenSource().removeRenewalListener(tokenRenewalListener);
    }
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
      underlay.close();
    } catch (IOException e) {
      log.warn("Error closing SNAP tunnel underlay channel", e);
    }
  }

  /**
   * Closes the tunnel for good after its session could not be re-established. Like {@link
   * #close()}, this stops the keepalive timer and releases the underlay, so that a concurrently
   * blocked {@link #receivePacket} terminates; later calls throw {@link SnapTunnelClosedException}.
   */
  private void closeForGood(SnapHandshakeException cause) {
    closedCause = cause;
    close();
  }

  /**
   * @throws SnapTunnelClosedException if the tunnel has been closed for good.
   * @throws ClosedChannelException if the tunnel has been closed with {@link #close()}.
   */
  private void ensureOpen() throws ClosedChannelException {
    if (isClosed()) {
      SnapHandshakeException cause = closedCause;
      throw cause != null ? new SnapTunnelClosedException(cause) : new ClosedChannelException();
    }
  }

  /** Called under the instance lock. */
  private void ensureIdentityRegistered() throws IOException {
    if (presharedKey != null) {
      return;
    }
    byte[] pskShare = snapControlClient != null ? registerIdentityWithRetries() : null;
    presharedKey = pskShare == null ? new byte[32] : pskShare;
    log.debug("Registered identity, PSK share null={}", pskShare == null);
  }

  /**
   * Called (on the token source's thread) after the SNAP token has been renewed: re-registers the
   * (unchanged) static identity with the new token so that the registration on the SNAP control
   * plane stays valid.
   *
   * <p>This deliberately does not take the instance lock: a handshake holds that lock for up to
   * {@code REKEY_ATTEMPT_TIME_MILLIS} and must not delay (or be delayed by) the token source's
   * thread. Only the PSK changes, and it is replaced atomically. Renewal listeners are called
   * sequentially on one thread, and the first registration happens only once (under the instance
   * lock), so a plain write of the volatile field suffices here.
   */
  private void onTokenRenewed() {
    if (presharedKey == null || isClosed()) {
      return;
    }
    try {
      byte[] pskShare = snapControlClient.registerSnapTunIdentity(localStaticPublic, null);
      presharedKey = pskShare == null ? new byte[32] : pskShare;
      log.debug("Re-registered identity after token renewal");
    } catch (RuntimeException e) {
      log.warn("Re-registering identity after token renewal failed: {}", e.toString());
    }
  }

  /** Like the Rust client, retries every failure with exponential backoff. */
  private byte[] registerIdentityWithRetries() throws IOException {
    long delayMillis = registrationMinDelayMillis;
    for (int attempt = 1; ; attempt++) {
      try {
        return snapControlClient.registerSnapTunIdentity(localStaticPublic, null);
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
      try {
        // Unlike Thread.sleep(), this returns as soon as close() is called; ensureOpen() then
        // throws.
        closedLatch.await(delayMillis, TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        // await() cleared the interrupt status. Restore it: like an interruptible NIO channel, a
        // ClosedByInterruptException leaves the thread's interrupt status set.
        Thread.currentThread().interrupt();
        close();
        throw new ClosedByInterruptException();
      }
      ensureOpen();
      delayMillis =
          Math.min(
              (long) (delayMillis * REGISTRATION_BACKOFF_FACTOR), REGISTRATION_MAX_DELAY_MILLIS);
    }
  }

  /**
   * Returns whether this tunnel is closed, i.e. {@link #sendPacket} and {@link #receivePacket} fail
   * with a {@link ClosedChannelException}. This happens when:
   *
   * <ul>
   *   <li>{@link #close()} was called, or
   *   <li>the tunnel was closed for good because its session could not be re-established (see
   *       {@link #ensureConnected()}); they then fail with {@link SnapTunnelClosedException}. This
   *       includes a re-handshake that yields a different assigned address: peers that know the
   *       previous address would keep replying to it, so the application must open a new channel
   *       (which performs a fresh initial handshake).
   * </ul>
   */
  public boolean isClosed() {
    return closedLatch.getCount() == 0;
  }

  /**
   * Performs the (re-)handshake if there is no session yet or if the current one is due for rekey.
   * The current session stays usable for receiving (and the previous one for packets in flight)
   * until the new one is established; packets arriving meanwhile are not lost.
   *
   * <p>A handshake retransmits a fresh handshake initiation every {@code REKEY_TIMEOUT_MILLIS} (5
   * s) until a response arrives or {@code REKEY_ATTEMPT_TIME_MILLIS} (90 s) have elapsed. Failure
   * semantics follow the Rust SNAP client:
   *
   * <ul>
   *   <li>Initial connect: a failure throws {@link SnapHandshakeException}; the tunnel stays usable
   *       and the next call starts a new handshake.
   *   <li>Re-handshake: a failure throws {@link SnapHandshakeException} and the next call (or
   *       keepalive tick) tries again, until the failures have lasted for {@code
   *       REHANDSHAKE_BUDGET_MILLIS} (600 s) or a failure is permanent. Then the tunnel is closed
   *       for good (like {@link #close()}) and every subsequent call throws {@link
   *       SnapTunnelClosedException}.
   *   <li>A re-handshake that yields a different assigned address than the current session is a
   *       permanent failure (like the Rust client's {@code StopReason::AddressChanged}): the new
   *       session is not installed and the tunnel is closed for good.
   * </ul>
   *
   * @throws SnapHandshakeException if the handshake or identity registration failed.
   * @throws SnapTunnelClosedException if the tunnel has been closed for good.
   * @throws IOException on other I/O errors, e.g. {@link ClosedChannelException} if the tunnel has
   *     been closed.
   */
  public synchronized void ensureConnected() throws IOException {
    ensureOpen();
    Session session = sessions.current;
    if (session != null) {
      long ageNanos = nanoClock.getAsLong() - session.establishedAtNanos;
      if (ageNanos < REKEY_AFTER_NANOS) {
        return;
      }
      log.info(
          "SNAP session expired after {}s, re-handshaking",
          TimeUnit.NANOSECONDS.toSeconds(ageNanos));
    }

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

  /** Holds the initiator state of one handshake initiation. */
  private static class InitState {
    final int localIndex;
    final X25519PrivateKeyParameters ephemeralPrivate;
    final byte[] chainingKey;
    final byte[] hash;
    final byte[] initPacket;
    // The AAD of the encrypted cookie in a cookie reply to this init.
    final byte[] mac1;
    // The PSK when this init was built; a token renewal may replace it meanwhile.
    final byte[] presharedKey;

    InitState(
        int localIndex,
        X25519PrivateKeyParameters ephemeralPrivate,
        byte[] chainingKey,
        byte[] hash,
        byte[] initPacket,
        byte[] mac1,
        byte[] presharedKey) {
      this.localIndex = localIndex;
      this.ephemeralPrivate = ephemeralPrivate;
      this.chainingKey = chainingKey;
      this.hash = hash;
      this.initPacket = initPacket;
      this.mac1 = mac1;
      this.presharedKey = presharedKey;
    }
  }

  private void handshake() throws IOException {
    ensureIdentityRegistered();

    long attemptDeadlineNanos =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(rekeyAttemptTimeMillis);
    IOException lastSendError = null;
    InitState state = null;
    try {
      for (int attempt = 1; ; attempt++) {
        // Like WireGuard, every retransmission is a fresh handshake initiation with a new sender
        // index and ephemeral key.
        InitState next = buildHandshakeInit();
        WireGuardPacket.HandshakeResponse response;
        synchronized (stateLock) {
          // A response to the previous init may have been handed over just after its wait timed
          // out. Use it instead of discarding it.
          response = handshakeResponse;
          if (response == null) {
            // From now on, processIncoming() ignores responses to earlier inits.
            handshakePending = true;
            handshakeIndex = next.localIndex;
            handshakeCookieReply = null;
          }
        }
        if (response != null) {
          completeHandshake(state, response);
          return;
        }
        state = next;
        try {
          underlay.send(ByteBuffer.wrap(state.initPacket), firstHop);
          lastSendNanos = nanoClock.getAsLong();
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
          completeHandshake(state, response);
          return;
        }
        if (System.nanoTime() - attemptDeadlineNanos >= 0) {
          throw new SnapHandshakeException(
              "timed out waiting for SNAP handshake response after " + attempt + " attempts",
              false,
              lastSendError);
        }
        log.debug("No SNAP handshake response (attempt {}), retransmitting", attempt);
      }
    } finally {
      synchronized (stateLock) {
        handshakePending = false;
        handshakeResponse = null;
        handshakeCookieReply = null;
      }
    }
  }

  /** Builds a fresh handshake initiation with a new sender index and ephemeral key. */
  private InitState buildHandshakeInit() throws SnapHandshakeException {
    try {
      X25519PublicKeyParameters peerStaticPublic = new X25519PublicKeyParameters(peerStatic, 0);

      int localIndex = incrementLocalIndex();

      X25519PrivateKeyParameters ephemeralPrivate = new X25519PrivateKeyParameters(random);
      byte[] ephemeralPublic = ephemeralPrivate.generatePublicKey().getEncoded();

      byte[] chainingKey = Arrays.copyOf(INITIAL_CHAIN_KEY, KEY_LEN);
      byte[] hash = Arrays.copyOf(INITIAL_CHAIN_HASH, KEY_LEN);
      hash = b2sHash(hash, peerStatic);
      hash = b2sHash(hash, ephemeralPublic);
      chainingKey = b2sHmac(b2sHmac(chainingKey, ephemeralPublic), new byte[] {0x01});

      byte[] temp = b2sHmac(chainingKey, diffieHellman(ephemeralPrivate, peerStaticPublic));
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      byte[] key = b2sHmac2(temp, chainingKey, new byte[] {0x02});
      byte[] encryptedStatic = aeadChaCha20Seal(key, 0, localStaticPublic, hash);

      hash = b2sHash(hash, encryptedStatic);
      temp = b2sHmac(chainingKey, diffieHellman(localStaticPrivate, peerStaticPublic));
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      key = b2sHmac2(temp, chainingKey, new byte[] {0x02});
      byte[] encryptedTimestamp = aeadChaCha20Seal(key, 0, tai64nStamp(), hash);

      hash = b2sHash(hash, encryptedTimestamp);

      byte[] noisePayload = new byte[108];
      ByteBuffer.wrap(noisePayload)
          .put(ephemeralPublic)
          .put(encryptedStatic)
          .put(encryptedTimestamp);
      byte[] mac1 = computeMac1(localIndex, noisePayload);
      byte[] initPacket =
          WireGuardPacket.buildHandshakeInit(localIndex, noisePayload, mac1, new byte[16]);
      setMac2(initPacket);
      return new InitState(
          localIndex, ephemeralPrivate, chainingKey, hash, initPacket, mac1, presharedKey);
    } catch (InvalidCipherTextException e) {
      throw new SnapHandshakeException("failed to build SNAP handshake initiation", true, e);
    }
  }

  private void completeHandshake(InitState state, WireGuardPacket.HandshakeResponse response)
      throws SnapHandshakeException {
    try {
      byte[] hash = state.hash;
      byte[] chainingKey = state.chainingKey;
      byte[] responseEphemeral = Arrays.copyOfRange(response.noisePayload68, 0, 32);
      byte[] responseSocketAddrCipher = Arrays.copyOfRange(response.noisePayload68, 32, 68);
      X25519PublicKeyParameters responseEphemeralPublic =
          new X25519PublicKeyParameters(responseEphemeral, 0);

      hash = b2sHash(hash, responseEphemeral);
      byte[] temp = b2sHmac(chainingKey, responseEphemeral);
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      temp = b2sHmac(chainingKey, diffieHellman(state.ephemeralPrivate, responseEphemeralPublic));
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      temp = b2sHmac(chainingKey, diffieHellman(localStaticPrivate, responseEphemeralPublic));
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      temp = b2sHmac(chainingKey, state.presharedKey);
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      byte[] temp2 = b2sHmac2(temp, chainingKey, new byte[] {0x02});
      byte[] key = b2sHmac2(temp, temp2, new byte[] {0x03});
      hash = b2sHash(hash, temp2);

      byte[] assignedSockAddr = aeadChaCha20Open(key, 0, responseSocketAddrCipher, hash, 20);
      InetSocketAddress localTunnelAddress = parseSnapSocketAddress(assignedSockAddr);
      Session established = sessions.current;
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

      byte[] temp1 = b2sHmac(chainingKey, new byte[0]);
      byte[] sendKey = b2sHmac(temp1, new byte[] {0x01});
      byte[] recvKey = b2sHmac2(temp1, sendKey, new byte[] {0x02});
      Session next =
          new Session(
              state.localIndex,
              response.senderIndex,
              sendKey,
              recvKey,
              localTunnelAddress,
              nanoClock.getAsLong());
      // Keep the replaced session for decrypting packets that are still in flight.
      sessions = new Sessions(next, sessions.current);
      log.info("SNAP tunnel established, assigned address: {}", localTunnelAddress);
      startKeepaliveTimer();
    } catch (InvalidCipherTextException e) {
      // The response could not be authenticated, e.g. wrong server key or PSK.
      throw new SnapHandshakeException("failed to establish SNAP tunnel", true, e);
    }
  }

  private void checkIPv4Bound() throws IOException {
    // The send of the handshake init implicitly binds an unbound channel -- this is the first point
    // where a caller-supplied (or platform-default-opened) channel's actually resolved address
    // family is knowable, since a family-unspecified DatagramChannel does not reliably expose what
    // it will bind to beforehand (this is platform/JVM-dependent, see SnapUnderlay.tryCreate()).
    // SNAP's dataplane is IPv4-only, so failing fast here with a clear error beats silently waiting
    // out the receive-timeout for a handshake response that an IPv6-bound socket will never see.
    InetSocketAddress boundAddress = (InetSocketAddress) underlay.getLocalAddress();
    if (boundAddress != null && boundAddress.getAddress() instanceof Inet6Address) {
      throw new SnapHandshakeException(
          "SNAP requires an IPv4 socket, but the underlay channel is bound to " + boundAddress,
          true,
          null);
    }
  }

  /**
   * Waits for the response to the pending handshake init. A concurrent {@link #receivePacket} may
   * read the response from the underlay, in which case it hands it over via {@link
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
  private WireGuardPacket.HandshakeResponse awaitHandshakeResponse(
      InitState init, long deadlineNanos) throws IOException {
    ByteBuffer recv = ByteBuffer.allocate(MAX_DATAGRAM_SIZE);
    boolean resentWithCookie = false;
    while (true) {
      WireGuardPacket.CookieReply cookieReply;
      synchronized (stateLock) {
        if (handshakeResponse != null) {
          return handshakeResponse;
        }
        cookieReply = handshakeCookieReply;
        handshakeCookieReply = null;
      }
      // The data plane is under load and demands a valid mac2: resend this init once with the
      // cookie. Further retries are left to the retransmissions, which use the stored cookie too.
      if (cookieReply != null && consumeCookieReply(cookieReply, init.mac1) && !resentWithCookie) {
        setMac2(init.initPacket);
        resentWithCookie = true;
        try {
          underlay.send(ByteBuffer.wrap(init.initPacket), firstHop);
          lastSendNanos = nanoClock.getAsLong();
          log.debug("Received SNAP cookie reply, resent handshake init with mac2");
        } catch (ClosedChannelException e) {
          throw e;
        } catch (IOException e) {
          // Transient, like a failed retransmission: the next retransmission tries again.
          log.warn("Failed to resend SNAP handshake initiation: {}", e.getMessage());
        }
        continue;
      }
      byte[] wg = readFromDataPlane(recv);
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
        // close() ran concurrently. Report it as a checked exception, like the underlay would.
        throw new ClosedChannelException();
      }
      // Selector.select() returns immediately while the interrupt status is set, so stop here
      // instead of spinning until the deadline (consistent with receivePacket()).
      if (Thread.currentThread().isInterrupted()) {
        close();
        throw new ClosedByInterruptException();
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
      InetSocketAddress srcAddress = (InetSocketAddress) underlay.receive(buf);
      if (srcAddress == null) {
        return null;
      }
      log.debug(
          "SNAP receive: got {} bytes from {} (dataPlane={})",
          buf.position(),
          srcAddress,
          firstHop);
      if (!firstHop.equals(srcAddress)) {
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
    if (WireGuardPacket.packetType(wg) == WireGuardPacket.TYPE_HANDSHAKE_RESPONSE) {
      WireGuardPacket.HandshakeResponse response = WireGuardPacket.parseHandshakeResponse(wg);
      synchronized (stateLock) {
        if (response != null
            && handshakePending
            && handshakeResponse == null
            && response.receiverIndex == handshakeIndex) {
          handshakeResponse = response;
        } else {
          log.debug("SNAP receive: ignoring unexpected handshake response");
          return null;
        }
      }
      handshakeSelector.wakeup();
      return null;
    }
    if (WireGuardPacket.packetType(wg) == WireGuardPacket.TYPE_COOKIE_REPLY) {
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
    // Wake a receivePacket() that may be blocked in select() while this packet was consumed here.
    selector.wakeup();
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
              Thread t = new Thread(r, "SNAP-keepalive-" + firstHop);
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
    if (isClosed() || !underlay.isOpen()) {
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
   * Renews the session if it is due for rekey, otherwise sends a WireGuard keepalive (data packet
   * with empty plaintext) if nothing was sent for one keepalive interval. Like WireGuard's
   * persistent keepalive, any outgoing packet resets the idle time.
   *
   * @return nanoseconds until the next check
   */
  private synchronized long sendKeepaliveIfIdle() throws IOException {
    long intervalNanos = keepaliveIntervalNanos;
    Session session = sessions.current;
    if (session == null) {
      return intervalNanos;
    }
    if (nanoClock.getAsLong() - session.establishedAtNanos >= REKEY_AFTER_NANOS) {
      // Only sendPacket() and the start of receivePacket() call ensureConnected(). A receive-only
      // application, e.g. one blocked in receivePacket(), never does, so without this the session
      // would expire and the keepalives would be sent with keys the data plane rejects. The
      // handshake init counts as outgoing traffic, so no keepalive is needed afterwards.
      // With retransmissions, this may hold the instance lock for up to rekeyAttemptTimeMillis;
      // a failure is retried on the next tick, until the tunnel is closed for good.
      ensureConnected();
      return intervalNanos;
    }
    long idleNanos = nanoClock.getAsLong() - lastSendNanos;
    if (idleNanos < intervalNanos) {
      return intervalNanos - idleNanos;
    }
    log.debug("SNAP sending keepalive to {}", firstHop);
    underlay.send(ByteBuffer.wrap(encrypt(new byte[0])), firstHop);
    lastSendNanos = nanoClock.getAsLong();
    return intervalNanos;
  }

  public synchronized byte[] encrypt(byte[] scionPacket) {
    Session session = sessions.current;
    if (session == null) {
      throw new IllegalStateException("SNAP tunnel not connected");
    }
    try {
      long nonce = session.sendNonce++;
      byte[] ciphertext = aeadChaCha20Seal(session.sendKey, nonce, scionPacket, new byte[0]);
      return WireGuardPacket.buildDataPacket(session.peerIndex, nonce, ciphertext);
    } catch (InvalidCipherTextException e) {
      throw new ScionRuntimeException("SNAP encrypt failed", e);
    }
  }

  // Not `synchronized`: it is called by receivePacket() while another thread may hold the instance
  // lock for a whole handshake. It only reads the (immutable, volatile) session references.
  public byte[] decrypt(byte[] wireguardPacket) {
    Sessions both = sessions;
    Session cur = both.current;
    Session prev = both.previous;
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
    Session session;
    if (packet.receiverIndex == cur.localIndex) {
      session = cur;
    } else if (prev != null
        && packet.receiverIndex == prev.localIndex
        && nanoClock.getAsLong() - prev.establishedAtNanos < REJECT_AFTER_NANOS) {
      session = prev;
    } else {
      log.debug(
          "SNAP decrypt: receiverIndex mismatch: got {} expected {}",
          packet.receiverIndex,
          cur.localIndex);
      return null;
    }
    // Cheap pre-check before the AEAD; the authoritative check+mark follows after authentication.
    if (!session.replayWindowWillAccept(packet.counter)) {
      log.debug("SNAP decrypt: replayed or invalid counter {}", packet.counter);
      return null;
    }
    try {
      byte[] result =
          aeadChaCha20Open(
              session.recvKey,
              packet.counter,
              packet.ciphertext,
              new byte[0],
              packet.ciphertext.length - 16);
      // Only mark the counter as seen after successful authentication, otherwise forged packets
      // could advance the window.
      // markReceived() re-checks atomically, so a concurrent decrypt() of the same packet on
      // another thread cannot deliver it twice.
      if (!session.replayWindowMarkReceived(packet.counter)) {
        log.debug("SNAP decrypt: replayed or invalid counter {}", packet.counter);
        return null;
      }
      log.debug("SNAP decrypt: ok, plaintext {} bytes (counter={})", result.length, packet.counter);
      return result;
    } catch (InvalidCipherTextException e) {
      log.debug("SNAP decrypt: AEAD failure (counter={})", packet.counter);
      return null;
    }
  }

  public InetSocketAddress localTunnelAddress() {
    Session session = sessions.current;
    return session == null ? null : session.localTunnelAddress;
  }

  public synchronized int sendPacket(byte[] scionPacket) throws IOException {
    ensureConnected();
    byte[] wg = encrypt(scionPacket);
    log.debug(
        "SNAP sendPacket: {} SCION bytes -> {} WireGuard bytes to {} from local={}",
        scionPacket.length,
        wg.length,
        firstHop,
        underlay.getLocalAddress());
    int sent = underlay.send(ByteBuffer.wrap(wg), firstHop);
    if (sent > 0) {
      lastSendNanos = nanoClock.getAsLong();
    }
    // underlay is non-blocking, so send() is all-or-nothing: either the whole encrypted
    // datagram went out (sent == wg.length) or none of it did (sent == 0). Report the SCION-level
    // byte count either way, since that -- not the WireGuard-encrypted wire size -- is what
    // callers (e.g. ScionDatagramChannel.send()) expect back.
    return sent > 0 ? scionPacket.length : sent;
  }

  // Deliberately not `synchronized`: ensureConnected()/decrypt() below already synchronize for the
  // state they mutate, but this method must not hold that lock for its whole (potentially
  // indefinite, in blocking mode) duration, or a blocked receive would starve a concurrent
  // sendPacket() call -- a plain DatagramChannel allows one concurrent reader and one writer.
  public InetSocketAddress receivePacket(ByteBuffer buffer) throws IOException {
    ensureConnected();
    try {
      return receiveConnected(buffer);
    } catch (ClosedChannelException e) {
      // The tunnel may have been closed for good while this call was blocked.
      SnapHandshakeException cause = closedCause;
      throw cause != null ? new SnapTunnelClosedException(cause) : e;
    }
  }

  private InetSocketAddress receiveConnected(ByteBuffer buffer) throws IOException {
    ByteBuffer underlayBuf = ByteBuffer.allocate(MAX_DATAGRAM_SIZE);
    while (true) {
      // Packets that a concurrent handshake read from the underlay come first.
      byte[] scion = pollReceived();
      if (scion == null) {
        byte[] wg = readFromDataPlane(underlayBuf);
        if (wg == null) {
          if (!blocking) {
            return null;
          }
          // Waits (without busy-polling) until data may be available. If close() runs
          // concurrently, the selector wakes immediately and the next underlay.receive() call
          // throws ClosedChannelException, propagating naturally instead of looping forever.
          awaitReadable(Long.MAX_VALUE);
          // JDK 11+'s non-blocking receive() no longer throws ClosedByInterruptException just
          // because the thread's interrupt status is set (JDK 8 did); since Selector.select() never
          // clears that status either, awaitReadable() would otherwise return instantly forever,
          // spinning this loop instead of terminating.
          if (Thread.currentThread().isInterrupted()) {
            close();
            throw new ClosedByInterruptException();
          }
          continue;
        }
        log.debug("SNAP receivePacket: received {} bytes from data plane", wg.length);
        scion = processIncoming(wg);
        if (scion == null) {
          log.debug("SNAP receivePacket: not a valid data packet, skipping");
          continue;
        }
      }
      if (scion.length == 0) {
        // WireGuard keepalive: an authenticated data packet with empty plaintext. Never deliver.
        log.debug("SNAP receivePacket: received keepalive, skipping");
        continue;
      }
      log.debug("SNAP receivePacket: decrypted {} bytes of SCION payload", scion.length);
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
      return firstHop;
    }
  }

  private byte[] computeMac1(int senderIndex, byte[] noisePayload) {
    byte[] packetWithoutMac = new byte[8 + noisePayload.length];
    ByteBuffer.wrap(packetWithoutMac)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(WireGuardPacket.TYPE_HANDSHAKE_INIT)
        .putInt(senderIndex)
        .put(noisePayload);

    byte[] mac1Key = b2sHash(LABEL_MAC1, peerStatic);
    return b2sKeyedMac16(mac1Key, packetWithoutMac);
  }

  /**
   * Sets mac2 of the handshake init: MAC(cookie, init[0:offsetof(mac2)]) if a valid cookie is
   * known, all zeros otherwise.
   */
  private void setMac2(byte[] initPacket) {
    byte[] mac2 = new byte[16];
    if (cookie != null && nanoClock.getAsLong() - cookieReceivedNanos < COOKIE_VALID_NANOS) {
      mac2 = b2sKeyedMac16(cookie, Arrays.copyOf(initPacket, HANDSHAKE_INIT_MAC2_OFFSET));
    } else {
      cookie = null;
    }
    System.arraycopy(mac2, 0, initPacket, HANDSHAKE_INIT_MAC2_OFFSET, 16);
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
      // encrypted_cookie = XAEAD(HASH(LABEL_COOKIE || responder.static_public), nonce, cookie,
      //                          last_sent_msg.mac1)
      byte[] key = b2sHash(LABEL_COOKIE, peerStatic);
      cookie = XChaCha20Poly1305.open(key, reply.nonce, reply.encryptedCookie, lastMac1);
      cookieReceivedNanos = nanoClock.getAsLong();
      return true;
    } catch (InvalidCipherTextException e) {
      log.debug("Ignoring SNAP cookie reply that failed to decrypt");
      return false;
    }
  }

  private int incrementLocalIndex() {
    int index = nextIndex;
    int idx8 = index & 0xff;
    nextIndex = (index & ~0xff) | ((idx8 + 1) & 0xff);
    return nextIndex;
  }

  private static byte[] diffieHellman(
      X25519PrivateKeyParameters privateKey, X25519PublicKeyParameters publicKey) {
    byte[] secret = new byte[32];
    privateKey.generateSecret(publicKey, secret, 0);
    return secret;
  }

  private static byte[] aeadChaCha20Seal(byte[] key, long counter, byte[] data, byte[] aad)
      throws InvalidCipherTextException {
    byte[] nonce = new byte[12];
    ByteBuffer nonceBuffer = ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN);
    nonceBuffer.position(4);
    nonceBuffer.putLong(counter);
    ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
    cipher.init(true, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
    byte[] out = new byte[cipher.getOutputSize(data.length)];
    int len = cipher.processBytes(data, 0, data.length, out, 0);
    len += cipher.doFinal(out, len);
    return Arrays.copyOf(out, len);
  }

  private static byte[] aeadChaCha20Open(
      byte[] key, long counter, byte[] data, byte[] aad, int plainLen)
      throws InvalidCipherTextException {
    byte[] nonce = new byte[12];
    ByteBuffer nonceBuffer = ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN);
    nonceBuffer.position(4);
    nonceBuffer.putLong(counter);
    ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
    cipher.init(false, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
    byte[] out = new byte[Math.max(plainLen, cipher.getOutputSize(data.length))];
    int len = cipher.processBytes(data, 0, data.length, out, 0);
    len += cipher.doFinal(out, len);
    return Arrays.copyOf(out, len);
  }

  private static byte[] tai64nStamp() {
    final long tai64Base = (1L << 62) + 37;
    long nowMillis = System.currentTimeMillis();
    long secs = Math.floorDiv(nowMillis, 1000L);
    long nanos = Math.floorMod(nowMillis, 1000L) * 1_000_000L;
    ByteBuffer out = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
    out.putLong(secs + tai64Base);
    out.putInt((int) nanos);
    return out.array();
  }

  private static byte[] b2sHash(byte[] data1, byte[] data2) {
    Blake2sDigest digest = new Blake2sDigest(256);
    digest.update(data1, 0, data1.length);
    digest.update(data2, 0, data2.length);
    byte[] out = new byte[32];
    digest.doFinal(out, 0);
    return out;
  }

  private static byte[] b2sHmac(byte[] key, byte[] data1) {
    HMac hmac = new HMac(new Blake2sDigest(256));
    hmac.init(new KeyParameter(key));
    hmac.update(data1, 0, data1.length);
    byte[] out = new byte[32];
    hmac.doFinal(out, 0);
    return out;
  }

  private static byte[] b2sHmac2(byte[] key, byte[] data1, byte[] data2) {
    HMac hmac = new HMac(new Blake2sDigest(256));
    hmac.init(new KeyParameter(key));
    hmac.update(data1, 0, data1.length);
    hmac.update(data2, 0, data2.length);
    byte[] out = new byte[32];
    hmac.doFinal(out, 0);
    return out;
  }

  private static byte[] b2sKeyedMac16(byte[] key, byte[] data1) {
    Blake2sDigest digest = new Blake2sDigest(key, 16, null, null);
    digest.update(data1, 0, data1.length);
    byte[] out = new byte[16];
    digest.doFinal(out, 0);
    return out;
  }

  // Package-private (rather than private) so SnapTunnelWhiteboxTest can exercise its branches
  // directly without needing to drive a full handshake for each one.
  static InetSocketAddress parseSnapSocketAddress(byte[] encoded) {
    if (encoded.length != 20) {
      throw new IllegalArgumentException("SNAP socket address encoding must be 20 bytes");
    }
    ByteBuffer in = ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN);
    int ipVersion = Byte.toUnsignedInt(in.get());
    int reserved = Byte.toUnsignedInt(in.get());
    if (reserved != 0) {
      throw new ScionRuntimeException("SNAP socket address reserved byte is non-zero: " + reserved);
    }
    int port = Short.toUnsignedInt(in.getShort());
    byte[] ipBytes = new byte[16];
    in.get(ipBytes);
    try {
      if (ipVersion == 0x04) {
        return new InetSocketAddress(
            InetAddress.getByAddress(Arrays.copyOfRange(ipBytes, 12, 16)), port);
      }
      if (ipVersion == 0x06) {
        return new InetSocketAddress(InetAddress.getByAddress(ipBytes), port);
      }
      throw new ScionRuntimeException("unsupported SNAP socket address IP version: " + ipVersion);
    } catch (java.net.UnknownHostException e) {
      throw new ScionRuntimeException("invalid SNAP socket address", e);
    }
  }

  /** Keys and indices of one established WireGuard session. */
  /**
   * The current session, used for sending and receiving, and the previous one (the session before
   * the last re-handshake), used only for receiving packets that were in flight.
   */
  private static final class Sessions {
    static final Sessions NONE = new Sessions(null, null);
    final Session current;
    final Session previous;

    Sessions(Session current, Session previous) {
      this.current = current;
      this.previous = previous;
    }
  }

  private static final class Session {
    final int localIndex;
    final int peerIndex;
    final byte[] sendKey;
    final byte[] recvKey;
    final InetSocketAddress localTunnelAddress;
    final long establishedAtNanos;
    // Guarded by the SnapTunnel instance lock (see encrypt()).
    long sendNonce;
    // Each session has its own counter space, hence its own replay window. decrypt() is not
    // synchronized, so the window is guarded by its own monitor.
    private final ReplayWindow replayWindow = new ReplayWindow();

    Session(
        int localIndex,
        int peerIndex,
        byte[] sendKey,
        byte[] recvKey,
        InetSocketAddress localTunnelAddress,
        long establishedAtNanos) {
      this.localIndex = localIndex;
      this.peerIndex = peerIndex;
      this.sendKey = sendKey;
      this.recvKey = recvKey;
      this.localTunnelAddress = localTunnelAddress;
      this.establishedAtNanos = establishedAtNanos;
    }

    boolean replayWindowWillAccept(long counter) {
      synchronized (replayWindow) {
        return replayWindow.willAccept(counter);
      }
    }

    boolean replayWindowMarkReceived(long counter) {
      synchronized (replayWindow) {
        return replayWindow.markReceived(counter);
      }
    }
  }

  /**
   * For testing: creates a tunnel with a replaceable clock and shortened timings, so that tests
   * don't have to wait for the defaults. The defaults are those of the public constructor.
   */
  static final class Builder {
    private final InetSocketAddress firstHop;
    private final byte[] peerStatic;
    private DatagramChannel underlay;
    private SnapControlClient controlClient;
    private LongSupplier nanoClock = System::nanoTime;
    private long keepaliveIntervalMillis = DEFAULT_KEEPALIVE_INTERVAL_MILLIS;
    private long rekeyTimeoutMillis = REKEY_TIMEOUT_MILLIS;
    private long rekeyAttemptTimeMillis = REKEY_ATTEMPT_TIME_MILLIS;
    private long rehandshakeBudgetMillis = REHANDSHAKE_BUDGET_MILLIS;
    private long registrationMinDelayMillis = REGISTRATION_MIN_DELAY_MILLIS;

    private Builder(InetSocketAddress firstHop, byte[] peerStatic) {
      this.firstHop = firstHop;
      this.peerStatic = peerStatic;
    }

    /** See {@link SnapTunnel#SnapTunnel}; default: a fresh channel. */
    Builder underlay(DatagramChannel underlay) {
      this.underlay = underlay;
      return this;
    }

    /** Default: none, i.e. no identity registration. */
    Builder controlClient(SnapControlClient controlClient) {
      this.controlClient = controlClient;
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

    Builder registrationMinDelay(long millis) {
      this.registrationMinDelayMillis = millis;
      return this;
    }

    SnapTunnel build() {
      return new SnapTunnel(this);
    }
  }
}
