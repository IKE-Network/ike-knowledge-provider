package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.util.time.DateTimeUtil;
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

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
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
 *
 * <p>How many of those times are moments is the build's choice, its {@link Granularity}: every
 * time, or the last one of each hour, day, week, month, year or other length of time.
 */
final class ReasonerMoments {

    private static final long MILLIS_PER_HOUR = 3_600_000L;
    private static final long MILLIS_PER_DAY = 86_400_000L;

    /**
     * How fine the moments are that the reasoner runs at, before it runs at Latest (KEC,
     * 2026-12-12: the reasoner is configurable as to granularity, every time value, hourly,
     * daily, or other).
     *
     * <p>Time is cut into periods, and the reasoner runs once for a period: at the last time in
     * it at which a stated definition changes on a path. A moment is so always a time the
     * knowledge base has, never the end of a clock period, and a period with no change gives no
     * moment. A view at that moment or after it reads the results of the period. A view at an
     * earlier time in the period, after one of its changes, reads the stated definitions of its
     * own time with the results of the period before.
     *
     * <p>Periods are counted in UTC. An hour, a day and any other length of time are counted
     * from the epoch, so a length of seven days starts on a Thursday; a week is the calendar's,
     * from Monday, and a month and a year are the calendar's too.
     *
     * @param unit   the kind of period
     * @param millis the length of a period of {@link Unit#LENGTH}, in milliseconds; zero for
     *               every other kind
     */
    record Granularity(Unit unit, long millis) {

        /** The kinds of period. */
        enum Unit {
            /** No period: the reasoner runs once, at Latest. */
            LATEST,
            /** No period: every time a stated definition changes on a path is a moment. */
            ALL,
            /** A fixed length of time, counted from the epoch. */
            LENGTH,
            /** A calendar week, from Monday. */
            WEEK,
            /** A calendar month. */
            MONTH,
            /** A calendar year. */
            YEAR
        }

        /** None: the reasoner runs once, at Latest. */
        static final Granularity LATEST = new Granularity(Unit.LATEST, 0);
        /** Every time a stated definition changes on a path. */
        static final Granularity ALL = new Granularity(Unit.ALL, 0);
        /** The last change of each hour in which a stated definition changes on a path. */
        static final Granularity HOUR = new Granularity(Unit.LENGTH, MILLIS_PER_HOUR);
        /** The last change of each day on which a stated definition changes on a path. */
        static final Granularity DAY = new Granularity(Unit.LENGTH, MILLIS_PER_DAY);
        /** The last change of each calendar week in which a stated definition changes on a path. */
        static final Granularity WEEK = new Granularity(Unit.WEEK, 0);
        /** The last change of each calendar month in which a stated definition changes on a path. */
        static final Granularity MONTH = new Granularity(Unit.MONTH, 0);
        /** The last change of each calendar year in which a stated definition changes on a path. */
        static final Granularity YEAR = new Granularity(Unit.YEAR, 0);

        Granularity {
            if (unit == Unit.LENGTH ? millis <= 0 : millis != 0) {
                throw new IllegalArgumentException("A length of time has a positive length, and no other"
                        + " period has one: " + unit + ", " + millis + " ms");
            }
        }

        /**
         * The granularity a build names: {@code latest}, {@code all}, {@code hour}, {@code day},
         * {@code week}, {@code month}, {@code year}, or a length of time as ISO 8601 writes one,
         * such as {@code PT15M}, {@code PT6H} or {@code P7D}.
         *
         * @param name the name, in any case, or null or blank for {@link #LATEST}
         * @return the granularity
         * @throws IllegalArgumentException if the name is none of them
         */
        static Granularity named(String name) {
            if (name == null || name.isBlank()) {
                return LATEST;
            }
            String given = name.strip();
            switch (given.toLowerCase(Locale.ROOT)) {
                case "latest":
                    return LATEST;
                case "all":
                    return ALL;
                case "hour":
                    return HOUR;
                case "day":
                    return DAY;
                case "week":
                    return WEEK;
                case "month":
                    return MONTH;
                case "year":
                    return YEAR;
                default:
                    break;
            }
            try {
                long length = Duration.parse(given).toMillis();
                if (length > 0) {
                    return new Granularity(Unit.LENGTH, length);
                }
            } catch (DateTimeParseException | ArithmeticException notALength) {
                // Named below, with the names a build can give.
            }
            throw new IllegalArgumentException("The reasoner's moments are \"latest\", \"all\", \"hour\", \"day\","
                    + " \"week\", \"month\", \"year\" or a length of time such as \"PT6H\" or \"P7D\", not \""
                    + name + "\"");
        }

