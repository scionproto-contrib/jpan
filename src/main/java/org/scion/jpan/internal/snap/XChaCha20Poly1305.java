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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.crypto.modes.ChaCha20Poly1305;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.KeyParameter;

/**
 * XChaCha20-Poly1305 AEAD (draft-irtf-cfrg-xchacha), used by WireGuard cookie replies. BouncyCastle
 * only provides the 96-bit-nonce ChaCha20-Poly1305, so this derives a subkey with HChaCha20 from
 * the first 16 nonce bytes and then runs ChaCha20-Poly1305 with the nonce {@code 0x00000000 ||
 * nonce[16..24]}.
 *
 * <p>Public only so that test utilities in other packages can produce cookie replies; not API.
 */
public final class XChaCha20Poly1305 {

  public static final int KEY_LEN = 32;
  public static final int NONCE_LEN = 24;
  public static final int TAG_LEN = 16;

  private static final int[] SIGMA = {0x61707865, 0x3320646e, 0x79622d32, 0x6b206574};

  private XChaCha20Poly1305() {}

  public static byte[] seal(byte[] key, byte[] nonce24, byte[] plaintext, byte[] aad)
      throws InvalidCipherTextException {
    return process(true, key, nonce24, plaintext, aad);
  }

  public static byte[] open(byte[] key, byte[] nonce24, byte[] ciphertext, byte[] aad)
      throws InvalidCipherTextException {
    return process(false, key, nonce24, ciphertext, aad);
  }

  private static byte[] process(
      boolean encrypt, byte[] key, byte[] nonce24, byte[] data, byte[] aad)
      throws InvalidCipherTextException {
    if (key.length != KEY_LEN || nonce24.length != NONCE_LEN) {
      throw new IllegalArgumentException("XChaCha20-Poly1305 needs a 32-byte key, 24-byte nonce");
    }
    byte[] subKey = hChaCha20(key, Arrays.copyOfRange(nonce24, 0, 16));
    byte[] nonce12 = new byte[12];
    System.arraycopy(nonce24, 16, nonce12, 4, 8);
    ChaCha20Poly1305 cipher = new ChaCha20Poly1305();
    cipher.init(encrypt, new AEADParameters(new KeyParameter(subKey), 128, nonce12, aad));
    byte[] out = new byte[cipher.getOutputSize(data.length)];
    int len = cipher.processBytes(data, 0, data.length, out, 0);
    len += cipher.doFinal(out, len);
    return Arrays.copyOf(out, len);
  }

  /** HChaCha20 subkey derivation, see draft-irtf-cfrg-xchacha section 2.2. */
  static byte[] hChaCha20(byte[] key, byte[] nonce16) {
    if (key.length != KEY_LEN || nonce16.length != 16) {
      throw new IllegalArgumentException("HChaCha20 needs a 32-byte key and a 16-byte nonce");
    }
    ByteBuffer keyBuf = ByteBuffer.wrap(key).order(ByteOrder.LITTLE_ENDIAN);
    ByteBuffer nonceBuf = ByteBuffer.wrap(nonce16).order(ByteOrder.LITTLE_ENDIAN);
    int[] x = new int[16];
    System.arraycopy(SIGMA, 0, x, 0, 4);
    for (int i = 0; i < 8; i++) {
      x[4 + i] = keyBuf.getInt();
    }
    for (int i = 0; i < 4; i++) {
      x[12 + i] = nonceBuf.getInt();
    }
    for (int i = 0; i < 10; i++) {
      // column rounds
      quarterRound(x, 0, 4, 8, 12);
      quarterRound(x, 1, 5, 9, 13);
      quarterRound(x, 2, 6, 10, 14);
      quarterRound(x, 3, 7, 11, 15);
      // diagonal rounds
      quarterRound(x, 0, 5, 10, 15);
      quarterRound(x, 1, 6, 11, 12);
      quarterRound(x, 2, 7, 8, 13);
      quarterRound(x, 3, 4, 9, 14);
    }
    ByteBuffer out = ByteBuffer.allocate(KEY_LEN).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < 4; i++) {
      out.putInt(x[i]);
    }
    for (int i = 12; i < 16; i++) {
      out.putInt(x[i]);
    }
    return out.array();
  }

  private static void quarterRound(int[] x, int a, int b, int c, int d) {
    x[a] += x[b];
    x[d] = Integer.rotateLeft(x[d] ^ x[a], 16);
    x[c] += x[d];
    x[b] = Integer.rotateLeft(x[b] ^ x[c], 12);
    x[a] += x[b];
    x[d] = Integer.rotateLeft(x[d] ^ x[a], 8);
    x[c] += x[d];
    x[b] = Integer.rotateLeft(x[b] ^ x[c], 7);
  }
}
