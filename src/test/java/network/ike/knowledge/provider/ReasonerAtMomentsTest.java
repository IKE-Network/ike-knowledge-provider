package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.id.LongIdSet;
import dev.ikm.tinkar.common.id.PublicId;
import dev.ikm.tinkar.common.id.PublicIds;
import dev.ikm.tinkar.common.service.CachingService;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.util.uuid.UuidT5Generator;
import dev.ikm.tinkar.coordinate.Calculators;
import dev.ikm.tinkar.coordinate.Coordinates;
import dev.ikm.tinkar.coordinate.stamp.StampPositionRecord;
import dev.ikm.tinkar.coordinate.stamp.calculator.Latest;
import dev.ikm.tinkar.coordinate.view.ViewCoordinateRecord;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.SemanticEntity;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.builder.ActiveStamp;
import dev.ikm.tinkar.entity.builder.InactiveStamp;
import dev.ikm.tinkar.entity.builder.Stamp;
import dev.ikm.tinkar.entity.load.LoadEntitiesFromProtobufFile;
import dev.ikm.tinkar.importer.StoreWriter;
import dev.ikm.tinkar.terms.ConceptFacade;
import dev.ikm.tinkar.terms.KernelConcept;
import dev.ikm.tinkar.terms.KernelPattern;
import network.ike.knowledge.provider.ChronologyStoreAssembler.MomentSummary;
import network.ike.knowledge.provider.ChronologyStoreAssembler.MomentsReport;
import network.ike.knowledge.provider.ReasonerMoments.Choice;
import network.ike.knowledge.provider.ReasonerMoments.Moment;
import network.ike.knowledge.spi.ClassificationSummary;
import org.eclipse.collections.api.factory.primitive.LongSets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The assembly runs the stated navigation step and the reasoner at each moment the stated
 * definitions change, in time order, and a view at a moment then reads the results of that
 * moment (KEC, 2026-12-11).
 *
 * <p>The store is the starter set with five concepts whose stated definitions change at five
 * times, two of them on one day, one of them before the starter set's own time, and with one
 * definition on the Primordial path, which the starter set's patterns do not reach.
 *
 * <ul>
 * <li>Before the starter set: E is a kind of the root.</li>
 * <li>First date: P is a kind of the root; A and B are kinds of P.</li>
 * <li>Second date, morning: C, new, is a kind of P.</li>
 * <li>Second date, afternoon: B becomes a kind of A.</li>
 * <li>Third date: C's definition is retired.</li>
 * </ul>
 *
 * <p>The moments are classified by day first, then every one of them, then every one again, and
 * then Latest, all before the first test.
 */
class ReasonerAtMomentsTest {

    private static final String REASONER = "ElkSnomedReasonerService";
    private static final UUID NAMESPACE = UUID.fromString("3e8a5d27-9c41-5e6b-a0f3-7b2d4c6e8a19");

    private static final long BEFORE_STARTER_SET = Instant.parse("2025-06-01T00:00:00Z").toEpochMilli();
    private static final long FIRST = Instant.parse("2026-02-01T00:00:00Z").toEpochMilli();
    private static final long SECOND_MORNING = Instant.parse("2026-03-01T08:00:00Z").toEpochMilli();
    private static final long SECOND_AFTERNOON = Instant.parse("2026-03-01T15:00:00Z").toEpochMilli();
    private static final long THIRD = Instant.parse("2026-04-01T00:00:00Z").toEpochMilli();

    private static final PublicId P = id("P");
    private static final PublicId A = id("A");
    private static final PublicId B = id("B");
    private static final PublicId C = id("C");
    private static final PublicId E = id("E");
    private static final PublicId ON_PRIMORDIAL = id("On the Primordial path");

    private static List<Moment> everyMoment;
    private static List<Moment> lastOfEachDay;
    private static MomentsReport byDay;
    private static MomentsReport everyOne;
    private static MomentsReport everyOneAgain;
    private static StatedNavigationDeriver.Summary navigationAtLatest;
    private static ClassificationSummary latest;

