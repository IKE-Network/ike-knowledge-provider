package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.id.LongIdSet;
import dev.ikm.tinkar.common.id.LongIds;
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
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.PatternEntityVersion;
import dev.ikm.tinkar.entity.SemanticEntity;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.builder.ActiveStamp;
import dev.ikm.tinkar.entity.builder.InactiveStamp;
import dev.ikm.tinkar.entity.builder.Stamp;
import dev.ikm.tinkar.entity.graph.DiTreeEntity;
import dev.ikm.tinkar.entity.graph.adaptor.axiom.LogicalExpressionBuilder;
import dev.ikm.tinkar.entity.load.LoadEntitiesFromProtobufFile;
import dev.ikm.tinkar.importer.StoreWriter;
import dev.ikm.tinkar.terms.EntityProxy;
import dev.ikm.tinkar.terms.KernelConcept;
import dev.ikm.tinkar.terms.KernelPattern;
import network.ike.knowledge.provider.ReasonerMoments.Granularity;
import network.ike.knowledge.provider.ReasonerMoments.Moment;
import network.ike.knowledge.provider.StatedNavigationDeriver.Definitions;
import network.ike.knowledge.provider.StatedNavigationDeriver.FieldOrder;
import network.ike.knowledge.provider.StatedNavigationDeriver.Kept;
import network.ike.knowledge.provider.StatedNavigationDeriver.Summary;
import org.eclipse.collections.api.factory.Lists;
import org.eclipse.collections.api.factory.primitive.LongSets;
import org.eclipse.collections.api.set.primitive.LongSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stated navigation kept from one moment to the next (IKE-Network/ike-issues#1478, KEC
 * 2026-12-15) writes at every moment what a full derivation there writes: after it, a full
 * derivation at the same view writes nothing, and its maps are those a full read gives.
 *
 * <p>The store is the unreasoned IKE starter set, on the Primordial path, with seven concepts
 * whose stated definitions change on the development path at seven times, and one stated
 * navigation version a source brought, between two of them:
 * <ul>
 * <li>First: P is a kind of the root; A, B and D are kinds of P.</li>
 * <li>Second: C, new, is a kind of P.</li>
 * <li>Between the second and the third: a source's navigation of A names the root as its parent.</li>
 * <li>Third: B becomes a kind of A.</li>
 * <li>Fourth: D gets a second stated definition, a kind of A.</li>
 * <li>Fifth: C's definition is retired.</li>
 * <li>Sixth: A's definition is retired, while B and D still name it.</li>
 * <li>Seventh: D's first definition is retired; its second stands.</li>
 * </ul>
 *
 * <p>The moments are derived with the kept navigation, each followed by a full derivation, and
 * then derived again with a new index and kept navigation over the store the first pass left.
 */
class KeptNavigationTest {

    private static final UUID NAMESPACE = UUID.fromString("6f0c2b8e-41d7-5a39-b6e2-9d4a7c1f3e58");

    private static final long FIRST = Instant.parse("2026-02-01T00:00:00Z").toEpochMilli();
    private static final long SECOND = Instant.parse("2026-02-15T00:00:00Z").toEpochMilli();
    private static final long SOURCE_NAVIGATION = Instant.parse("2026-02-20T00:00:00Z").toEpochMilli();
    private static final long THIRD = Instant.parse("2026-03-01T00:00:00Z").toEpochMilli();
    private static final long FOURTH = Instant.parse("2026-03-15T00:00:00Z").toEpochMilli();
    private static final long FIFTH = Instant.parse("2026-04-01T00:00:00Z").toEpochMilli();
    private static final long SIXTH = Instant.parse("2026-04-15T00:00:00Z").toEpochMilli();
    private static final long SEVENTH = Instant.parse("2026-05-01T00:00:00Z").toEpochMilli();

