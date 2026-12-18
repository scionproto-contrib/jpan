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

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;

import org.junit.jupiter.api.Test;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.util.IPHelper;

/** Border router lookup with several local ISD-ASes, see issue #357. */
class LocalASTest {

  private static final long ISD_AS_1 = ScionUtil.parseIA("1-ff00:0:110");
  private static final long ISD_AS_2 = ScionUtil.parseIA("2-ff00:0:210");
  private static final String BR_1 = "127.0.0.11:31001";
  private static final String BR_2 = "127.0.0.21:31002";

  @Test
  void getBorderRouterAddress_sameInterfaceIdInTwoIsdAses() {
    // Interface IDs are only unique within an AS: both ASes have a border router with ID 1.
    LocalAS.BorderRouter br1 = new LocalAS.BorderRouter(BR_1, ISD_AS_1);
    br1.addInterface(1);
    br1.addInterface(2);
    LocalAS.BorderRouter br2 = new LocalAS.BorderRouter(BR_2, ISD_AS_2);
    br2.addInterface(1);

    LocalAS localAS = create(br1, br2);

    assertEquals(addr(BR_1), localAS.getBorderRouterAddress(ISD_AS_1, 1));
    assertEquals(addr(BR_1), localAS.getBorderRouterAddress(ISD_AS_1, 2));
    assertEquals(addr(BR_2), localAS.getBorderRouterAddress(ISD_AS_2, 1));
  }

  @Test
  void getBorderRouterAddress_unknownIsdAsOrInterface_returnsNull() {
    LocalAS.BorderRouter br1 = new LocalAS.BorderRouter(BR_1, ISD_AS_1);
    br1.addInterface(1);

    LocalAS localAS = create(br1);

    // Interface 2 exists nowhere, and ISD_AS_2 is not local.
    assertNull(localAS.getBorderRouterAddress(ISD_AS_1, 2));
    assertNull(localAS.getBorderRouterAddress(ISD_AS_2, 1));
  }

  private static LocalAS create(LocalAS.BorderRouter... borderRouters) {
    HashMap<Long, Integer> mtu = new HashMap<>();
    mtu.put(ISD_AS_1, 1200);
    mtu.put(ISD_AS_2, 1200);
    return new LocalAS(
        LocalAS.Type.E_API_UDP,
        Arrays.asList(ISD_AS_1, ISD_AS_2),
        false,
        mtu,
        LocalAS.DispatcherPortRange.createAll(),
        Collections.emptyList(),
        Collections.emptyList(),
        Arrays.asList(borderRouters),
        null,
        null,
        null);
  }

  private static InetSocketAddress addr(String address) {
    return IPHelper.toInetSocketAddress(address);
  }
}