    @BeforeAll
    static void loadWriteAndClassify() {
        CachingService.clearAll();
        PrimitiveData.selectControllerByName("Load Memory-Only 64-bit Store");
        PrimitiveData.start();
        new LoadEntitiesFromProtobufFile(
                Path.of("target", "data", "ike-starter-set-unreasoned-pb.zip").toFile()).compute();

        StoreWriter writer = new StoreWriter(Calculators.Stamp.DevelopmentLatest());
        EntityService.get().beginLoadPhase();
        try {
            Stamp early = active(BEFORE_STARTER_SET, KernelConcept.DEVELOPMENT_PATH);
            writer.concept(early, E);
            writer.statedParent(early, E, KernelConcept.ROOT_VERTEX.publicId());

            Stamp first = active(FIRST, KernelConcept.DEVELOPMENT_PATH);
            for (PublicId concept : new PublicId[] {P, A, B}) {
                writer.concept(first, concept);
            }
            writer.statedParent(first, P, KernelConcept.ROOT_VERTEX.publicId());
            writer.statedParent(first, A, P);
            writer.statedParent(first, B, P);

            Stamp morning = active(SECOND_MORNING, KernelConcept.DEVELOPMENT_PATH);
            writer.concept(morning, C);
            writer.statedParent(morning, C, P);
            writer.statedParent(active(SECOND_AFTERNOON, KernelConcept.DEVELOPMENT_PATH), B, A);

            writer.statedParent(new InactiveStamp(THIRD, KernelConcept.USER, KernelConcept.SOLOR_OVERLAY_MODULE,
                    KernelConcept.DEVELOPMENT_PATH), C, P);

            Stamp primordial = active(FIRST, KernelConcept.PRIMORDIAL_PATH);
            writer.concept(primordial, ON_PRIMORDIAL);
            writer.statedParent(primordial, ON_PRIMORDIAL, KernelConcept.ROOT_VERTEX.publicId());
        } finally {
            EntityService.get().endLoadPhase();
        }

        long statedPattern = KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid();
        everyMoment = ReasonerMoments.of(Choice.ALL, statedPattern);
        lastOfEachDay = ReasonerMoments.of(Choice.DAY, statedPattern);

        byDay = ChronologyStoreAssembler.classifyAtMoments(REASONER, Choice.DAY);
        everyOne = ChronologyStoreAssembler.classifyAtMoments(REASONER, Choice.ALL);
        everyOneAgain = ChronologyStoreAssembler.classifyAtMoments(REASONER, Choice.ALL);
        navigationAtLatest = StatedNavigationDeriver.derive(Coordinates.View.DefaultView());
        latest = ChronologyStoreAssembler.classify(REASONER, Calculators.View.Default(), Optional.empty());
    }

    @AfterAll
    static void stop() {
        PrimitiveData.stop();
    }

    @Test
    @DisplayName("The moments are the times the stated definitions change, by path, earliest first")
    void momentsAreTheTimesOfChange() {
        List<Long> development = timesOn(everyMoment, KernelConcept.DEVELOPMENT_PATH);
        assertTrue(development.containsAll(List.of(BEFORE_STARTER_SET, FIRST, SECOND_MORNING, SECOND_AFTERNOON, THIRD)),
                "every time a definition changes: " + everyMoment);
        assertEquals(development.stream().sorted().toList(), development, "earliest first");
        assertEquals(BEFORE_STARTER_SET, development.getFirst());
        assertEquals(THIRD, development.getLast());
        assertEquals(List.of(FIRST), timesOn(everyMoment, KernelConcept.PRIMORDIAL_PATH));
    }

    @Test
    @DisplayName("By day, a day with two changes is one moment, its last")
    void byDayADayIsOneMoment() {
        List<Long> development = timesOn(lastOfEachDay, KernelConcept.DEVELOPMENT_PATH);
        assertTrue(development.contains(SECOND_AFTERNOON));
        assertFalse(development.contains(SECOND_MORNING), "the morning's change is read at the afternoon's moment");
        assertEquals(timesOn(everyMoment, KernelConcept.DEVELOPMENT_PATH).size() - 1, development.size());
        assertEquals(List.of(), ReasonerMoments.of(Choice.LATEST, KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid()));
    }

