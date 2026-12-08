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

package org.scion.jpan.testutil;

import com.google.protobuf.ByteString;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.digests.Blake2sDigest;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.scion.jpan.internal.snap.XChaCha20Poly1305;
import org.scion.jpan.proto.snap.ControlService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mock SNAP service providing both the WireGuard-based UDP dataplane and the HTTP control API used
 * by {@code SnapTunnel} and {@link org.scion.jpan.internal.snap.SnapControlClient}.
 */
public class MockSnapService implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(MockSnapService.class);

  /** Hint address passed to {@link #start(String)}; port 0 means an ephemeral port is chosen. */
  public static final String ADDRESS = "127.0.0.1:24242";

  public static final String SNAP_TOKEN = "42";
  public static final String PATH_SERVICE_TOKEN = "4242";

  /** WireGuard packet types. */
  private static final int TYPE_HANDSHAKE_INIT = 1;

  private static final int TYPE_HANDSHAKE_RESPONSE = 2;
  private static final int TYPE_COOKIE_REPLY = 3;
  private static final int TYPE_DATA = 4;

  // These must be identical to the constants in NoiseHandshake.
  private static final byte[] INITIAL_CHAIN_KEY = {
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
  private static final byte[] INITIAL_CHAIN_HASH = {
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

  // Default assigned tunnel address returned to the client after the handshake.
  public static final InetSocketAddress TUNNEL_ASSIGNED_ADDRESS;

  static {
    try {
      TUNNEL_ASSIGNED_ADDRESS =
          new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 0, 1}), 12345);
    } catch (UnknownHostException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static final byte[] LABEL_MAC1 = "mac1----".getBytes(StandardCharsets.US_ASCII);

  private final X25519PrivateKeyParameters staticPrivate;
  private final byte[] staticPublic;
  private final DatagramChannel dataplaneChannel;
  private final InetSocketAddress dataplaneAddress;
  private volatile boolean running;
  private volatile InetSocketAddress assignedTunnelAddress = TUNNEL_ASSIGNED_ADDRESS;
  private Thread dataplaneThread;
  private SnapControlServer httpServer;

  // Set once the handshake completes; used to send an encrypted data-packet echo back to the
  // client. Guarded by `this`: written by the dataplane thread, but test hooks such as
  // encryptForClient() read it from other threads.
  private byte[] serverSendKey;
  private byte[] serverRecvKey;
  private int clientIndex;
  private long echoCounter;
  private volatile InetSocketAddress clientAddress;
  private final AtomicInteger handshakeCount = new AtomicInteger();
  // Last encrypted data packet sent to the client, so tests can replay it.
  private volatile byte[] lastDataReply;

  // Every data packet from the client is decrypted, forwarded verbatim to this plain (non-SNAP)
  // address, and whatever comes back is re-encrypted and sent back to the client -- i.e. a real
  // round trip through a "network" rather than a canned reply. Defaults to defaultEchoServer, an
  // internally-managed MockEchoServer; relayTo() can point it at a different (still plain,
  // non-SNAP) address instead. Uses its own channel since it speaks plain UDP to the remote
  // server.
  private InetSocketAddress remoteAddress;
  private final DatagramChannel remoteChannel;
  private final MockEchoServer defaultEchoServer;

  // Off by default: GetSnapDataPlaneAddress only advertises a snap_tun_control_address (pointing
  // back at this same mock's HTTP server) when a test opts in via enableSnapTunControlAddress().
  // Without it, SnapTunnel never builds a tun-control SnapControlClient and so never calls
  // registerSnapTunIdentity() -- matching real deployments where that address is optional.
  private volatile boolean advertiseSnapTunControlAddress;
  private final AtomicInteger registerIdentityCallCount = new AtomicInteger();
  private final AtomicInteger registerIdentityFailuresRemaining = new AtomicInteger();
  private final AtomicInteger handshakeInitCount = new AtomicInteger();
  private final AtomicInteger handshakeInitsToDrop = new AtomicInteger();
  private final AtomicInteger forgedResponsesRemaining = new AtomicInteger();
  private volatile boolean forgeLowOrderEphemeral;
  private final AtomicInteger badMac1ResponsesRemaining = new AtomicInteger();
  private volatile long responseDelayMillis;
  private ScheduledExecutorService responseDelayExecutor;
  // Like a real data plane: the last TAI64N timestamp of each client static key. An init that is
  // not newer is dropped.
  private final Map<String, byte[]> lastTimestamps = new ConcurrentHashMap<>();
  private final AtomicInteger rejectedInitCount = new AtomicInteger();
  // The client static public key of the last handshake init, for mac1 of forged responses.
  private volatile byte[] lastClientStatic;
  private final List<Integer> handshakeInitSenderIndices = new CopyOnWriteArrayList<>();
  // WireGuard keepalives (data packets with empty plaintext) received from the client. Like a real
  // SNAP data plane, the mock consumes these instead of relaying them.
  private final AtomicInteger keepaliveCount = new AtomicInteger();
  private final List<String> registerIdentityTokens = new CopyOnWriteArrayList<>();
  private final List<String> controlRequestTokens = new CopyOnWriteArrayList<>();
  private volatile boolean rejectExpiredJwt;

  // Off by default: when set, the dataplane behaves as if under load and answers every handshake
  // init without a valid mac2 with a cookie reply (like ana-gotatun's RateLimiter).
  private volatile boolean underLoad;
  private final byte[] cookieSecret = new byte[32];
  private final AtomicInteger cookieReplyCount = new AtomicInteger();

  private MockSnapService(int httpPort, String expectedToken) throws IOException {
    SecureRandom rng = new SecureRandom();
    rng.nextBytes(cookieSecret);
    staticPrivate = new X25519PrivateKeyParameters(rng);
    staticPublic = staticPrivate.generatePublicKey().getEncoded();

    dataplaneChannel = DatagramChannel.open(StandardProtocolFamily.INET);
    dataplaneChannel.bind(new InetSocketAddress("127.0.0.1", 0));
    dataplaneAddress = (InetSocketAddress) dataplaneChannel.getLocalAddress();

    remoteChannel = DatagramChannel.open(StandardProtocolFamily.INET);
    remoteChannel.configureBlocking(false);
    remoteChannel.bind(new InetSocketAddress("127.0.0.1", 0));

    defaultEchoServer = MockEchoServer.start();
    remoteAddress = defaultEchoServer.getAddress();

    httpServer = new SnapControlServer(httpPort, expectedToken);
  }

  /**
   * Points this mock's post-handshake data-packet relay at a plain (non-SNAP) {@code mirrorAddress}
   * instead of its default internal {@link MockEchoServer}, re-encrypting whatever comes back from
   * it before sending it on to the client. Must be called before the client sends any data packets
   * (the handshake itself is unaffected).
   */
  public void relayTo(InetSocketAddress mirrorAddress) {
    this.remoteAddress = mirrorAddress;
  }

  /**
   * Sets the tunnel address returned to the client in subsequent handshake responses (default:
   * {@link #TUNNEL_ASSIGNED_ADDRESS}), e.g. to simulate an address change on re-handshake.
   */
  public void setAssignedTunnelAddress(InetSocketAddress address) {
    this.assignedTunnelAddress = address;
  }

  /**
   * Makes {@code GetSnapDataPlaneAddress} advertise this mock's own control URL as the {@code
   * snap_tun_control_address}, so a client's {@code SnapTunnel} builds a tun-control {@code
   * SnapControlClient} and calls {@code registerSnapTunIdentity()} against this same mock during
   * its handshake. Must be called before the client resolves the dataplane address.
   */
  public void enableSnapTunControlAddress() {
    this.advertiseSnapTunControlAddress = true;
  }

  /** Number of WireGuard keepalives (empty data packets) received from the client. */
  public int getKeepaliveCount() {
    return keepaliveCount.get();
  }

  /**
   * Test hook: sends a WireGuard keepalive (an encrypted data packet with empty plaintext) to the
   * client that last completed a handshake.
   */
  public synchronized void sendKeepaliveToClient() throws IOException {
    InetSocketAddress to = clientAddress;
    if (to == null || serverSendKey == null) {
      throw new IllegalStateException("no client has completed a handshake");
    }
    dataplaneChannel.send(ByteBuffer.wrap(buildDataReply(new byte[0])), to);
  }

  /**
   * Simulates a data plane under load: handshake inits are only answered if they carry a valid
   * mac2; otherwise a cookie reply is sent (see WireGuard whitepaper section 5.4.7).
   */
  public void setUnderLoad(boolean underLoad) {
    this.underLoad = underLoad;
  }

  /** Number of cookie replies sent by this mock. */
  public int getCookieReplyCount() {
    return cookieReplyCount.get();
  }

  /**
   * Makes the control API reject (401) requests whose bearer token is a JWT (as issued by {@link
   * MockSnapApiTokenService#startWithJwt}) that has expired.
   */
  public void rejectExpiredJwt() {
    this.rejectExpiredJwt = true;
  }

  /** Bearer tokens (without "Bearer ") of all accepted control requests, in order. */
  public List<String> getControlRequestTokens() {
    return controlRequestTokens;
  }

  /** Bearer tokens (without "Bearer ") of all accepted RegisterSnapTunIdentity calls, in order. */
  public List<String> getRegisterIdentityTokens() {
    return registerIdentityTokens;
  }

  /** Number of times a client has called {@code RegisterSnapTunIdentity} on this mock. */
  public int getRegisterIdentityCallCount() {
    return registerIdentityCallCount.get();
  }

  /**
   * Makes the next {@code count} {@code RegisterSnapTunIdentity} calls fail with HTTP 500, to
   * exercise client-side retries.
   */
  public void failIdentityRegistrations(int count) {
    registerIdentityFailuresRemaining.set(count);
  }

  /**
   * Silently drops the next {@code count} handshake initiations, to exercise client-side
   * retransmissions. Use {@link Integer#MAX_VALUE} to drop all of them.
   */
  public void dropHandshakeInits(int count) {
    handshakeInitsToDrop.set(count);
  }

  /**
   * Answers the next {@code count} handshake initiations with a forged response first (correct
   * receiver index, garbage content, as an off-path attacker could send it), followed by the real
   * response.
   *
   * @param lowOrderEphemeral if true, the forged response carries an all-zero (low-order) ephemeral
   *     key, otherwise a random one
   */
  public void forgeHandshakeResponses(int count, boolean lowOrderEphemeral) {
    forgeLowOrderEphemeral = lowOrderEphemeral;
    forgedResponsesRemaining.set(count);
  }

  /** Sends the next {@code count} handshake responses with an invalid mac1. */
  public void sendResponsesWithBadMac1(int count) {
    badMac1ResponsesRemaining.set(count);
  }

  /** Delays every handshake response, e.g. until after the client has retransmitted its init. */
  public void setHandshakeResponseDelayMillis(long millis) {
    responseDelayMillis = millis;
  }

  /** Handshake inits that were dropped because of an invalid mac1 or an old timestamp. */
  public int getRejectedInitCount() {
    return rejectedInitCount.get();
  }

  /** The sender indices of all handshake initiations received, in order. */
  public List<Integer> getHandshakeInitSenderIndices() {
    return new ArrayList<>(handshakeInitSenderIndices);
  }

  /** Number of handshake initiations received, including dropped ones. */
  public int getHandshakeInitCount() {
    return handshakeInitCount.get();
  }

  public static MockSnapService start(String address) {
    return start(address, null);
  }

  /**
   * Starts the service and requires a {@code Bearer <expectedToken>} on all control requests when
   * {@code expectedToken} is non-null.
   */
  public static MockSnapService start(String address, String expectedToken) {
    int port = parsePort(address);
    try {
      MockSnapService service = new MockSnapService(port, expectedToken);
      service.startInternal();
      return service;
    } catch (IOException e) {
      throw new RuntimeException("Failed to start MockSnapService at " + address, e);
    }
  }

  private void startInternal() {
    // The HTTP server starts itself inside the SnapControlServer constructor.
    while (!httpServer.wasStarted()) {
      TestUtil.sleep(1);
    }
    log.info(
        "MockSnapService HTTP control started on port {}, UDP dataplane on {}",
        httpServer.getListeningPort(),
        dataplaneAddress);

    running = true;
    dataplaneThread = new Thread(this::dataplaneLoop, "MockSnapService-dataplane");
    dataplaneThread.setDaemon(true);
    dataplaneThread.start();
  }

  private void dataplaneLoop() {
    ByteBuffer buf = ByteBuffer.allocate(4096);
    while (running) {
      try {
        buf.clear();
        InetSocketAddress sender = (InetSocketAddress) dataplaneChannel.receive(buf);
        if (sender == null) {
          TestUtil.sleep(5);
          continue;
        }
        buf.flip();
        byte[] packet = new byte[buf.remaining()];
        buf.get(packet);
        if (packet.length >= 4) {
          int type = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getInt();
          if (type == TYPE_HANDSHAKE_INIT) {
            handshakeInitCount.incrementAndGet();
            if (packet.length >= 8) {
              handshakeInitSenderIndices.add(
                  ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getInt(4));
            }
            if (handshakeInitsToDrop.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
              log.debug("Dropping SNAP handshake init from {}", sender);
              continue;
            }
            // Like WireGuard, mac1 is checked first, also before a cookie reply.
            if (packet.length != 148
                || !Arrays.equals(
                    b2sKeyedMac16(b2sHash(LABEL_MAC1, staticPublic), Arrays.copyOf(packet, 116)),
                    Arrays.copyOfRange(packet, 116, 132))) {
              log.warn("MockSnapService: dropping handshake init with invalid mac1");
              rejectedInitCount.incrementAndGet();
              continue;
            }
          }
          if (type == TYPE_HANDSHAKE_INIT && underLoad && !hasValidMac2(packet, sender)) {
            byte[] cookieReply = buildCookieReply(packet, sender);
            if (cookieReply != null) {
              dataplaneChannel.send(ByteBuffer.wrap(cookieReply), sender);
              cookieReplyCount.incrementAndGet();
              log.debug("Sent SNAP cookie reply to {}", sender);
            }
          } else if (type == TYPE_HANDSHAKE_INIT) {
            byte[] response = processHandshakeInit(packet);
            if (response != null
                && forgedResponsesRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
              dataplaneChannel.send(ByteBuffer.wrap(forgeResponse(response)), sender);
              log.debug("Sent forged SNAP handshake response to {}", sender);
            }
            if (response != null) {
              clientAddress = sender;
              handshakeCount.incrementAndGet();
              if (badMac1ResponsesRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                response[80] ^= 1;
              }
              sendResponse(response, sender);
            }
          } else if (type == TYPE_DATA && hasSession()) {
            byte[] reply = relayToNetwork(packet);
            if (reply != null) {
              lastDataReply = reply;
              dataplaneChannel.send(ByteBuffer.wrap(reply), sender);
              log.debug("Sent SNAP data reply to {}", sender);
            }
          }
        }
      } catch (ClosedChannelException e) {
        break;
      } catch (IOException e) {
        if (running) {
          log.error("Error in MockSnapService dataplane loop", e);
        }
      }
    }
  }

  /** A response with the same header as the real one, but a garbage (or low-order) payload. */
  private void sendResponse(byte[] response, InetSocketAddress client) throws IOException {
    long delay = responseDelayMillis;
    if (delay <= 0) {
      dataplaneChannel.send(ByteBuffer.wrap(response), client);
      log.debug("Sent SNAP handshake response to {}", client);
      return;
    }
    synchronized (this) {
      if (responseDelayExecutor == null) {
        responseDelayExecutor = Executors.newSingleThreadScheduledExecutor();
      }
      responseDelayExecutor.schedule(
          () -> {
            try {
              dataplaneChannel.send(ByteBuffer.wrap(response), client);
            } catch (IOException e) {
              log.debug("Failed to send delayed SNAP handshake response: {}", e.getMessage());
            }
          },
          delay,
          TimeUnit.MILLISECONDS);
    }
  }

  /**
   * A forged response: the ephemeral key and the encrypted address are garbage. The mac1 is valid,
   * so that the client has to authenticate it (mac1 only needs the client's public key).
   */
  private byte[] forgeResponse(byte[] realResponse) {
    byte[] forged = realResponse.clone();
    byte[] payload = new byte[68];
    new SecureRandom().nextBytes(payload);
    if (forgeLowOrderEphemeral) {
      Arrays.fill(payload, 0, 32, (byte) 0);
    }
    System.arraycopy(payload, 0, forged, 12, payload.length);
    setResponseMac1(forged, lastClientStatic);
    return forged;
  }

  private static void setResponseMac1(byte[] response, byte[] clientStatic) {
    byte[] mac1 = b2sKeyedMac16(b2sHash(LABEL_MAC1, clientStatic), Arrays.copyOf(response, 80));
    System.arraycopy(mac1, 0, response, 80, 16);
  }

  private byte[] processHandshakeInit(byte[] packet) {
    if (packet.length < 148) {
      return null;
    }
    ByteBuffer in = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
    in.getInt(); // type, already checked
    int senderIndex = in.getInt();
    byte[] eiPub = new byte[32];
    byte[] encStatic = new byte[48];
    byte[] encTimestamp = new byte[28];
    in.get(eiPub);
    in.get(encStatic);
    in.get(encTimestamp);

    try {
      // Replicate the initiator's chain key and hash state up to the point of
      // sending the init packet, then continue with the responder's additions.
      byte[] hash = Arrays.copyOf(INITIAL_CHAIN_HASH, 32);
      byte[] ck = Arrays.copyOf(INITIAL_CHAIN_KEY, 32);

      hash = b2sHash(hash, staticPublic); // H1 = H(H0, peer_static)
      hash = b2sHash(hash, eiPub); // H2 = H(H1, e_i_pub)
      ck = b2sHmac(b2sHmac(ck, eiPub), new byte[] {0x01}); // CK1

      // Decrypt the initiator's static public key.
      X25519PublicKeyParameters eiPubKey = new X25519PublicKeyParameters(eiPub, 0);
      byte[] temp = b2sHmac(ck, dh(staticPrivate, eiPubKey));
      ck = b2sHmac(temp, new byte[] {0x01}); // CK2
      byte[] key = b2sHmac2(temp, ck, new byte[] {0x02});
      byte[] csPub = aeadOpen(key, 0, encStatic, hash, 32);
      hash = b2sHash(hash, encStatic); // H3

      // Decrypt the timestamp. Like a real data plane, it must be newer than the last one of this
      // client static key (big-endian TAI64N, so a byte-wise comparison suffices).
      X25519PublicKeyParameters csPubKey = new X25519PublicKeyParameters(csPub, 0);
      temp = b2sHmac(ck, dh(staticPrivate, csPubKey));
      ck = b2sHmac(temp, new byte[] {0x01}); // CK3
      key = b2sHmac2(temp, ck, new byte[] {0x02});
      byte[] timestamp = aeadOpen(key, 0, encTimestamp, hash, 12);
      hash = b2sHash(hash, encTimestamp); // H4
      String clientKey = Arrays.toString(csPub);
      byte[] last = lastTimestamps.get(clientKey);
      if (last != null && compareUnsigned(timestamp, last) <= 0) {
        log.warn("MockSnapService: dropping handshake init with an old timestamp");
        rejectedInitCount.incrementAndGet();
        return null;
      }
      lastTimestamps.put(clientKey, timestamp);
      lastClientStatic = csPub;

      // Generate the responder's ephemeral key pair.
      SecureRandom rng = new SecureRandom();
      X25519PrivateKeyParameters erPriv = new X25519PrivateKeyParameters(rng);
      byte[] erPub = erPriv.generatePublicKey().getEncoded();

      hash = b2sHash(hash, erPub); // H5

      // Build the responder's side of the noise handshake (mirrors the initiator's response
      // processing in NoiseHandshake.complete()).
      temp = b2sHmac(ck, erPub); // HMAC(CK3, e_r_pub) — raw bytes, SNAP variant
      ck = b2sHmac(temp, new byte[] {0x01}); // CK4
      temp = b2sHmac(ck, dh(erPriv, eiPubKey)); // HMAC(CK4, DH(e_r, e_i))
      ck = b2sHmac(temp, new byte[] {0x01}); // CK5
      temp = b2sHmac(ck, dh(erPriv, csPubKey)); // HMAC(CK5, DH(e_r, c_s))
      ck = b2sHmac(temp, new byte[] {0x01}); // CK6
      temp = b2sHmac(ck, new byte[32]); // HMAC(CK6, PSK=zeros)
      ck = b2sHmac(temp, new byte[] {0x01}); // CK7

      byte[] temp2 = b2sHmac2(temp, ck, new byte[] {0x02});
      byte[] encKey = b2sHmac2(temp, temp2, new byte[] {0x03});
      hash = b2sHash(hash, temp2); // H6

      // Encrypt the tunnel socket address assigned to this session.
      byte[] sockAddrBytes = encodeSockAddr(assignedTunnelAddress);
      byte[] encSockAddr = aeadSeal(encKey, 0, sockAddrBytes, hash); // 36 bytes

      // Build response: type(4) + serverIdx(4) + receiverIdx(4) + e_r_pub(32) + encSockAddr(36)
      // + zeros(32) = 112
      byte[] response = new byte[112];
      ByteBuffer out = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN);
      out.putInt(TYPE_HANDSHAKE_RESPONSE);
      out.putInt(1); // server sender index
      out.putInt(senderIndex);
      out.put(erPub);
      out.put(encSockAddr);
      // mac1 = MAC(HASH(LABEL_MAC1 || initiator.static_public), msg[0:offsetof(mac1)]); mac2 = 0
      setResponseMac1(response, csPub);

      // Derive the data-plane transport keys (Noise "split"): both sides compute the same temp1
      // from ck (CK7), then k1/k2 -- the initiator (client) takes k1 as its send key and k2 as its
      // receive key, so the responder (this mock) takes k1 as its receive key and k2 as its send
      // key, matching NoiseHandshake.complete()'s sendKey/recvKey derivation.
      byte[] temp1 = b2sHmac(ck, new byte[0]);
      byte[] k1 = b2sHmac(temp1, new byte[] {0x01});
      byte[] k2 = b2sHmac2(temp1, k1, new byte[] {0x02});
      synchronized (this) {
        serverRecvKey = k1;
        serverSendKey = k2;
        clientIndex = senderIndex;
        echoCounter = 0;
      }

      return response;
    } catch (InvalidCipherTextException e) {
      log.error("MockSnapService: crypto error during handshake", e);
      return null;
    }
  }

  /** The cookie for a sender: MAC(secret, sender IP address), as in ana-gotatun's RateLimiter. */
  private byte[] currentCookie(InetSocketAddress sender) {
    return b2sKeyedMac16(cookieSecret, sender.getAddress().getAddress());
  }

  private boolean hasValidMac2(byte[] packet, InetSocketAddress sender) {
    if (packet.length != 148) {
      return false;
    }
    byte[] expected = b2sKeyedMac16(currentCookie(sender), Arrays.copyOf(packet, 132));
    return Arrays.equals(expected, Arrays.copyOfRange(packet, 132, 148));
  }

  /**
   * Builds a cookie reply: type(4) + receiverIdx(4) + nonce(24) + XAEAD(HASH(LABEL_COOKIE ||
   * static_public), nonce, cookie, mac1)(32).
   */
  private byte[] buildCookieReply(byte[] initPacket, InetSocketAddress sender) {
    if (initPacket.length != 148) {
      return null;
    }
    int senderIndex = ByteBuffer.wrap(initPacket).order(ByteOrder.LITTLE_ENDIAN).getInt(4);
    byte[] mac1 = Arrays.copyOfRange(initPacket, 116, 132);
    byte[] nonce = new byte[24];
    new SecureRandom().nextBytes(nonce);
    byte[] key =
        b2sHash("cookie--".getBytes(java.nio.charset.StandardCharsets.US_ASCII), staticPublic);
    try {
      byte[] encryptedCookie = XChaCha20Poly1305.seal(key, nonce, currentCookie(sender), mac1);
      ByteBuffer out = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
      out.putInt(TYPE_COOKIE_REPLY);
      out.putInt(senderIndex);
      out.put(nonce);
      out.put(encryptedCookie);
      return out.array();
    } catch (InvalidCipherTextException e) {
      log.error("MockSnapService: crypto error building cookie reply", e);
      return null;
    }
  }

  /**
   * Decrypts a data packet from the client, forwards the plaintext verbatim to {@link
   * #remoteAddress} over {@link #remoteChannel}, waits (briefly) for its reply, and encrypts that
   * reply for the client -- a real round trip through a plain, non-SNAP "network" rather than a
   * canned response. Returns {@code null} (no reply sent) on any crypto error or if the mirror
   * doesn't answer within the timeout.
   */
  private byte[] relayToNetwork(byte[] clientPacket) {
    if (clientPacket.length < 16) {
      return null;
    }
    ByteBuffer in = ByteBuffer.wrap(clientPacket).order(ByteOrder.LITTLE_ENDIAN);
    in.getInt(); // type, already checked by the caller
    in.getInt(); // receiverIndex -- this mock only ever serves one client session at a time
    long counter = in.getLong();
    byte[] ciphertext = new byte[clientPacket.length - 16];
    in.get(ciphertext);

    byte[] recvKey;
    synchronized (this) {
      recvKey = serverRecvKey;
    }
    try {
      byte[] plaintext =
          aeadOpen(recvKey, counter, ciphertext, new byte[0], ciphertext.length - 16);
      if (plaintext.length == 0) {
        keepaliveCount.incrementAndGet();
        return null;
      }
      remoteChannel.send(ByteBuffer.wrap(plaintext), remoteAddress);
      byte[] echoed = awaitReplyFromNetwork(2000);
      if (echoed == null) {
        log.warn("MockSnapService: no reply from mirror {} within timeout", remoteAddress);
        return null;
      }
      return buildDataReply(echoed);
    } catch (InvalidCipherTextException e) {
      log.error("MockSnapService: crypto error decrypting client packet for relay", e);
      return null;
    } catch (ClosedChannelException e) {
      // Ignore: benign shutdown race if close() runs concurrently with the relay.
      return null;
    } catch (IOException e) {
      log.error("MockSnapService: error relaying through mirror {}", remoteAddress, e);
      return null;
    }
  }

  private byte[] awaitReplyFromNetwork(long timeoutMillis) throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(65535);
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (System.currentTimeMillis() < deadline) {
      buf.clear();
      InetSocketAddress from = (InetSocketAddress) remoteChannel.receive(buf);
      if (from != null) {
        buf.flip();
        byte[] result = new byte[buf.remaining()];
        buf.get(result);
        return result;
      }
      TestUtil.sleep(2);
    }
    return null;
  }

  private synchronized boolean hasSession() {
    return serverSendKey != null;
  }

  private synchronized byte[] buildDataReply(byte[] plaintext) {
    try {
      byte[] ciphertext = aeadSeal(serverSendKey, echoCounter, plaintext, new byte[0]);
      ByteBuffer out = ByteBuffer.allocate(16 + ciphertext.length).order(ByteOrder.LITTLE_ENDIAN);
      out.putInt(TYPE_DATA);
      out.putInt(clientIndex);
      out.putLong(echoCounter);
      out.put(ciphertext);
      echoCounter++;
      return out.array();
    } catch (InvalidCipherTextException e) {
      log.error("MockSnapService: crypto error building data reply", e);
      throw new IllegalStateException("MockSnapService: crypto error building data reply", e);
    }
  }

  /** Returns the server's X25519 static public key (32 bytes). */
  public byte[] getStaticPublicKey() {
    return Arrays.copyOf(staticPublic, staticPublic.length);
  }

  /**
   * Test hook: sends {@code bytes} verbatim from this mock's dataplane socket, bypassing all normal
   * handshake/echo logic. Lets a test simulate a malformed or otherwise undecryptable packet
   * arriving from the real SNAP dataplane address (as opposed to an unexpected source).
   */
  public void sendRawFromDataplane(byte[] bytes, InetSocketAddress to) throws IOException {
    dataplaneChannel.send(ByteBuffer.wrap(bytes), to);
  }

  /**
   * Test hook: encrypts {@code plaintext} as a data packet for the client with the keys of the
   * session established by the most recent handshake. The packet can be sent later (e.g. after a
   * re-handshake) with {@link #sendToClient}.
   */
  public byte[] encryptForClient(byte[] plaintext) {
    return buildDataReply(plaintext);
  }

  /** Test hook: sends {@code bytes} verbatim to the client of the most recent handshake. */
  public void sendToClient(byte[] bytes) throws IOException {
    dataplaneChannel.send(ByteBuffer.wrap(bytes), clientAddress);
  }

  /** Number of handshakes this mock has completed. */
  public int getHandshakeCount() {
    return handshakeCount.get();
  }

  /**
   * Test hook: returns a copy of the last encrypted WireGuard data packet this mock sent to the
   * client, or {@code null} if none was sent yet. Lets a test replay a genuine packet.
   */
  public byte[] getLastDataReply() {
    byte[] reply = lastDataReply;
    return reply == null ? null : Arrays.copyOf(reply, reply.length);
  }

  /** Returns the UDP address of the SNAP dataplane. */
  public InetSocketAddress getDataplaneAddress() {
    return dataplaneAddress;
  }

  /** Returns the HTTP control server address in {@code host:port} form. */
  public String getControlAddress() {
    return "127.0.0.1:" + httpServer.getListeningPort();
  }

  /** Returns the HTTP control server base URL, e.g. {@code http://127.0.0.1:PORT}. */
  public String getControlUrl() {
    return "http://127.0.0.1:" + httpServer.getListeningPort();
  }

  @Override
  public void close() {
    running = false;
    synchronized (this) {
      if (responseDelayExecutor != null) {
        responseDelayExecutor.shutdownNow();
      }
    }
    try {
      dataplaneChannel.close();
    } catch (IOException e) {
      log.warn("Error closing MockSnapService dataplane channel", e);
    }
    try {
      remoteChannel.close();
    } catch (IOException e) {
      log.warn("Error closing MockSnapService network channel", e);
    }
    defaultEchoServer.close();
    if (dataplaneThread != null) {
      try {
        dataplaneThread.join(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (httpServer != null) {
      httpServer.stop();
    }
    log.info("MockSnapService stopped");
  }

  // -------------------------------------------------------------------------
  // HTTP control server
  // -------------------------------------------------------------------------

  private class SnapControlServer extends SimpleHttpServer {

    private final String expectedToken;

    SnapControlServer(int port, String expectedToken) throws IOException {
      super(port);
      this.expectedToken = expectedToken;
      super.start();
    }

    @Override
    public Response serve(Session session) {
      if (expectedToken != null) {
        String auth = session.getAuthorization();
        if (!("Bearer " + expectedToken).equals(auth)) {
          return newFixedLengthResponse(
              Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "Unauthorized");
        }
      }
      String auth = session.getAuthorization();
      String token = auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : null;
      if (rejectExpiredJwt && MockSnapApiTokenService.isExpiredJwt(token)) {
        return newFixedLengthResponse(
            Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "Token expired");
      }
      controlRequestTokens.add(String.valueOf(token));
      if (session.getMethod() != RequestMethod.POST) {
        return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "POST expected");
      }
      String uri = session.getUri();
      if (uri.endsWith("/GetSnapDataPlaneAddress")) {
        return handleGetDataPlaneAddress(session);
      }
      if (uri.endsWith("/RegisterSnapTunIdentity")) {
        registerIdentityTokens.add(String.valueOf(token));
        return handleRegisterIdentity(session);
      }
      return newFixedLengthResponse(
          Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Unknown endpoint: " + uri);
    }

    private Response handleGetDataPlaneAddress(Session session) {
      try {
        // Parse request (body is empty for GetSnapDataPlaneRequest).
        session.getInputStream().read(new byte[4096]);
      } catch (IOException e) {
        // ignore
      }
      String dpAddress =
          dataplaneAddress.getAddress().getHostAddress() + ":" + dataplaneAddress.getPort();
      ControlService.GetSnapDataPlaneAddressResponse.Builder responseBuilder =
          ControlService.GetSnapDataPlaneAddressResponse.newBuilder()
              .setAddress(dpAddress)
              .setSnapStaticX25519(ByteString.copyFrom(staticPublic));
      if (advertiseSnapTunControlAddress) {
        responseBuilder.setSnapTunControlAddress(getControlUrl());
      }
      ControlService.GetSnapDataPlaneAddressResponse response = responseBuilder.build();
      byte[] body = response.toByteArray();
      return newFixedLengthResponse(
          Response.Status.OK,
          "application/proto",
          new java.io.ByteArrayInputStream(body),
          body.length);
    }

    private Response handleRegisterIdentity(Session session) {
      registerIdentityCallCount.incrementAndGet();
      if (registerIdentityFailuresRemaining.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
        return newFixedLengthResponse(
            Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Try again later");
      }
      try {
        // Parse request but ignore the content for the mock.
        byte[] buf = new byte[4096];
        int n = session.getInputStream().read(buf);
        ControlService.RegisterSnapTunIdentityRequest.newBuilder()
            .mergeFrom(buf, 0, Math.max(n, 0))
            .build();
      } catch (IOException e) {
        // ignore parse errors in mock
      }
      // Return all-zeros PSK share: the client treats zeros as "no PSK".
      ControlService.RegisterSnapTunIdentityResponse response =
          ControlService.RegisterSnapTunIdentityResponse.newBuilder()
              .setPskShare(ByteString.copyFrom(new byte[32]))
              .build();
      byte[] body = response.toByteArray();
      return newFixedLengthResponse(
          Response.Status.OK,
          "application/proto",
          new java.io.ByteArrayInputStream(body),
          body.length);
    }
  }

  // -------------------------------------------------------------------------
  // Wire encoding
  // -------------------------------------------------------------------------

  /**
   * Encodes a socket address as the 20-byte SNAP format: ipVersion(1) + reserved(1) + port(2,BE) +
   * ip(16).
   */
  private static byte[] encodeSockAddr(InetSocketAddress addr) {
    ByteBuffer out = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
    out.put((byte) 0x04); // IPv4
    out.put((byte) 0x00); // reserved
    out.putShort((short) addr.getPort());
    byte[] ip4 = addr.getAddress().getAddress(); // 4 bytes
    byte[] ipBytes = new byte[16];
    System.arraycopy(ip4, 0, ipBytes, 12, 4); // IPv4 goes in the last 4 bytes
    out.put(ipBytes);
    return out.array();
  }

  // -------------------------------------------------------------------------
  // Crypto helpers (mirrors private methods in SnapTunnel)
  // -------------------------------------------------------------------------

  private static byte[] dh(
      X25519PrivateKeyParameters privateKey, X25519PublicKeyParameters publicKey) {
    byte[] secret = new byte[32];
    privateKey.generateSecret(publicKey, secret, 0);
    return secret;
  }

  private static byte[] aeadSeal(byte[] key, long counter, byte[] data, byte[] aad)
      throws InvalidCipherTextException {
    byte[] nonce = buildNonce(counter);
    ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
    cipher.init(true, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
    byte[] out = new byte[cipher.getOutputSize(data.length)];
    int len = cipher.processBytes(data, 0, data.length, out, 0);
    len += cipher.doFinal(out, len);
    return Arrays.copyOf(out, len);
  }

  private static byte[] aeadOpen(byte[] key, long counter, byte[] data, byte[] aad, int plainLen)
      throws InvalidCipherTextException {
    byte[] nonce = buildNonce(counter);
    ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
    cipher.init(false, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
    byte[] out = new byte[Math.max(plainLen, cipher.getOutputSize(data.length))];
    int len = cipher.processBytes(data, 0, data.length, out, 0);
    len += cipher.doFinal(out, len);
    return Arrays.copyOf(out, len);
  }

  private static byte[] buildNonce(long counter) {
    // WireGuard nonce: 4 zero bytes + 8-byte LE counter
    byte[] nonce = new byte[12];
    ((ByteBuffer) ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN).position(4))
        .asLongBuffer()
        .put(counter);
    return nonce;
  }

  private static byte[] b2sHash(byte[] data1, byte[] data2) {
    Blake2sDigest digest = new Blake2sDigest(256);
    digest.update(data1, 0, data1.length);
    digest.update(data2, 0, data2.length);
    byte[] out = new byte[32];
    digest.doFinal(out, 0);
    return out;
  }

  private static byte[] b2sHmac(byte[] key, byte[] data) {
    HMac hmac = new HMac(new Blake2sDigest(256));
    hmac.init(new KeyParameter(key));
    hmac.update(data, 0, data.length);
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

  private static int compareUnsigned(byte[] a, byte[] b) {
    for (int i = 0; i < a.length; i++) {
      int c = Integer.compare(a[i] & 0xff, b[i] & 0xff);
      if (c != 0) {
        return c;
      }
    }
    return 0;
  }

  private static byte[] b2sKeyedMac16(byte[] key, byte[] data) {
    Blake2sDigest digest = new Blake2sDigest(key, 16, null, null);
    digest.update(data, 0, data.length);
    byte[] out = new byte[16];
    digest.doFinal(out, 0);
    return out;
  }

  // -------------------------------------------------------------------------
  // Utilities
  // -------------------------------------------------------------------------

  private static int parsePort(String address) {
    // Handles both "host:port" and "[ipv6]:port".
    int last = address.lastIndexOf(':');
    if (last < 0) {
      throw new IllegalArgumentException("Cannot parse port from address: " + address);
    }
    return Integer.parseInt(address.substring(last + 1));
  }
}