    private static final PublicId P = id("P");
    private static final PublicId A = id("A");
    private static final PublicId B = id("B");
    private static final PublicId C = id("C");
    private static final PublicId D = id("D");
    private static final PublicId D_SECOND_DEFINITION = id("D's second stated definition");

    /** What one moment of a pass did: the kept derivation, and the full one after it. */
    private record Derived(Moment moment, Summary kept, Summary full, List<String> mapDifferences) {
    }

    private static final List<Derived> firstPass = new ArrayList<>();
    private static final List<Derived> secondPass = new ArrayList<>();
    private static int firstPassKept;
    private static int expectedKept;

    @BeforeAll
    static void loadWriteAndDerive() {
        CachingService.clearAll();
        PrimitiveData.selectControllerByName("Load Memory-Only 64-bit Store");
        PrimitiveData.start();
        new LoadEntitiesFromProtobufFile(
                Path.of("target", "data", "ike-starter-set-unreasoned-pb.zip").toFile()).compute();

        StoreWriter writer = new StoreWriter(Calculators.Stamp.DevelopmentLatest());
        EntityService.get().beginLoadPhase();
        try {
            Stamp first = active(FIRST);
            for (PublicId concept : new PublicId[] {P, A, B, D}) {
                writer.concept(first, concept);
            }
            writer.statedParent(first, P, KernelConcept.ROOT_VERTEX.publicId());
            writer.statedParent(first, A, P);
            writer.statedParent(first, B, P);
            writer.statedParent(first, D, P);

            Stamp second = active(SECOND);
            writer.concept(second, C);
            writer.statedParent(second, C, P);

            writeSourceNavigation(writer, active(SOURCE_NAVIGATION), A, KernelConcept.ROOT_VERTEX.publicId());

            writer.statedParent(active(THIRD), B, A);
            writeSecondDefinition(writer, active(FOURTH), D, A);
            writer.statedParent(inactive(FIFTH), C, P);
            writer.statedParent(inactive(SIXTH), A, P);
            writer.statedParent(inactive(SEVENTH), D, P);
        } finally {
            EntityService.get().endLoadPhase();
        }

        firstPassKept = pass(firstPass);
        pass(secondPass);
        expectedKept = 0;
        long lastPath = 0;
        for (Derived derived : firstPass) {
            if (derived.moment().pathNid() == lastPath) {
                expectedKept++;
            }
            lastPath = derived.moment().pathNid();
        }
    }

    @AfterAll
    static void stop() {
        PrimitiveData.stop();
    }

    /**
     * Derives every moment with a new index and kept navigation, each followed by a full derivation
     * and a comparison of the kept maps with a full read.
     *
     * @return how many moments were derived from the kept maps
     */
    private static int pass(List<Derived> derived) {
        ViewCoordinateRecord latest = Coordinates.View.DefaultView();
        long statedPattern = latest.logicCoordinate().statedAxiomsPatternNid();
        MomentIndex index = MomentIndex.read(statedPattern, KernelPattern.STATED_NAVIGATION_PATTERN.nid());
        Kept kept = new Kept(index);
        for (Moment moment : ReasonerMoments.of(Granularity.ALL, index)) {
            ViewCoordinateRecord view = moment.view(latest);
            if (!ReasonerMoments.classifiable(view)) {
                continue;
            }
            Summary keptSummary = kept.deriveAt(view);
            List<String> differences = mapDifferences(kept, view);
            Summary full = StatedNavigationDeriver.derive(view);
            derived.add(new Derived(moment, keptSummary, full, differences));
        }
        return kept.keptMoments();
    }

    private static List<String> mapDifferences(Kept kept, ViewCoordinateRecord view) {
        ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(view);
        Definitions fresh = Definitions.read(calculator, view.logicCoordinate().statedAxiomsPatternNid());
        List<String> differences = new ArrayList<>();
        fresh.concepts().forEach(concept -> {
            if (!kept.considers(concept)) {
                differences.add(PrimitiveData.text(concept) + " is not considered");
            } else if (!same(fresh.parents(concept), kept.parents(concept))
                    || !same(fresh.children(concept), kept.children(concept))) {
                differences.add(PrimitiveData.text(concept) + " has other parents or children");
            }
        });
        return differences;
    }

