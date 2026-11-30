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
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.security.SecureRandom;
import java.util.Arrays;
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

/** SNAP tunnel session using the SNAP-specific WireGuard handshake from ana-gotatun. */
public class SnapTunnel {

  private static final Logger log = LoggerFactory.getLogger(SnapTunnel.class);

  private static final byte[] LABEL_MAC1 =
      "mac1----".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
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

  private final DatagramChannel underlay;
  private final Selector selector;
  private final InetSocketAddress firstHop;
  private final byte[] peerStatic;
  private final SnapControlClient snapControlClient;
  private final SecureRandom random = new SecureRandom();

  // Static identity — generated once, reused across re-handshakes (like Rust client)
  private X25519PrivateKeyParameters localStaticPrivate;
  private byte[] localStaticPublic;
  private byte[] presharedKey;
  private boolean identityRegistered;

  private int localIndex;
  private int peerIndex;
  private int nextIndex;
  private byte[] sendKey;
  private byte[] recvKey;
  private long sendNonce;
  private boolean established;
  private long establishedAtNanos;
  // Time source for session expiry; replaceable in tests.
  private LongSupplier nanoClock = System::nanoTime;
  private InetSocketAddress localTunnelAddress;

  // Persistent keepalive: once established, an empty (keepalive) data packet is sent whenever
  // nothing has been sent for keepaliveIntervalNanos. The timer thread is started lazily after the
  // first handshake and stopped in close().
  private volatile long keepaliveIntervalNanos =
      TimeUnit.MILLISECONDS.toNanos(DEFAULT_KEEPALIVE_INTERVAL_MILLIS);
  private volatile long lastSendNanos;
  private volatile ScheduledExecutorService keepaliveTimer;
  private volatile boolean closed;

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
    try {
      this.underlay =
          underlay != null ? underlay : DatagramChannel.open(StandardProtocolFamily.INET);
      this.underlay.configureBlocking(false);
      this.selector = Selector.open();
      this.underlay.register(this.selector, SelectionKey.OP_READ);
    } catch (IOException e) {
      throw new ScionRuntimeException("failed to open SNAP underlay socket", e);
    }
    this.firstHop = firstHop;
    this.peerStatic = peerStatic;
    this.snapControlClient = snapControlClient;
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
    if (!selector.isOpen()) {
      return;
    }
    // If close() runs concurrently, Selector.close() wakes this blocked select() immediately
    // (per its javadoc) rather than waiting out the timeout -- so afterward the selector may
    // already be closed, hence the isOpen() check before touching selectedKeys().
    selector.select(Math.max(1, timeoutMillis));
    if (selector.isOpen()) {
      selector.selectedKeys().clear();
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

  /** Releases the underlay socket, its selector and the keepalive timer. Safe to call twice. */
  public void close() {
    closed = true;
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
      underlay.close();
    } catch (IOException e) {
      log.warn("Error closing SNAP tunnel underlay channel", e);
    }
  }

  private void ensureIdentityRegistered() {
    if (identityRegistered) {
      return;
    }
    localStaticPrivate = new X25519PrivateKeyParameters(random);
    localStaticPublic = localStaticPrivate.generatePublicKey().getEncoded();
    byte[] pskShare =
        snapControlClient != null
            ? snapControlClient.registerSnapTunIdentity(localStaticPublic, null)
            : null;
    presharedKey = pskShare == null ? new byte[32] : pskShare;
    identityRegistered = true;
    log.debug("Registered identity, PSK share null={}", pskShare == null);
  }

  /** For testing: replaces the time source used to decide when the session must be renewed. */
  synchronized void setNanoClock(java.util.function.LongSupplier nanoClock) {
    this.nanoClock = nanoClock;
  }

