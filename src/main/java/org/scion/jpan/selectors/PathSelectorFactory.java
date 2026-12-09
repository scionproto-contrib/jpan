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

package org.scion.jpan.selectors;

import org.scion.jpan.*;

public interface PathSelectorFactory {

  /**
   * @param service the service; the selector uses paths of its default underlay
   * @return a new path selector
   */
  PathSelector createPathSelector(ScionService service);

  /**
   * Creates a path selector for a channel of the given underlay. The selector must only return
   * paths of that underlay. The default implementation calls {@link
   * #createPathSelector(ScionService)}, which is only correct for the default underlay of the
   * service; for any other underlay it throws. Implementations that should work with other
   * underlays must override it.
   *
   * @param underlay the underlay of the channel
   * @return a new path selector
   * @throws UnsupportedOperationException if the underlay is not the default underlay of its
   *     service and this method is not overridden.
   */
  default PathSelector createPathSelector(ScionUnderlay underlay) {
    ScionService service = underlay.getService();
    if (underlay != service.getDefaultUnderlay()) {
      throw new UnsupportedOperationException(
          getClass().getName()
              + " does not support underlays other than the default underlay of the service: "
              + underlay
              + ". Override createPathSelector(ScionUnderlay).");
    }
    return createPathSelector(service);
  }

  abstract class AbstractPathSelectorFactory implements PathSelectorFactory {
    private final PathPolicy defaultPolicy;

    protected AbstractPathSelectorFactory(PathPolicy defaultPolicy) {
      this.defaultPolicy = defaultPolicy;
    }

    public PathPolicy getDefaultPolicy() {
      return defaultPolicy;
    }
  }
}