    @Test
    @DisplayName("After each moment derived from the kept maps, a full derivation writes nothing, and the maps are a full read's")
    void keptAgreesWithFull() {
        assertTrue(firstPass.size() >= 8, "the starter set's moment and the seven: " + firstPass);
        for (Derived derived : firstPass) {
            assertFalse(derived.full().wroteAnything(), derived.moment() + ": " + derived);
            assertEquals(List.of(), derived.mapDifferences(), derived.moment().toString());
            assertEquals(derived.full().conceptsConsidered(), derived.kept().conceptsConsidered(),
                    derived.moment().toString());
        }
    }

    @Test
    @DisplayName("Every moment after another on its path is derived from the kept maps")
    void momentsAreKept() {
        assertTrue(expectedKept >= 6, "the development path's moments after its first: " + expectedKept);
        assertEquals(expectedKept, firstPassKept);
    }

    @Test
    @DisplayName("The kept derivation writes at the moments where the definitions change the navigation")
    void keptWrites() {
        assertTrue(written(THIRD).wroteAnything(), "B's new parent: " + written(THIRD));
        assertTrue(written(FIFTH).semanticsEmptied() > 0, "C, retired, is emptied: " + written(FIFTH));
        assertTrue(written(SECOND).semanticsCreated() > 0, "C, new, gets navigation: " + written(SECOND));
    }

    @Test
    @DisplayName("A second pass over the store the first left writes nothing at any moment")
    void secondPassWritesNothing() {
        assertEquals(firstPass.size(), secondPass.size());
        for (Derived derived : secondPass) {
            assertFalse(derived.kept().wroteAnything(), derived.moment() + ": " + derived);
            assertFalse(derived.full().wroteAnything(), derived.moment() + ": " + derived);
            assertEquals(List.of(), derived.mapDifferences(), derived.moment().toString());
        }
    }

    @Test
    @DisplayName("A view at each moment reads the navigation the definitions give there")
    void navigationAtEachMoment() {
        long root = nid(KernelConcept.ROOT_VERTEX.publicId());
        assertEquals(LongSets.immutable.of(nid(P)), parents(SECOND, A));
        assertEquals(LongSets.immutable.of(nid(P)), parents(THIRD, A), "the source's navigation is rewritten");
        assertEquals(LongSets.immutable.of(root), parents(SOURCE_NAVIGATION, A),
                "between the moments, the source's navigation is read");
        assertEquals(LongSets.immutable.of(nid(A)), parents(THIRD, B));
        assertFalse(children(THIRD, P).contains(nid(B)), "P loses B as a child");
        assertEquals(LongSets.immutable.of(nid(P), nid(A)), parents(FOURTH, D), "both of D's definitions");
        assertEquals(LongSets.immutable.empty(), parents(FIFTH, C), "C's navigation is emptied");
        assertFalse(children(FIFTH, P).contains(nid(C)));
        assertEquals(LongSets.immutable.empty(), parents(SIXTH, A), "A, retired, names no parent");
        assertEquals(LongSets.immutable.of(nid(B), nid(D)), children(SIXTH, A), "and keeps its children");
        assertEquals(LongSets.immutable.of(nid(A)), parents(SEVENTH, D), "D's second definition stands");
        assertFalse(children(SEVENTH, P).contains(nid(D)));
    }

    private static Summary written(long time) {
        return firstPass.stream().filter(derived -> derived.moment().time() == time
                        && derived.moment().pathNid() == KernelConcept.DEVELOPMENT_PATH.nid())
                .findFirst().orElseThrow().kept();
    }

    private static LongSet parents(long time, PublicId concept) {
        return members(time, concept, false);
    }

    private static LongSet children(long time, PublicId concept) {
        return members(time, concept, true);
    }