    @Test
    @DisplayName("A path comes after every path it starts from")
    void pathsInOriginOrder() {
        List<Long> ordered = ReasonerMoments.inOriginOrder(LongSets.immutable.of(
                KernelConcept.MASTER_PATH.nid(), KernelConcept.DEVELOPMENT_PATH.nid(),
                KernelConcept.PRIMORDIAL_PATH.nid(), KernelConcept.SANDBOX_PATH.nid()));
        assertEquals(List.of(KernelConcept.PRIMORDIAL_PATH.nid(), KernelConcept.SANDBOX_PATH.nid(),
                KernelConcept.DEVELOPMENT_PATH.nid(), KernelConcept.MASTER_PATH.nid()), ordered);
        assertEquals(KernelConcept.PRIMORDIAL_PATH.nid(), everyMoment.getFirst().pathNid(),
                "the Primordial path's moment before the development path's");
    }

    @Test
    @DisplayName("A moment the starter set's patterns have not reached is passed over")
    void momentsWithoutTheStarterSetArePassedOver() {
        for (MomentsReport run : List.of(byDay, everyOne)) {
            assertTrue(run.classified().stream().noneMatch(summary -> summary.moment().time() == BEFORE_STARTER_SET),
                    "the moment before the starter set's time");
            assertTrue(run.classified().stream().noneMatch(summary ->
                    summary.moment().pathNid() == KernelConcept.PRIMORDIAL_PATH.nid()), "the Primordial path");
        }
        assertFalse(ReasonerMoments.classifiable(new Moment(KernelConcept.DEVELOPMENT_PATH.nid(), BEFORE_STARTER_SET)
                .view(Coordinates.View.DefaultView())));
        assertTrue(ReasonerMoments.classifiable(new Moment(KernelConcept.DEVELOPMENT_PATH.nid(), FIRST)
                .view(Coordinates.View.DefaultView())));
    }

    @Test
    @DisplayName("A view at a moment reads the stated and the inferred hierarchy of that moment")
    void viewAtAMomentReadsThatMoment() {
        for (long pattern : new long[] {KernelPattern.STATED_NAVIGATION_PATTERN.nid(),
                KernelPattern.INFERRED_NAVIGATION_PATTERN.nid()}) {
            String which = PrimitiveData.text(pattern);
            assertEquals(Set.of(nid(P)), parents(FIRST, B, pattern), which + ", first date");
            assertEquals(Set.of(nid(A), nid(B)), children(FIRST, P, pattern), which + ", first date");
            assertEquals(Set.of(nid(P)), parents(SECOND_MORNING, B, pattern), which + ", second date, morning");
            assertEquals(Set.of(nid(A), nid(B), nid(C)), children(SECOND_MORNING, P, pattern), which);
            assertEquals(Set.of(nid(A)), parents(SECOND_AFTERNOON, B, pattern), which + ", second date, afternoon");
            assertEquals(Set.of(nid(A), nid(C)), children(SECOND_AFTERNOON, P, pattern), which);
            assertEquals(Set.of(), parents(THIRD, C, pattern), which + ", third date: C's definition is retired");
            assertEquals(Set.of(nid(A)), children(THIRD, P, pattern), which);
            // What was written before the starter set's time is read from the first moment after it.
            assertEquals(Set.of(KernelConcept.ROOT_VERTEX.nid()), parents(FIRST, E, pattern), which);
        }
    }

    @Test
    @DisplayName("What is derived at a moment has that moment's path and time")
    void derivedContentHasTheMomentsPathAndTime() {
        for (long pattern : new long[] {KernelPattern.STATED_NAVIGATION_PATTERN.nid(),
                KernelPattern.INFERRED_NAVIGATION_PATTERN.nid()}) {
            SemanticEntityVersion version = navigation(SECOND_AFTERNOON, B, pattern).orElseThrow();
            assertEquals(SECOND_AFTERNOON, version.stamp().time(), PrimitiveData.text(pattern));
            assertEquals(KernelConcept.DEVELOPMENT_PATH.nid(), version.stamp().pathNid());
            assertEquals(Coordinates.View.DefaultView().logicCoordinate().classifierNid(), version.stamp().authorNid());
        }
        SemanticEntityVersion retired = latest(THIRD, C, KernelPattern.EL_PLUS_PLUS_INFERRED_AXIOMS_PATTERN.nid())
                .orElseThrow();
        assertFalse(retired.active(), "C's inferred definition is retired at the third date");
        assertEquals(THIRD, retired.stamp().time());
        assertTrue(latest(SECOND_AFTERNOON, C, KernelPattern.EL_PLUS_PLUS_INFERRED_AXIOMS_PATTERN.nid())
                .orElseThrow().active(), "and active before it");
    }

