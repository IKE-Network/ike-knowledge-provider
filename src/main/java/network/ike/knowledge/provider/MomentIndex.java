package network.ike.knowledge.provider;

import dev.ikm.tinkar.entity.Entity;
import dev.ikm.tinkar.entity.SemanticEntity;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.StampEntity;
import org.eclipse.collections.api.factory.primitive.LongLists;
import org.eclipse.collections.api.factory.primitive.LongObjectMaps;
import org.eclipse.collections.api.factory.primitive.LongSets;
import org.eclipse.collections.api.list.primitive.MutableLongList;
import org.eclipse.collections.api.map.primitive.ImmutableLongObjectMap;
import org.eclipse.collections.api.map.primitive.MutableLongObjectMap;
import org.eclipse.collections.api.set.primitive.LongSet;
import org.eclipse.collections.api.set.primitive.MutableLongSet;

import java.util.Arrays;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * Where the stated definitions and the stated navigation have versions, read once, before the
 * moments (KEC 2026-12-15, IKE-Network/ike-issues#1478): for each path, the times at which a
 * version was written there, and at each time the stated definitions with a version there and the
 * concepts whose stated navigation has one.
 *
 * <p>A view moved along one path from one time to a later one reads differently only what has a
 * version on that path between the two: an origin path's part of a view ends at the origin's own
 * time, not the view's. So from one moment to the next on a path, the definitions read again are
 * those with a version on the path after the moment before, up to this one, and no other
 * definition can read differently. The same holds for the stated navigation the sources brought;
 * what the navigation step writes itself is written after this index is read.
 *
 * <p>The index keeps one nid for each version, in sorted arrays by path and time, and no version
 * that is not committed, or was canceled: neither is read at any moment.
 */
final class MomentIndex {

    /**
     * The versions of one pattern on one path.
     *
     * @param times the times with a version, from the earliest to the latest
     * @param nids  for each time, the sorted, distinct nids of what has a version then
     */
    private record OnPath(long[] times, long[][] nids) {

        /** The nids with a version at a time after {@code after}, up to and including {@code upTo}. */
        long[] between(long after, long upTo) {
            int first = firstAfter(after);
            int end = firstAfter(upTo);
            if (first >= end) {
                return new long[0];
            }
            if (end - first == 1) {
                return nids[first].clone();
            }
            MutableLongSet union = LongSets.mutable.empty();
            for (int at = first; at < end; at++) {
                union.addAll(nids[at]);
            }
            return union.toSortedArray();
        }

        /** The index of the first time later than the one given. */
        private int firstAfter(long time) {
            int low = 0;
            int high = times.length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (times[middle] <= time) {
                    low = middle + 1;
                } else {
                    high = middle;
                }
            }
            return low;
        }
    }

    private final ImmutableLongObjectMap<OnPath> definitions;
    private final ImmutableLongObjectMap<OnPath> navigation;

    private MomentIndex(ImmutableLongObjectMap<OnPath> definitions, ImmutableLongObjectMap<OnPath> navigation) {
        this.definitions = definitions;
        this.navigation = navigation;
    }

    /**
     * Reads every version of every stated definition and of every stated navigation semantic of
     * the open store, in parallel ({@link PatternSlices}).
     *
     * @param statedAxiomsPatternNid   the pattern of the stated definitions
     * @param statedNavigationPatternNid the pattern of the stated navigation
     * @return the index
     */
    static MomentIndex read(long statedAxiomsPatternNid, long statedNavigationPatternNid) {
        return new MomentIndex(byPath(statedAxiomsPatternNid, SemanticEntity::nid),
                byPath(statedNavigationPatternNid, SemanticEntity::referencedComponentNid));
    }

    /**
     * The versions of a pattern by path and time, each named by what {@code key} gives of its
     * semantic. The STAMPs are gathered first and each is read once: a release writes hundreds of
     * thousands of versions under one.
     */
    private static ImmutableLongObjectMap<OnPath> byPath(long patternNid, ToLongFunction<SemanticEntity<?>> key) {
        List<MutableLongObjectMap<MutableLongList>> parts = PatternSlices.readChronologies(patternNid,
                LongObjectMaps.mutable::<MutableLongList>empty, (byStamp, semantic) -> {
                    long nid = key.applyAsLong(semantic);
                    for (SemanticEntityVersion version : semantic.versions()) {
                        byStamp.getIfAbsentPut(version.stampNid(), LongLists.mutable::empty).add(nid);
                    }
                });
        MutableLongObjectMap<MutableLongObjectMap<MutableLongSet>> byPathAndTime = LongObjectMaps.mutable.empty();
        MutableLongObjectMap<long[]> positions = LongObjectMaps.mutable.empty();
        for (MutableLongObjectMap<MutableLongList> byStamp : parts) {
            byStamp.forEachKeyValue((stampNid, nids) -> {
                long[] position = positions.getIfAbsentPut(stampNid, () -> {
                    StampEntity<?> stamp = Entity.getStamp(stampNid);
                    return new long[]{stamp.pathNid(), stamp.time()};
                });
                long time = position[1];
                // Neither a version not yet committed nor a canceled one is read at any moment.
                if (time != Long.MAX_VALUE && time != Long.MIN_VALUE) {
                    byPathAndTime.getIfAbsentPut(position[0], LongObjectMaps.mutable::empty)
                            .getIfAbsentPut(time, LongSets.mutable::empty).addAll(nids);
                }
            });
        }
        MutableLongObjectMap<OnPath> frozen = LongObjectMaps.mutable.empty();
        byPathAndTime.forEachKeyValue((pathNid, byTime) -> {
            long[] times = byTime.keySet().toSortedArray();
            long[][] nids = new long[times.length][];
            for (int at = 0; at < times.length; at++) {
                nids[at] = byTime.get(times[at]).toSortedArray();
            }
            frozen.put(pathNid, new OnPath(times, nids));
        });
        return frozen.toImmutable();
    }

    /**
     * The times at which a stated definition has a version, for each path that has one.
     *
     * @return the times by path
     */
    MutableLongObjectMap<LongSet> definitionTimesByPath() {
        MutableLongObjectMap<LongSet> times = LongObjectMaps.mutable.empty();
        definitions.forEachKeyValue((pathNid, onPath) -> times.put(pathNid, LongSets.immutable.of(onPath.times())));
        return times;
    }

    /**
     * The stated definitions with a version on the path at a time after one, up to and including
     * another: those a view moved along the path between the two times can read differently.
     *
     * @param pathNid the path
     * @param after   the earlier time, not included
     * @param upTo    the later time, included
     * @return the semantic nids, sorted
     */
    long[] definitionsBetween(long pathNid, long after, long upTo) {
        OnPath onPath = definitions.get(pathNid);
        return onPath == null ? new long[0] : onPath.between(after, upTo);
    }

    /**
     * The concepts whose stated navigation has a version the store held before the moments, on the
     * path at a time after one, up to and including another.
     *
     * @param pathNid the path
     * @param after   the earlier time, not included
     * @param upTo    the later time, included
     * @return the concept nids, sorted
     */
    long[] navigationBetween(long pathNid, long after, long upTo) {
        OnPath onPath = navigation.get(pathNid);
        return onPath == null ? new long[0] : onPath.between(after, upTo);
    }

    /** How many versions the index holds, for the build's log. */
    long versions() {
        long[] count = {0};
        for (ImmutableLongObjectMap<OnPath> pattern : List.of(definitions, navigation)) {
            pattern.forEach(onPath -> count[0] += Arrays.stream(onPath.nids()).mapToLong(nids -> nids.length).sum());
        }
        return count[0];
    }
}
