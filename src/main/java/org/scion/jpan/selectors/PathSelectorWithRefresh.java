// Copyright 2025 ETH Zurich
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

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.scion.jpan.*;
import org.scion.jpan.internal.util.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The PathSelectorWithRefresh will periodically poll the ScionService for new paths. It will poll
 * for new path either if: a path is "about" to expire, or if the polling interval elapses.<br>
 * A path is considered to "about" to expire if it is going to expire its expiration date is before
 * ( now + {@link Constants#DEFAULT_PATH_EXPIRY_MARGIN} - {@link
 * Constants#DEFAULT_PATH_POLLING_INTERVAL}).
 *
 * <p>The current path will be replaced if a "better" path (according to the PathPolicy) is
 * available, even if the current path is still valid.
 *
 * @see PathSelector
 */
public class PathSelectorWithRefresh implements PathSelector {

  private static final Logger LOG =
      LoggerFactory.getLogger(PathSelectorWithRefresh.class.getName());
  private static final ScheduledThreadPoolExecutor timer;

  static {
    timer =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable);
              thread.setDaemon(true);
              return thread;
            });
    timer.setRemoveOnCancelPolicy(true);
  }

  private final Runnable timerTask;
  private final List<Future<?>> timerFutures = new CopyOnWriteArrayList<>();
  protected final ScionService service;
  private final ScionUnderlay underlay;
  private ScionSocketAddress dstAddress = null;
  private PathPolicy pathPolicy;

  private final Map<Entry, Entry> faultyPaths = new HashMap<>();
  private final List<Entry> availablePaths = new ArrayList<>();
  // NOTE: This field is made atomic to avoid synchronized access which may cause blocking while
  // paths are refreshed.
  private final AtomicReference<Entry> usedPath = new AtomicReference<>();

  private final int configPathPollIntervalMs;
  private int configExpirationMarginMs;

  protected static class Entry {
    private final Path path;
    private double rank;
    private Instant timestamp;
    private final long[] pathHashBase;
    private final int hashCode;

    Entry(Path path, double rank) {
      this.path = path;
      this.rank = rank;

      pathHashBase = calcHashBase(path);
      hashCode = Arrays.hashCode(pathHashBase);
    }

    private long[] calcHashBase(Path path) {
      // The hashcode should depend on interfaces and ASes, but not on expiration time.
      long[] ret = new long[path.getMetadata().getInterfaces().size() * 2];
      int n = 0;
      for (PathMetadata.PathInterface i : path.getMetadata().getInterfaces()) {
        ret[n++] = i.getIsdAs();
        ret[n++] = i.getId();
      }
      return ret;
    }

    private void setFaulty(Instant timestamp) {
      this.timestamp = timestamp;
    }

    public Entry setRank(double rank) {
      this.rank = rank;
      return this;
    }

    @Override
    public int hashCode() {
      return hashCode;
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj) {
        return true;
      }
      if (obj == null || getClass() != obj.getClass()) {
        return false;
      }
      Entry other = (Entry) obj;
      return hashCode == other.hashCode && Arrays.equals(pathHashBase, other.pathHashBase);
    }

    /**
     * @param p Path
     * @return 'true' iff both paths have the same ISD/AS sequence and interface IDs. MAC codes,
     *     expiration dates and IP/port are ignored.
     */
    public boolean pathEquals(Path p) {
      if (Objects.deepEquals(path.getRawPath(), p.getRawPath())) {
        // The usual case, this is the same object or at least identical raw path (including
        // expiration dates).
        return true;
      }
      long[] hashBase2 = calcHashBase(p);
      return Objects.deepEquals(pathHashBase, hashBase2);
    }

    public double getRank() {
      return rank;
    }

    public Instant getTimestamp() {
      return timestamp;
    }

    public Path getPath() {
      return path;
    }
  }

  public static PathSelectorWithRefresh create(
      ScionService service, PathPolicy policy, int expirationMarginMs, int pathPollIntervalMs) {
    return new PathSelectorWithRefresh(service, policy, expirationMarginMs, pathPollIntervalMs);
  }

  public static PathSelectorWithRefresh create(ScionService service, PathPolicy policy) {
    return new PathSelectorWithRefresh(service, policy);
  }

  /**
   * @param underlay the underlay whose paths the selector returns
   * @param policy the path policy
   * @return a new path selector
   */
  public static PathSelectorWithRefresh create(ScionUnderlay underlay, PathPolicy policy) {
    return new PathSelectorWithRefresh(
        underlay,
        policy,
        Config.getPathExpiryMarginSeconds() * 1000,
        Config.getPathPollingIntervalSeconds() * 1000);
  }

  public static PathSelectorWithRefresh create(
      ScionUnderlay underlay, PathPolicy policy, int expirationMarginMs, int pathPollIntervalMs) {
    return new PathSelectorWithRefresh(underlay, policy, expirationMarginMs, pathPollIntervalMs);
  }

  protected PathSelectorWithRefresh(ScionService service, PathPolicy policy) {
    this(
        service,
        policy,
        Config.getPathExpiryMarginSeconds() * 1000,
        Config.getPathPollingIntervalSeconds() * 1000);
  }

  /** Uses the default underlay of the service. */
  protected PathSelectorWithRefresh(
      ScionService service, PathPolicy policy, int expirationMarginMs, int pathPollIntervalMs) {
    this(service, null, policy, expirationMarginMs, pathPollIntervalMs);
  }

  protected PathSelectorWithRefresh(
      ScionUnderlay underlay, PathPolicy policy, int expirationMarginMs, int pathPollIntervalMs) {
    this(
        underlay == null ? null : underlay.getService(),
        underlay,
        policy,
        expirationMarginMs,
        pathPollIntervalMs);
  }

  /**
   * @param underlay the underlay, or {@code null} for the default underlay of the service
   */
  private PathSelectorWithRefresh(
      ScionService service,
      ScionUnderlay underlay,
      PathPolicy policy,
      int expirationMarginMs,
      int pathPollIntervalMs) {
    if (service == null) {
      throw new IllegalArgumentException();
    }
    this.service = service;
    this.underlay = underlay;
    this.dstAddress = null;
    this.pathPolicy = policy;
    this.configPathPollIntervalMs = pathPollIntervalMs;
    this.configExpirationMarginMs = expirationMarginMs;

    this.timerTask =
        new TimerTask() {
          @Override
          public void run() {
            try {
              synchronized (PathSelectorWithRefresh.this) {
                if (isOpen()) {
                  refreshPaths();
                }
              }
            } catch (Exception e) {
              String time = configPathPollIntervalMs + "ms";
              LOG.error("Exception in PathSelector timer task, trying again in {}", time, e);
            }
          }
        };
  }

  /** Refresh paths from path server. */
  // Synchronized because it is called by timer
  private synchronized void refreshPaths() {
    // Purpose:
    // 1) Get new paths from the service
    // 2) Discard paths that are about to expire
    // 3) Consider retrying path that were broken TODO

    // 1) Get new paths from the service
    List<Path> paths =
        underlay == null ? service.getPaths(dstAddress) : service.getPaths(dstAddress, underlay);
    List<Path> newPaths2 = pathPolicy.filter(paths);
    availablePaths.clear();
    int n = 0;
    for (Path p : newPaths2) {
      // Avoid paths that are about to expire
      if (!isExpiringInNextPeriod(p)) {
        Entry newEntry = new Entry(p, n++);
        availablePaths.add(newEntry);
      }
    }

    if (availablePaths.isEmpty()) {
      LOG.warn("No free path available.");
      usedPath.set(null);
      return;
    }

    // We check all new path for whether they were reported faulty.
    // We also clean up the faulty list so it doesn't remove any paths that were not also
    // offered in the last request.
    List<Entry> newFaulty = new ArrayList<>();
    Iterator<Entry> itUnused = availablePaths.iterator();
    while (itUnused.hasNext()) {
      Entry newEntry = itUnused.next();
      faultyPaths.computeIfPresent(
          newEntry,
          (k, v) -> {
            // In case we retry this path later.
            newEntry.setFaulty(v.timestamp);
            newFaulty.add(newEntry);
            // Remove from list of path that are free to use.
            itUnused.remove();
            return v;
          });
    }
    faultyPaths.clear();
    newFaulty.forEach(e -> faultyPaths.put(e, e));

    if (availablePaths.isEmpty()) {
      // try faulty paths again -> ordered by how long ago they were reported faulty
      faultyPaths.forEach((k, v) -> availablePaths.add(v));
      availablePaths.sort(Comparator.comparing(Entry::getTimestamp).thenComparing(Entry::getRank));
      availablePaths.forEach(e -> e.timestamp = null);
      faultyPaths.clear();
    }

    // Replace current path with the best available path.
    findFreePath();
  }

  private void findFreePath() {
    usedPath.set(availablePaths.get(0));
  }

  @Override
  public synchronized void refresh() {
    refreshPaths();
  }

  /**
   * Report paths as faulty. The algorithm is pretty simple: This method tags all paths as faulty
   * that use the ISD/AS and at least one of the interfaces that are reported in the error.
   *
   * <p>A more advanced algorithm could also de-rank any path through an affected AS, even if other
   * interfaces are used (especially if internal connectivity is affected) or when the AS is
   * addressed through a different ISD.
   *
   * @param error The SCMP error.
   */
  @Override
  public synchronized void reportError(Scmp.ErrorMessage error) {
    long faultyIsdAs;
    long ifId1;
    Long ifId2 = null;
    // Only errors 5 and 6 give us useful information
    if (error instanceof Scmp.Error5Message) {
      Scmp.Error5Message error5 = (Scmp.Error5Message) error;
      faultyIsdAs = error5.getIsdAs();
      ifId1 = error5.getInterfaceId();
    } else if (error instanceof Scmp.Error6Message) {
      Scmp.Error6Message error6 = (Scmp.Error6Message) error;
      faultyIsdAs = error6.getIsdAs();
      ifId1 = error6.getIngressId();
      ifId2 = error6.getEgressId();
    } else {
      return;
    }

    // Mark unused paths with faulty interfaces as faulty
    Iterator<Entry> availableIter = availablePaths.iterator();
    while (availableIter.hasNext()) {
      Entry e = availableIter.next();
      PathMetadata meta = e.path.getMetadata();
      if (ScionUtil.isPathUsingInterface(meta, faultyIsdAs, ifId1)
          && (ifId2 == null || ScionUtil.isPathUsingInterface(meta, faultyIsdAs, ifId2))) {
        availableIter.remove();
        e.setFaulty(Instant.now());
        faultyPaths.put(e, e);
      }
    }

    // Find new path
    if (availablePaths.isEmpty()) {
      refreshPaths();
      return;
    }
    findFreePath();
  }

  @Override
  public synchronized PathPolicy getPathPolicy() {
    return pathPolicy;
  }

  @Override
  public synchronized void setPathPolicy(PathPolicy pathPolicy) {
    this.pathPolicy = pathPolicy;
  }

  private boolean isExpiringInNextPeriod(Path path) {
    int expirationDeltaMs = configPathPollIntervalMs - configExpirationMarginMs;
    long epochSeconds = path.getMetadata().getExpiration();
    return epochSeconds < Instant.now().getEpochSecond() + expirationDeltaMs / 1000;
  }

  /**
   * @return The best path.
   */
  @Override
  public Path getPath() {
    assertOpen();
    // NOTE: This method is _not_ synchronized to avoid blocking while paths are refreshed.
    return usedPath.get() == null ? null : usedPath.get().path;
  }

  @Override
  public ScionSocketAddress getRemoteSocketAddress() {
    return dstAddress;
  }

  /**
   * Initialize the PathSelector and start providing paths. The path selector will (in this call)
   * request a set of path from the path service. Later, new paths will be requested automatically
   * if a path is expired or about to expire or if the path is reported faulty.
   *
   * @throws IllegalStateException if the PathSelector is already running
   * @see PathSelector#open(ScionSocketAddress)
   */
  @Override
  public synchronized void open(ScionSocketAddress remote) {
    if (isOpen()) {
      throw new IllegalStateException("Path selector is already running");
    }
    this.dstAddress = remote;

    // fetch new paths
    refreshPaths();

    timerFutures.add(
        timer.scheduleAtFixedRate(
            timerTask, configPathPollIntervalMs, configPathPollIntervalMs, TimeUnit.MILLISECONDS));
  }

  private void assertOpen() {
    if (!isOpen()) {
      throw new IllegalStateException("Path selector is not open");
    }
  }

  @Override
  public synchronized void close() {
    for (Future<?> timerFuture : timerFutures) {
      timerFuture.cancel(true);
    }
    timerFutures.clear();
    this.dstAddress = null;
    this.availablePaths.clear();
    this.usedPath.set(null);
    this.faultyPaths.clear();
  }

  @Override
  public synchronized void setExpirationSafetyMargin(int cfgExpirationSafetyMargin) {
    configExpirationMarginMs = cfgExpirationSafetyMargin * 1000;
  }

  /**
   * Apply an ordering to the available paths. The entries will buy ordered by "rank" in ascending
   * order.
   *
   * @param rankingFn ranking function
   */
  protected synchronized void applyRanking(Consumer<List<Entry>> rankingFn) {
    assertOpen();
    rankingFn.accept(availablePaths);
    availablePaths.sort(Comparator.comparingDouble(Entry::getRank));
    findFreePath();
  }

  /**
   * Schedule a fixed rate task to be executed by this selector. The task will automatically be
   * stopped when {@link #close()} is called.
   *
   * @param timerTask the task
   * @param delayMs delay before first execution (milliseconds)
   * @param periodMs execution interval (milliseconds)
   */
  protected synchronized void addScheduledTask(Runnable timerTask, int delayMs, int periodMs) {
    timerFutures.add(
        timer.scheduleAtFixedRate(timerTask, delayMs, periodMs, TimeUnit.MILLISECONDS));
  }

  @Override
  public synchronized boolean isOpen() {
    return this.dstAddress != null;
  }

  static int getQueueSize() {
    return timer.getQueue().size();
  }

  public static class Factory extends PathSelectorFactory.AbstractPathSelectorFactory {

    private static final PathSelectorFactory INSTANCE = new Factory(PathPolicy.DEFAULT);

    public static PathSelectorFactory instance() {
      return INSTANCE;
    }

    protected Factory(PathPolicy defaultPolicy) {
      super(defaultPolicy);
    }

    public static PathSelectorFactory create(PathPolicy defaultPolicy) {
      return new Factory(defaultPolicy);
    }

    public PathSelector createPathSelector(ScionService service) {
      return PathSelectorWithRefresh.create(service, getDefaultPolicy());
    }

    @Override
    public PathSelector createPathSelector(ScionUnderlay underlay) {
      return PathSelectorWithRefresh.create(underlay, getDefaultPolicy());
    }
  }
}