  public synchronized void ensureConnected() {
    if (established) {
      long ageNanos = nanoClock.getAsLong() - establishedAtNanos;
      if (ageNanos < REKEY_AFTER_NANOS) {
        return;
      }
      log.info(
          "SNAP session expired after {}s, re-handshaking",
          TimeUnit.NANOSECONDS.toSeconds(ageNanos));
    }
    established = false;

    try {
      ensureIdentityRegistered();
      X25519PublicKeyParameters peerStaticPublic = new X25519PublicKeyParameters(peerStatic, 0);

      localIndex = incrementLocalIndex();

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
      // Drain stale packets before sending handshake init
      ByteBuffer drain = ByteBuffer.allocate(4096);
      while (underlay.receive(drain) != null) {
        drain.clear();
      }

      underlay.send(ByteBuffer.wrap(initPacket), firstHop);
      lastSendNanos = nanoClock.getAsLong();

      // The send above implicitly binds an unbound channel -- this is the first point where a
      // caller-supplied (or platform-default-opened) channel's actually resolved address family is
      // knowable, since a family-unspecified DatagramChannel does not reliably expose what it will
      // bind to beforehand (this is platform/JVM-dependent, see SnapUnderlay.tryCreate()). SNAP's
      // dataplane is IPv4-only, so failing fast here with a clear error beats silently waiting out
      // the receive-timeout below for a handshake response that an IPv6-bound socket will never
      // see.
      InetSocketAddress boundAddress = (InetSocketAddress) underlay.getLocalAddress();
      if (boundAddress.getAddress() instanceof Inet6Address) {
        throw new ScionRuntimeException(
            "SNAP requires an IPv4 socket, but the underlay channel is bound to " + boundAddress);
      }

      ByteBuffer recv = ByteBuffer.allocate(4096);
      WireGuardPacket.HandshakeResponse response;
      long deadlineNanos = nanoClock.getAsLong() + TimeUnit.SECONDS.toNanos(5);
      while (true) {
        InetSocketAddress src = (InetSocketAddress) underlay.receive(recv);
        if (src == null) {
          long remainingNanos = deadlineNanos - nanoClock.getAsLong();
          if (remainingNanos <= 0) {
            throw new IOException("timed out waiting for SNAP handshake response");
          }
          // Blocks (no busy-polling) until either data arrives or the deadline is reached.
          awaitReadable(TimeUnit.NANOSECONDS.toMillis(remainingNanos));
          continue;
        }
        if (!firstHop.equals(src)) {
          recv.clear();
          continue;
        }
        recv.flip();
        byte[] packet = new byte[recv.remaining()];
        recv.get(packet);
        recv.clear();
        response = WireGuardPacket.parseHandshakeResponse(packet);
        if (response != null && response.receiverIndex == localIndex) {
          break;
        }
      }

      byte[] responseEphemeral = Arrays.copyOfRange(response.noisePayload68, 0, 32);
      byte[] responseSocketAddrCipher = Arrays.copyOfRange(response.noisePayload68, 32, 68);
      X25519PublicKeyParameters responseEphemeralPublic =
          new X25519PublicKeyParameters(responseEphemeral, 0);

      hash = b2sHash(hash, responseEphemeral);
      temp = b2sHmac(chainingKey, responseEphemeral);
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      temp = b2sHmac(chainingKey, diffieHellman(ephemeralPrivate, responseEphemeralPublic));
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      temp = b2sHmac(chainingKey, diffieHellman(localStaticPrivate, responseEphemeralPublic));
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      temp = b2sHmac(chainingKey, presharedKey);
      chainingKey = b2sHmac(temp, new byte[] {0x01});
      byte[] temp2 = b2sHmac2(temp, chainingKey, new byte[] {0x02});
      key = b2sHmac2(temp, temp2, new byte[] {0x03});
      hash = b2sHash(hash, temp2);

      byte[] assignedSockAddr = aeadChaCha20Open(key, 0, responseSocketAddrCipher, hash, 20);
      localTunnelAddress = parseSnapSocketAddress(assignedSockAddr);

      byte[] temp1 = b2sHmac(chainingKey, new byte[0]);
      sendKey = b2sHmac(temp1, new byte[] {0x01});
      recvKey = b2sHmac2(temp1, sendKey, new byte[] {0x02});
      peerIndex = response.senderIndex;
      sendNonce = 0;
      established = true;
      establishedAtNanos = nanoClock.getAsLong();
      log.info("SNAP tunnel established, assigned address: {}", localTunnelAddress);
      startKeepaliveTimer();
    } catch (IOException | InvalidCipherTextException e) {
      throw new ScionRuntimeException("failed to establish SNAP tunnel", e);
    }
  }

  /**
   * Sets the persistent keepalive interval. Package-private so tests don't have to wait for the
   * default interval. Takes effect at the latest after the currently scheduled check.
   */
  void setKeepaliveInterval(long millis) {
    if (millis <= 0) {
      throw new IllegalArgumentException("keepalive interval must be positive: " + millis);
    }
    keepaliveIntervalNanos = TimeUnit.MILLISECONDS.toNanos(millis);
  }

