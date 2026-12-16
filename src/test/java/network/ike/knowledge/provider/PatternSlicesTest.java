package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.service.CachingService;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.util.thread.SubtaskFailedException;
import dev.ikm.tinkar.coordinate.Coordinates;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.load.LoadEntitiesFromProtobufFile;
import dev.ikm.tinkar.terms.KernelPattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The parallel read of a pattern's semantics (IKE-Network/ike-issues#1478): slice by slice on the
 * subtasks of one structured scope, it gives the versions the sequential iteration gives, in the
 * same order, and a failure in any slice is thrown from the read. The store is the unreasoned
 * IKE starter set.
 */
class PatternSlicesTest {

    private static ViewCalculator calculator;

    @BeforeAll
    static void loadStarterSet() {
        CachingService.clearAll();
        PrimitiveData.selectControllerByName("Load Memory-Only 64-bit Store");
        PrimitiveData.start();
        new LoadEntitiesFromProtobufFile(
                Path.of("target", "data", "ike-starter-set-unreasoned-pb.zip").toFile()).compute();
        calculator = ViewCalculatorWithCache.getCalculator(Coordinates.View.DefaultView());
    }

    @AfterAll
    static void stop() {
        PrimitiveData.stop();
    }

    /** A version as read: its semantic and its STAMP. */
    private record Read(long semanticNid, long stampNid) {
    }

    private static List<Read> sequential(long patternNid) {
        List<Read> read = new ArrayList<>();
        calculator.forEachSemanticVersionOfPattern(patternNid,
                (version, _) -> read.add(new Read(version.nid(), version.stampNid())));
        return read;
    }

    private static List<Read> inSlices(long patternNid, int perSlice) {
        long[] nids = EntityService.get().semanticNidsOfPattern(patternNid);
        List<Read> read = new ArrayList<>();
        PatternSlices.<List<Read>>read(calculator, patternNid, nids, perSlice, ArrayList::new,
                        (slice, version) -> slice.add(new Read(version.nid(), version.stampNid())))
                .forEach(read::addAll);
        return read;
    }

    @Test
    @DisplayName("Read in slices of seven, the stated definitions are the ones the sequential iteration reads, in its order")
    void statedDefinitionsAsSequential() {
        long pattern = KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid();
        List<Read> expected = sequential(pattern);
        assertTrue(expected.size() > 100, "the starter set has stated definitions: " + expected.size());
        assertEquals(expected, inSlices(pattern, 7));
        assertEquals(expected, inSlices(pattern, expected.size() * 2));
    }

    @Test
    @DisplayName("Read in slices, a pattern's descriptions are the ones the sequential iteration reads")
    void descriptionsAsSequential() {
        long pattern = KernelPattern.DESCRIPTION_PATTERN.nid();
        assertEquals(sequential(pattern), inSlices(pattern, 13));
    }

    @Test
    @DisplayName("A failure in one slice is thrown from the read, with the slice's exception as its cause")
    void failureInASliceIsThrown() {
        long pattern = KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid();
        long[] nids = EntityService.get().semanticNidsOfPattern(pattern);
        long failing = nids[nids.length / 2];
        IllegalStateException cause = new IllegalStateException("a slice fails");
        SubtaskFailedException thrown = assertThrows(SubtaskFailedException.class, () ->
                PatternSlices.<List<Long>>read(calculator, pattern, nids, 5, ArrayList::new, (slice, version) -> {
                    if (version.nid() == failing) {
                        throw cause;
                    }
                    slice.add(version.nid());
                }));
        assertSame(cause, thrown.getCause());
    }

    @Test
    @DisplayName("A slice has at least 1,024 semantics, and a large pattern gets about four slices for each processor")
    void sliceSizes() {
        assertEquals(10, PatternSlices.perSlice(10));
        assertEquals(PatternSlices.FEWEST_PER_SLICE, PatternSlices.perSlice(5_000));
        int processors = Runtime.getRuntime().availableProcessors();
        int total = 6_000_000;
        int slices = (total + PatternSlices.perSlice(total) - 1) / PatternSlices.perSlice(total);
        assertTrue(slices <= processors * 4 && slices >= Math.min(processors * 4, total / PatternSlices.FEWEST_PER_SLICE) - 1,
                slices + " slices for " + processors + " processors");
    }
}
