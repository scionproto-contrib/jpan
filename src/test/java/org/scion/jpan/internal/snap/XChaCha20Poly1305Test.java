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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.bouncycastle.crypto.InvalidCipherTextException;
import org.bouncycastle.util.encoders.Hex;
import org.junit.jupiter.api.Test;

/** Test vectors from draft-irtf-cfrg-xchacha-03. */
class XChaCha20Poly1305Test {

  private static byte[] range(int from, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (from + i);
    }
    return b;
  }

  @Test
  void hChaCha20_testVector() {
    // Section 2.2.1
    byte[] key = range(0, 32);
    byte[] nonce = Hex.decode("000000090000004a0000000031415927");
    byte[] expected =
        Hex.decode("82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc");
    assertArrayEquals(expected, XChaCha20Poly1305.hChaCha20(key, nonce));
  }

  @Test
  void aead_testVector() throws InvalidCipherTextException {
    // Section A.3.1
    byte[] plaintext =
        ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the "
                + "future, sunscreen would be it.")
            .getBytes(StandardCharsets.US_ASCII);
    byte[] aad = Hex.decode("50515253c0c1c2c3c4c5c6c7");
    byte[] key = range(0x80, 32);
    byte[] nonce = range(0x40, 24);
    byte[] expected =
        Hex.decode(
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb"
                + "731c7f1b0b4aa6440bf3a82f4eda7e39ae64c6708c54c216cb96b72e1213b452"
                + "2f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3fff9"
                + "21f9664c97637da9768812f615c68b13b52e"
                + "c0875924c1c7987947deafd8780acf49");

    assertArrayEquals(expected, XChaCha20Poly1305.seal(key, nonce, plaintext, aad));
    assertArrayEquals(plaintext, XChaCha20Poly1305.open(key, nonce, expected, aad));
  }

  @Test
  void open_wrongAad_fails() throws InvalidCipherTextException {
    byte[] key = range(0x80, 32);
    byte[] nonce = range(0x40, 24);
    byte[] aad = range(1, 16);
    byte[] sealed = XChaCha20Poly1305.seal(key, nonce, range(7, 16), aad);
    byte[] otherAad = Arrays.copyOf(aad, aad.length);
    otherAad[0] ^= 1;
    assertThrows(
        InvalidCipherTextException.class,
        () -> XChaCha20Poly1305.open(key, nonce, sealed, otherAad));
  }
}