  private void startKeepaliveTimer() {
    if (keepaliveTimer != null || closed) {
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
    if (closed || timer == null) {
      return;
    }
    try {
      timer.schedule(this::keepaliveTick, delayNanos, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException e) {
      // close() shut the timer down concurrently.
    }
  }

  private void keepaliveTick() {
    if (closed || !underlay.isOpen()) {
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
      log.debug("SNAP keepalive failed: {}", e.toString());
    }
    scheduleKeepalive(nextDelayNanos);
  }

  /**
   * Sends a WireGuard keepalive (data packet with empty plaintext) if nothing was sent for one
   * keepalive interval. Like WireGuard's persistent keepalive, any outgoing packet resets the idle
   * time.
   *
   * @return nanoseconds until the next check
   */
  private synchronized long sendKeepaliveIfIdle() throws IOException {
    long intervalNanos = keepaliveIntervalNanos;
    if (!established) {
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
    if (!established) {
      throw new IllegalStateException("SNAP tunnel not connected");
    }
    try {
      byte[] ciphertext = aeadChaCha20Seal(sendKey, sendNonce, scionPacket, new byte[0]);
      byte[] packet = WireGuardPacket.buildDataPacket(peerIndex, sendNonce, ciphertext);
      sendNonce++;
      return packet;
    } catch (InvalidCipherTextException e) {
      throw new ScionRuntimeException("SNAP encrypt failed", e);
    }
  }

  public synchronized byte[] decrypt(byte[] wireguardPacket) {
    if (!established) {
      log.debug("SNAP decrypt: not established");
      return null;
    }
    WireGuardPacket.DataPacket packet = WireGuardPacket.parseDataPacket(wireguardPacket);
    if (packet == null) {
      int type = WireGuardPacket.packetType(wireguardPacket);
      log.debug("SNAP decrypt: not a data packet (type={})", type);
      return null;
    }
    if (packet.receiverIndex != localIndex) {
      log.debug(
          "SNAP decrypt: receiverIndex mismatch: got {} expected {}",
          packet.receiverIndex,
          localIndex);
      return null;
    }
    try {
      byte[] result =
          aeadChaCha20Open(
              recvKey,
              packet.counter,
              packet.ciphertext,
              new byte[0],
              packet.ciphertext.length - 16);
      log.debug("SNAP decrypt: ok, plaintext {} bytes (counter={})", result.length, packet.counter);
      return result;
    } catch (InvalidCipherTextException e) {
      log.debug("SNAP decrypt: AEAD failure (counter={})", packet.counter);
      return null;
    }
  }

  public synchronized InetSocketAddress localTunnelAddress() {
    return localTunnelAddress;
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
    ByteBuffer underlayBuf = ByteBuffer.allocate(65535);
    while (true) {
      InetSocketAddress srcAddress = (InetSocketAddress) underlay.receive(underlayBuf);
      if (srcAddress != null) {
        log.debug(
            "SNAP receivePacket: got {} bytes from {} (dataPlane={})",
            underlayBuf.position(),
            srcAddress,
            firstHop);
      }
      if (srcAddress == null) {
        if (!blocking) {
          return null;
        }
        // Waits (without busy-polling) until data may be available. If close() runs concurrently,
        // the selector wakes immediately and the next underlay.receive() call below throws
        // ClosedChannelException, propagating naturally instead of looping forever.
        awaitReadable(Long.MAX_VALUE);
        // JDK 11+'s non-blocking receive() no longer throws ClosedByInterruptException just
        // because the thread's interrupt status is set (JDK 8 did); since Selector.select() never
        // clears that status either, awaitReadable() would otherwise return instantly forever,
        // spinning this loop instead of terminating.
        if (Thread.currentThread().isInterrupted()) {
          close();
          throw new java.nio.channels.ClosedByInterruptException();
        }
        continue;
      }
      if (!firstHop.equals(srcAddress)) {
        log.debug("SNAP receivePacket: ignoring packet from unexpected source {}", srcAddress);
        underlayBuf.clear();
        continue;
      }
      underlayBuf.flip();
      byte[] wg = new byte[underlayBuf.remaining()];
      underlayBuf.get(wg);
      underlayBuf.clear();
      log.debug("SNAP receivePacket: received {} bytes from data plane", wg.length);
      byte[] scion = decrypt(wg);
      if (scion == null) {
        log.debug("SNAP receivePacket: decrypt returned null, skipping");
        continue;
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
      return srcAddress;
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
}
