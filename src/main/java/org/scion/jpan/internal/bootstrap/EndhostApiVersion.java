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

package org.scion.jpan.internal.bootstrap;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The version of the endhost API that a server implements, as reported in the HTTP response header
 * {@value #HEADER}.
 *
 * <p>The major version is the version of the proto package in the request path, e.g. 1 for {@code
 * scion.endhost.v1}. The minor version is the highest minor version whose mandatory parts the
 * server implements completely. A server ignores request fields that it does not know, so a client
 * must not depend on a request field that the reported minor version does not contain.
 *
 * @see <a
 *     href="https://github.com/scionproto/scion/blob/master/doc/dev/design/endhost-api.rst">Endhost
 *     API design</a>
 */
public final class EndhostApiVersion {

  private static final Logger LOG = LoggerFactory.getLogger(EndhostApiVersion.class);

  /** The response header with the API version, e.g. "1.2". */
  public static final String HEADER = "Endhost-API-Version";

  /** The response header with the vendor's server version, e.g. "xyz-3.4.1"; for logs only. */
  public static final String SERVER_VERSION_HEADER = "Endhost-API-Server-Version";

  private static final Pattern PATTERN = Pattern.compile("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");

  private final int major;
  private final int minor;

  private EndhostApiVersion(int major, int minor) {
    this.major = major;
    this.minor = minor;
  }

  /**
   * Parses the value of the {@value #HEADER} header.
   *
   * <p>If the header is absent, the server implements minor version 0. If the header is malformed
   * or its major version differs from the request path, this logs a warning and also returns minor
   * version 0, which is the safe assumption for using request fields.
   *
   * @param requestMajor the major version of the request path, e.g. 1 for {@code scion.endhost.v1}
   * @param header the value of the header, or {@code null} if the response does not have it
   * @return the API version
   */
  public static EndhostApiVersion parse(int requestMajor, String header) {
    if (header == null) {
      return new EndhostApiVersion(requestMajor, 0);
    }
    Matcher m = PATTERN.matcher(header.trim());
    if (!m.matches()) {
      LOG.warn("Malformed {} header: \"{}\", assuming {}.0", HEADER, header, requestMajor);
      return new EndhostApiVersion(requestMajor, 0);
    }
    int major;
    int minor;
    try {
      major = Integer.parseInt(m.group(1));
      minor = Integer.parseInt(m.group(2));
    } catch (NumberFormatException e) {
      // The numbers match the pattern but do not fit into an int.
      LOG.warn("Malformed {} header: \"{}\", assuming {}.0", HEADER, header, requestMajor);
      return new EndhostApiVersion(requestMajor, 0);
    }
    if (major != requestMajor) {
      LOG.warn(
          "{} header \"{}\" does not match the request's major version {}, assuming {}.0",
          HEADER,
          header,
          requestMajor,
          requestMajor);
      return new EndhostApiVersion(requestMajor, 0);
    }
    return new EndhostApiVersion(major, minor);
  }

  public int getMajor() {
    return major;
  }

  public int getMinor() {
    return minor;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof EndhostApiVersion)) {
      return false;
    }
    EndhostApiVersion that = (EndhostApiVersion) o;
    return major == that.major && minor == that.minor;
  }

  @Override
  public int hashCode() {
    return Objects.hash(major, minor);
  }

  @Override
  public String toString() {
    return major + "." + minor;
  }
}