    private static LongSet members(long time, PublicId concept, boolean children) {
        ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(at(time));
        long patternNid = KernelPattern.STATED_NAVIGATION_PATTERN.nid();
        FieldOrder order = fieldOrder(calculator);
        SemanticEntity<?> navigation = EntityService.get().semanticsForComponentOfPattern(nid(concept), patternNid)
                .findFirst().orElseThrow();
        Latest<SemanticEntityVersion> latest = calculator.latest(navigation.nid());
        if (latest.isAbsent()) {
            return LongSets.immutable.empty();
        }
        LongIdSet members = (LongIdSet) latest.get().fieldValues()
                .get(children ? order.childrenIndex() : order.parentsIndex());
        return LongSets.immutable.of(members.toArray());
    }

    /** Writes a version of a concept's stated navigation, as a source that carries one would. */
    private static void writeSourceNavigation(StoreWriter writer, Stamp stamp, PublicId concept, PublicId parent) {
        long patternNid = KernelPattern.STATED_NAVIGATION_PATTERN.nid();
        FieldOrder order = fieldOrder(ViewCalculatorWithCache.getCalculator(Coordinates.View.DefaultView()));
        PublicId navigationId = PublicIds.of(UuidT5Generator.singleSemanticUuid(
                PrimitiveData.publicId(patternNid), concept));
        writer.semantic(stamp, navigationId, KernelPattern.STATED_NAVIGATION_PATTERN, nid(concept),
                order.fields(LongIds.set.empty(), LongIds.set.of(nid(parent))));
    }

    /** Writes a second stated definition of a concept, naming one parent, beside its first. */
    private static void writeSecondDefinition(StoreWriter writer, Stamp stamp, PublicId concept, PublicId parent) {
        UUID definitionUuid = D_SECOND_DEFINITION.asUuidArray()[0];
        int[] ordinal = {0};
        LogicalExpressionBuilder builder = new LogicalExpressionBuilder(
                UuidT5Generator.get(definitionUuid, "definition root"),
                () -> UuidT5Generator.get(definitionUuid, "axiom vertex " + ordinal[0]++));
        builder.NecessarySet(builder.And(builder.ConceptAxiom(EntityProxy.Concept.make(nid(parent)))));
        DiTreeEntity tree = (DiTreeEntity) builder.build().sourceGraph();
        writer.semantic(stamp, D_SECOND_DEFINITION, KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN, nid(concept),
                Lists.immutable.of(tree));
    }

    private static FieldOrder fieldOrder(ViewCalculator calculator) {
        Latest<PatternEntityVersion> pattern = calculator.latest(KernelPattern.STATED_NAVIGATION_PATTERN.nid());
        return FieldOrder.of(pattern.get());
    }

    private static ViewCoordinateRecord at(long time) {
        ViewCoordinateRecord base = Coordinates.View.DefaultView();
        return base.withStampCoordinate(base.stampCoordinate()
                .withStampPosition(StampPositionRecord.make(time, KernelConcept.DEVELOPMENT_PATH.nid())));
    }

    private static boolean same(LongIdSet left, LongIdSet right) {
        return LongSets.immutable.of(left.toArray()).equals(LongSets.immutable.of(right.toArray()));
    }

    private static Stamp active(long time) {
        return new ActiveStamp(time, KernelConcept.USER, KernelConcept.SOLOR_OVERLAY_MODULE, KernelConcept.DEVELOPMENT_PATH);
    }

    private static Stamp inactive(long time) {
        return new InactiveStamp(time, KernelConcept.USER, KernelConcept.SOLOR_OVERLAY_MODULE,
                KernelConcept.DEVELOPMENT_PATH);
    }

    private static PublicId id(String name) {
        return PublicIds.of(UuidT5Generator.get(NAMESPACE, name));
    }

    private static long nid(PublicId concept) {
        return EntityService.get().nidForPublicId(concept);
    }
}
