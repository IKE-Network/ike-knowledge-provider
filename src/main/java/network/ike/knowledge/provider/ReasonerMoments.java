package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.coordinate.PathService;
import dev.ikm.tinkar.coordinate.stamp.StampPositionRecord;
import dev.ikm.tinkar.coordinate.view.ViewCoordinateRecord;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.Entity;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.StampEntity;
import dev.ikm.tinkar.terms.KernelConcept;
import dev.ikm.tinkar.terms.KernelPattern;
import org.eclipse.collections.api.factory.primitive.LongLongMaps;
import org.eclipse.collections.api.factory.primitive.LongObjectMaps;
import org.eclipse.collections.api.factory.primitive.LongSets;
import org.eclipse.collections.api.map.primitive.MutableLongLongMap;
import org.eclipse.collections.api.map.primitive.MutableLongObjectMap;
import org.eclipse.collections.api.set.primitive.LongSet;
import org.eclipse.collections.api.set.primitive.MutableLongSet;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The moments of a knowledge base at which the reasoner is to run: the times at which its
 * stated definitions change, on each path that has them.
 *
 * <p>A view at a past time reads the stated definitions as they were then. It reads the
 * reasoner's results of that time only when the reasoner ran for that time and wrote them on
 * the view's path with that time. A reasoner run once, at Latest, leaves every earlier view
 * with stated definitions and no inferred form, and a query by hierarchy there finds nothing.
 *
 * <p>The moments are read from the store: the STAMP of every version of every stated
 * definition gives a path and a time. They are put in the order a classification has to follow,
 * so each run writes only what differs from the run before it: a path after every path it
 * starts from, and the times of one path from the earliest to the latest.
 */
final class ReasonerMoments {

    private static final long MILLIS_PER_DAY = 86_400_000L;

    /** Which of the moments the reasoner runs at, before it runs at Latest. */
    enum Choice {
        /** None: the reasoner runs once, at Latest. */
        LATEST,
        /** The last change of each day, in UTC, on which a stated definition changes on a path. */
        DAY,
        /** Every time a stated definition changes on a path. */
        ALL;

        /**
         * The choice a build names.
         *
         * @param name the name, in any case, or null or blank for {@link #LATEST}
         * @return the choice
         * @throws IllegalArgumentException if the name is none of the choices
         */
        static Choice named(String name) {
            if (name == null || name.isBlank()) {
                return LATEST;
            }
            try {
                return valueOf(name.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException unknown) {
                throw new IllegalArgumentException("The reasoner's moments are \"latest\", \"day\" or \"all\", not \""
                        + name + "\"", unknown);
            }
        }
    }

    /**
     * A path and a time at which a stated definition changes.
     *
     * @param pathNid the path
     * @param time    the time, epoch milliseconds
     */
    record Moment(long pathNid, long time) {

        /**
         * The view at this moment: the given view, with its position moved to this path and time.
         *
         * @param base the view to move
         * @return the view at the moment
         */
        ViewCoordinateRecord view(ViewCoordinateRecord base) {
            return base.withStampCoordinate(base.stampCoordinate()
                    .withStampPosition(StampPositionRecord.make(time, pathNid)));
        }

        @Override
        public String toString() {
            return Instant.ofEpochMilli(time) + " on " + PrimitiveData.text(pathNid);
        }
    }

    private ReasonerMoments() {
    }

    /**
     * The moments of the open store, in the order to classify them.
     *
     * @param choice                 which moments
     * @param statedAxiomsPatternNid the pattern of the stated definitions
     * @return the moments, none for {@link Choice#LATEST}
     */
    static List<Moment> of(Choice choice, long statedAxiomsPatternNid) {
        if (choice == Choice.LATEST) {
            return List.of();
        }
        // The STAMPs first, each once: a release writes hundreds of thousands of versions under one.
        MutableLongSet stampNids = LongSets.mutable.empty();
        EntityService.get().forEachSemanticOfPattern(statedAxiomsPatternNid, semantic -> {
            for (SemanticEntityVersion version : semantic.versions()) {
                stampNids.add(version.stampNid());
            }
        });
        MutableLongObjectMap<MutableLongSet> timesByPath = LongObjectMaps.mutable.empty();
        stampNids.forEach(stampNid -> {
            StampEntity<?> stamp = Entity.getStamp(stampNid);
            long time = stamp.time();
            // Neither a version not yet committed nor a canceled one is a moment of the knowledge base.
            if (time != Long.MAX_VALUE && time != Long.MIN_VALUE) {
                timesByPath.getIfAbsentPut(stamp.pathNid(), LongSets.mutable::empty).add(time);
            }
        });
        List<Moment> moments = new ArrayList<>();
        for (long pathNid : inOriginOrder(timesByPath.keySet())) {
            long[] times = choice == Choice.DAY
                    ? lastOfEachDay(timesByPath.get(pathNid))
                    : timesByPath.get(pathNid).toSortedArray();
            for (long time : times) {
                moments.add(new Moment(pathNid, time));
            }
        }
        return moments;
    }