    @Test
    @DisplayName("Every moment after the last of each day writes only at the moment the days left out")
    void everyMomentAfterByDayWritesOnlyTheNewMoment() {
        assertTrue(byDay.classified().stream().allMatch(MomentSummary::wroteAnything),
                "each day's moment wrote its results");
        for (MomentSummary summary : everyOne.classified()) {
            assertEquals(summary.moment().time() == SECOND_MORNING, summary.wroteAnything(),
                    "written at " + summary.moment());
        }
        assertEquals(byDay.classified().size() + 1, everyOne.classified().size());
    }

    @Test
    @DisplayName("A second run of the moments, and Latest after them, write nothing")
    void secondRunAndLatestWriteNothing() {
        assertEquals(everyOne.classified().size(), everyOneAgain.classified().size());
        for (MomentSummary summary : everyOneAgain.classified()) {
            assertFalse(summary.wroteAnything(), "written again at " + summary.moment());
        }
        assertFalse(navigationAtLatest.wroteAnything(), "the stated navigation at Latest is the last moment's");
        assertEquals(0, latest.inferredChanges(), "the inferred definitions at Latest are the last moment's");
        assertEquals(0, latest.navigationChanges(), "the inferred navigation at Latest is the last moment's");
    }

    @Test
    @DisplayName("The report counts the moments classified and passed over, and says from when")
    void reportCountsTheMoments() {
        assertEquals(Choice.DAY, byDay.choice());
        assertEquals(lastOfEachDay.size(), byDay.moments(), "every moment the choice gives is counted");
        assertEquals(everyMoment.size(), everyOne.moments());
        // Passed over: the moment before the starter set's time, and the Primordial path's.
        assertEquals(2, byDay.passedOver());
        assertEquals(2, everyOne.passedOver());
        assertEquals(lastOfEachDay.size() - 2, byDay.classified().size());

        // The earliest moment a view can be classified at is the starter set's own time.
        long earliest = timesOn(lastOfEachDay, KernelConcept.DEVELOPMENT_PATH).stream()
                .filter(time -> time > BEFORE_STARTER_SET).findFirst().orElseThrow();
        assertTrue(earliest < FIRST, "the starter set's own stated definitions give a moment");
        assertEquals(Optional.of(Instant.ofEpochMilli(earliest)), byDay.from());

        assertTrue(byDay.inferredChanges() > 0, "the moments wrote inferred definitions");
        assertEquals(0, everyOneAgain.inferredChanges(), "a second run writes none");
        assertEquals(0, everyOneAgain.navigationChanges());
    }

    @Test
    @DisplayName("The store's manifest gets the choice, the two counts and the earliest moment")
    void reportGoesIntoTheManifestAttributes() {
        Map<String, String> attributes = new LinkedHashMap<>();
        byDay.describe(attributes);
        assertEquals(Map.of(
                ChronologyStoreAssembler.REASONER_MOMENTS, "day",
                ChronologyStoreAssembler.REASONER_MOMENTS_CLASSIFIED, Integer.toString(byDay.classified().size()),
                ChronologyStoreAssembler.REASONER_MOMENTS_PASSED_OVER, "2",
                ChronologyStoreAssembler.REASONER_MOMENTS_FROM, byDay.from().orElseThrow().toString()), attributes);

        // Latest only: the build as it was. No moment, so no earliest one.
        MomentsReport latestOnly = ChronologyStoreAssembler.classifyAtMoments(REASONER, Choice.LATEST);
        assertEquals(0, latestOnly.moments());
        assertEquals(Optional.empty(), latestOnly.from());
        Map<String, String> latestAttributes = new LinkedHashMap<>();
        latestOnly.describe(latestAttributes);
        assertEquals(Map.of(
                ChronologyStoreAssembler.REASONER_MOMENTS, "latest",
                ChronologyStoreAssembler.REASONER_MOMENTS_CLASSIFIED, "0",
                ChronologyStoreAssembler.REASONER_MOMENTS_PASSED_OVER, "0"), latestAttributes);
    }