        /**
         * The granularity as a build names it, so {@link #named} of it is this granularity. An
         * hour and a day have their names however they were given; another length of time is
         * written as ISO 8601 writes it, in hours, minutes and seconds.
         *
         * @return the name
         */
        String name() {
            if (unit != Unit.LENGTH) {
                return unit.name().toLowerCase(Locale.ROOT);
            }
            if (millis == MILLIS_PER_HOUR) {
                return "hour";
            }
            return millis == MILLIS_PER_DAY ? "day" : Duration.ofMillis(millis).toString();
        }

        /** Whether there is no moment before Latest. */
        boolean latestOnly() {
            return unit == Unit.LATEST;
        }

        /**
         * The moments among the times at which a stated definition changes on one path.
         *
         * @param times the times, epoch milliseconds
         * @return every time for {@link #ALL}, none for {@link #LATEST}, and otherwise the latest
         *         time of each period that has one; from the earliest to the latest
         */
        long[] momentsAmong(LongSet times) {
            if (unit == Unit.LATEST) {
                return new long[0];
            }
            if (unit == Unit.ALL) {
                return times.toSortedArray();
            }
            MutableLongLongMap lastByPeriod = LongLongMaps.mutable.empty();
            times.forEach(time -> {
                long period = period(time);
                if (!lastByPeriod.containsKey(period) || lastByPeriod.get(period) < time) {
                    lastByPeriod.put(period, time);
                }
            });
            return lastByPeriod.values().toSortedArray();
        }

        /** The period a time is in, as a number that is the same for every time of the period. */
        private long period(long time) {
            long day = Math.floorDiv(time, MILLIS_PER_DAY);
            return switch (unit) {
                case LENGTH -> Math.floorDiv(time, millis);
                // 1 January 1970 was a Thursday, three days after the Monday of its week.
                case WEEK -> Math.floorDiv(day + 3, 7);
                case MONTH -> {
                    LocalDate date = LocalDate.ofEpochDay(day);
                    yield date.getYear() * 12L + date.getMonthValue() - 1;
                }
                case YEAR -> LocalDate.ofEpochDay(day).getYear();
                case LATEST, ALL -> time;
            };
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
            return timeName(time) + " on " + PrimitiveData.text(pathNid);
        }
    }

    /**
     * A moment's time as a report writes it. Content a source needs before its own first release,
     * such as LOINC's starter data, is written at the time before all recorded time, and that time
     * has a name where an instant would print a year of minus 292 million.
     *
     * @param time the time, epoch milliseconds
     * @return {@code Pre-inception} for {@link PrimitiveData#PRE_INCEPTION_TIME}, otherwise the
     *         instant as ISO 8601 writes it
     */
    static String timeName(long time) {
        return time == PrimitiveData.PRE_INCEPTION_TIME
                ? DateTimeUtil.PRE_INCEPTION : Instant.ofEpochMilli(time).toString();
    }

    private ReasonerMoments() {
    }

    /**
     * The moments of the open store, in the order to classify them.
     *
     * @param granularity            how fine the moments are
     * @param statedAxiomsPatternNid the pattern of the stated definitions
     * @return the moments, none for {@link Granularity#LATEST}
     */
    static List<Moment> of(Granularity granularity, long statedAxiomsPatternNid) {
        if (granularity.latestOnly()) {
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
            for (long time : granularity.momentsAmong(timesByPath.get(pathNid))) {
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