    /**
     * Whether the reasoner can run under the view: the view reads the patterns of the stated and
     * the inferred definitions and of their navigation, and the stated definition of the Bottom
     * concept. A view on a path, or at a time, that the starter set's patterns have not reached
     * reads none of them, and the reasoner has nothing to work with there.
     *
     * <p>The patterns alone do not say the starter set is read. A knowledge base built on other
     * starter data can have the four patterns on a path before the starter set's own content, as
     * the pizza knowledge base has them on the Primordial path from IKM's starter data. The
     * reasoner names Bottom from the store whenever the store has it, and fails when the concepts
     * it reads under the view do not include it.
     *
     * @param view the view at a moment
     * @return whether the patterns and Bottom's stated definition can be read
     */
    static boolean classifiable(ViewCoordinateRecord view) {
        ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(view);
        return calculator.latest(view.logicCoordinate().statedAxiomsPatternNid()).isPresent()
                && calculator.latest(view.logicCoordinate().inferredAxiomsPatternNid()).isPresent()
                && calculator.latest(KernelPattern.STATED_NAVIGATION_PATTERN.nid()).isPresent()
                && calculator.latest(KernelPattern.INFERRED_NAVIGATION_PATTERN.nid()).isPresent()
                && readsBottom(view, calculator);
    }

    /**
     * Whether the view reads an active stated definition of the Bottom concept, when the store
     * has the concept: the same test by which the reasoner names it.
     */
    private static boolean readsBottom(ViewCoordinateRecord view, ViewCalculator calculator) {
        if (!PrimitiveData.get().hasPublicId(KernelConcept.BOTTOM.publicId())) {
            return true;
        }
        return EntityService.get().semanticsForComponentOfPattern(KernelConcept.BOTTOM.nid(),
                        view.logicCoordinate().statedAxiomsPatternNid())
                .map(calculator::latest)
                .anyMatch(latest -> latest.isPresent() && latest.get().active());
    }

    /** The latest time of each UTC day, from the earliest day to the latest. */
    static long[] lastOfEachDay(LongSet times) {
        MutableLongLongMap lastByDay = LongLongMaps.mutable.empty();
        times.forEach(time -> {
            long day = Math.floorDiv(time, MILLIS_PER_DAY);
            if (!lastByDay.containsKey(day) || lastByDay.get(day) < time) {
                lastByDay.put(day, time);
            }
        });
        return lastByDay.values().toSortedArray();
    }

    /**
     * The paths with a path after every path it starts from, so the results on an origin are
     * written before a path that reads them is classified. Paths that do not start from one
     * another keep an order that is the same in every store: by their identifiers.
     */
    static List<Long> inOriginOrder(LongSet pathNids) {
        Map<Long, Integer> depths = new HashMap<>();
        List<Long> ordered = new ArrayList<>();
        pathNids.forEach(ordered::add);
        ordered.sort(Comparator.<Long>comparingInt(pathNid -> depth(pathNid, depths, LongSets.mutable.empty()))
                .thenComparing(pathNid -> PrimitiveData.publicId(pathNid).asUuidArray()[0]));
        return ordered;
    }

    /** How many paths lie between this path and one that starts from no other. */
    private static int depth(long pathNid, Map<Long, Integer> depths, MutableLongSet onTheWay) {
        Integer known = depths.get(pathNid);
        if (known != null) {
            return known;
        }
        int depth = 0;
        // A path that is reached again on its own way down is not followed twice.
        if (onTheWay.add(pathNid)) {
            for (StampPositionRecord origin : PathService.get().getPathOrigins(pathNid)) {
                depth = Math.max(depth, 1 + depth(origin.getPathForPositionNid(), depths, onTheWay));
            }
            onTheWay.remove(pathNid);
        }
        depths.put(pathNid, depth);
        return depth;
    }
}