    @Test
    @DisplayName("The build's log gets one line of the report, and the provider's logging prints its logger")
    void reportIsALineOfTheBuildsLog() throws IOException {
        String line = byDay.line();
        assertTrue(line.startsWith("Reasoner ran at " + byDay.classified().size() + " of " + byDay.moments()
                + " moments (day), from " + byDay.from().orElseThrow() + "; 2 passed over"), line);
        assertTrue(line.contains(byDay.inferredChanges() + " inferred definitions"), line);

        // The seam prints what the provider's own logging configuration lets through: warnings and
        // errors, and this one logger from INFO.
        try (InputStream configuration = ChronologyStoreAssembler.class.getResourceAsStream("/log4j2.xml")) {
            String text = new String(configuration.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(text.contains("<Logger name=\"" + ChronologyStoreAssembler.MOMENTS_LOGGER + "\" level=\"info\"/>"),
                    "log4j2.xml prints " + ChronologyStoreAssembler.MOMENTS_LOGGER + " from INFO");
            assertTrue(text.contains("<Root level=\"warn\">"), "and everything else from WARN");
        }
    }

    @Test
    @DisplayName("The build names the moments as latest, day or all")
    void choiceByName() {
        assertEquals(Choice.LATEST, Choice.named(null));
        assertEquals(Choice.LATEST, Choice.named(" "));
        assertEquals(Choice.DAY, Choice.named("Day"));
        assertEquals(Choice.ALL, Choice.named("all"));
        assertThrows(IllegalArgumentException.class, () -> Choice.named("weekly"));
    }

    private static List<Long> timesOn(List<Moment> moments, ConceptFacade path) {
        return moments.stream().filter(moment -> moment.pathNid() == path.nid()).map(Moment::time).toList();
    }

    private static Set<Long> parents(long time, PublicId concept, long patternNid) {
        return members(time, concept, patternNid, 1);
    }

    private static Set<Long> children(long time, PublicId concept, long patternNid) {
        return members(time, concept, patternNid, 0);
    }

    private static Set<Long> members(long time, PublicId concept, long patternNid, int field) {
        SemanticEntityVersion version = navigation(time, concept, patternNid).orElseThrow(() -> new AssertionError(
                "no " + PrimitiveData.text(patternNid) + " read for " + PrimitiveData.text(nid(concept))
                        + " at " + Instant.ofEpochMilli(time)));
        Set<Long> members = new HashSet<>();
        for (long nid : ((LongIdSet) version.fieldValues().get(field)).toArray()) {
            members.add(nid);
        }
        return members;
    }

    private static Optional<SemanticEntityVersion> navigation(long time, PublicId concept, long patternNid) {
        return latest(time, concept, patternNid);
    }

    /** The version a view on the development path at the time reads of the concept's one semantic of the pattern. */
    private static Optional<SemanticEntityVersion> latest(long time, PublicId concept, long patternNid) {
        List<SemanticEntity<SemanticEntityVersion>> semantics =
                EntityService.get().semanticsForComponentOfPattern(nid(concept), patternNid).toList();
        if (semantics.isEmpty()) {
            return Optional.empty();
        }
        assertEquals(1, semantics.size(), "one semantic of the pattern for the concept");
        ViewCoordinateRecord base = Coordinates.View.DefaultView();
        ViewCoordinateRecord view = base.withStampCoordinate(base.stampCoordinate()
                .withStampPosition(StampPositionRecord.make(time, KernelConcept.DEVELOPMENT_PATH.nid())));
        Latest<SemanticEntityVersion> latest = ViewCalculatorWithCache.getCalculator(view).latest(semantics.getFirst());
        return latest.isPresent() ? Optional.of(latest.get()) : Optional.empty();
    }

    private static Stamp active(long time, ConceptFacade path) {
        return new ActiveStamp(time, KernelConcept.USER, KernelConcept.SOLOR_OVERLAY_MODULE, path);
    }

    private static PublicId id(String name) {
        return PublicIds.of(UuidT5Generator.get(NAMESPACE, name));
    }

    private static long nid(PublicId concept) {
        return EntityService.get().nidForPublicId(concept);
    }
}
