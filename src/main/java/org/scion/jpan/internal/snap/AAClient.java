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
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.internal.util.HttpEndpoint;
import org.scion.jpan.internal.util.ProtoHttp;
import org.scion.jpan.proto.snap.aa.AuthServiceOuterClass;

/** Client for the SNAP authentication (AA) service: exchanges an API key for a SNAP token. */
public final class AAClient {

  private AAClient() {}

  /**
   * @throws ScionRuntimeException if the request fails or the response has no token
   */
  public static Result fetch(String apiKey, String serverUrl) {
    String baseUrl = HttpEndpoint.normalizeBaseUrl(serverUrl, "https");
    if (!HttpEndpoint.isSecure(baseUrl)) {
      // Like scion-sdk: the request carries the API key.
      throw new ScionRuntimeException("SNAP authentication service must use https: " + baseUrl);
    }
    AuthServiceOuterClass.AuthenticateByKeyRequest request =
        AuthServiceOuterClass.AuthenticateByKeyRequest.newBuilder()
            .setApiKey(apiKey)
            .setDeviceId("jpan-app")
            .setRequestedValidity(0)
            .build();
    AuthServiceOuterClass.AuthenticateByKeyResponse parsed;
    try {
      byte[] responseBytes =
          ProtoHttp.post(
              ProtoHttp.newClient(),
              baseUrl + "/anapaya.aa.v1.AuthService/AuthenticateByKey",
              request.toByteArray(),
              null);
      parsed =
          AuthServiceOuterClass.AuthenticateByKeyResponse.newBuilder()
              .mergeFrom(responseBytes)
              .build();
    } catch (IOException e) {
      throw new ScionRuntimeException("SNAP authentication failed at " + serverUrl, e);
    }
    if (parsed.getSnapToken().isEmpty()) {
      throw new ScionRuntimeException("SNAP authentication returned no token: " + serverUrl);
    }
    String discoveryUrl = null;
    if (parsed.hasMetadata() && parsed.getMetadata().hasEndhostApiDiscoveryUrl()) {
      String url = parsed.getMetadata().getEndhostApiDiscoveryUrl();
      if (!url.isEmpty()) {
        discoveryUrl = url;
      }
    }
    return new Result(parsed.getSnapToken(), discoveryUrl);
  }

  public static final class Result {
    public final String snapToken;

    /** Optional Endhost API discovery URL. */
    public final String endhostApiDiscoveryUrl;

    Result(String snapToken, String endhostApiDiscoveryUrl) {
      this.snapToken = snapToken;
      this.endhostApiDiscoveryUrl = endhostApiDiscoveryUrl;
    }
  }
}
