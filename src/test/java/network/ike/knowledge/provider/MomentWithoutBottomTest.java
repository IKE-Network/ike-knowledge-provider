package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.service.CachingService;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.coordinate.Calculators;
import dev.ikm.tinkar.coordinate.Coordinates;
import dev.ikm.tinkar.coordinate.view.ViewCoordinateRecord;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.SemanticEntity;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.builder.InactiveStamp;
import dev.ikm.tinkar.entity.load.LoadEntitiesFromProtobufFile;
import dev.ikm.tinkar.importer.StoreWriter;
import dev.ikm.tinkar.terms.KernelConcept;
import dev.ikm.tinkar.terms.KernelPattern;
import network.ike.knowledge.provider.ChronologyStoreAssembler.MomentsReport;
import network.ike.knowledge.provider.ReasonerMoments.Granularity;
import network.ike.knowledge.provider.ReasonerMoments.Moment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A moment at which the view reads the starter set's patterns and not the Bottom concept's
 * stated definition is passed over. The reasoner names Bottom from the store whenever the store
 * has it, and fails when the concepts it reads under the view do not include it.
 *
 * <p>The pizza knowledge base met this (2026-12-11): the starter data it carries from IKM has
 * the four patterns on the Primordial path before any time, and the starter set's Bottom was
 * then on the development path from 2026; it is on the Primordial path from 2026 now, after
 * IKM's patterns still. Here the store is the starter set, with Bottom's stated definition
 * retired on the development path at a later date: the patterns are read at that date, and
 * Bottom is not.
 */
class MomentWithoutBottomTest {

    private static final String REASONER = "ElkSnomedReasonerService";
    private static final long BOTTOM_RETIRED = Instant.parse("2026-02-01T00:00:00Z").toEpochMilli();

    private static long starterSetTime;
    private static MomentsReport byDay;

    @BeforeAll
    static void loadRetireAndClassify() {
        CachingService.clearAll();
        PrimitiveData.selectControllerByName("Load Memory-Only 64-bit Store");
        PrimitiveData.start();
        new LoadEntitiesFromProtobufFile(
                Path.of("target", "data", "ike-starter-set-unreasoned-pb.zip").toFile()).compute();

        List<SemanticEntity<SemanticEntityVersion>> definitions = EntityService.get().semanticsForComponentOfPattern(
                KernelConcept.BOTTOM.nid(), KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid()).toList();
        assertEquals(1, definitions.size(), "the starter set gives Bottom one stated definition");
        starterSetTime = definitions.getFirst().versions().getFirst().stamp().time();

        StoreWriter writer = new StoreWriter(Calculators.Stamp.DevelopmentLatest());
        EntityService.get().beginLoadPhase();
        try {
            assertTrue(writer.retire(new InactiveStamp(BOTTOM_RETIRED, KernelConcept.USER,
                    KernelConcept.SOLOR_OVERLAY_MODULE, KernelConcept.DEVELOPMENT_PATH), definitions.getFirst().publicId()));
        } finally {
            EntityService.get().endLoadPhase();
        }

        byDay = ChronologyStoreAssembler.classifyAtMoments(REASONER, Granularity.DAY);
    }

    @AfterAll
    static void stop() {
        PrimitiveData.stop();
    }

    @Test
    @DisplayName("The patterns are read at the moment, so it is Bottom that it is passed over for")
    void patternsAreReadAndBottomIsNot() {
        ViewCoordinateRecord view = at(BOTTOM_RETIRED);
        ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(view);
        for (long pattern : new long[] {view.logicCoordinate().statedAxiomsPatternNid(),
                view.logicCoordinate().inferredAxiomsPatternNid(), KernelPattern.STATED_NAVIGATION_PATTERN.nid(),
                KernelPattern.INFERRED_NAVIGATION_PATTERN.nid()}) {
            assertTrue(calculator.latest(pattern).isPresent(), PrimitiveData.text(pattern));
        }
        assertFalse(ReasonerMoments.classifiable(view), "Bottom's stated definition is retired at this moment");
        assertTrue(ReasonerMoments.classifiable(at(starterSetTime)), "and read at the starter set's own time");
    }

    @Test
    @DisplayName("The moments run without it: one classified, one passed over")
    void theMomentIsPassedOver() {
        assertEquals(2, byDay.moments(), "the starter set's time, and the date Bottom's definition is retired");
        assertEquals(List.of(starterSetTime),
                byDay.classified().stream().map(summary -> summary.moment().time()).toList());
        assertEquals(1, byDay.passedOver());
    }

    private static ViewCoordinateRecord at(long time) {
        return new Moment(KernelConcept.DEVELOPMENT_PATH.nid(), time).view(Coordinates.View.DefaultView());
    }
}
