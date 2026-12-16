package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.util.thread.StructuredScopes;
import dev.ikm.tinkar.coordinate.stamp.calculator.StampCalculator;
import dev.ikm.tinkar.entity.EntityHandle;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.SemanticEntity;
import dev.ikm.tinkar.entity.SemanticEntityVersion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.StructuredTaskScope;
import java.util.function.BiConsumer;
import java.util.function.ObjLongConsumer;
import java.util.function.Supplier;

/**
 * Reads a list of semantics, or works through a list of nids, in parallel, on the subtasks of one
 * structured scope (IKE-Network/ike-issues#1478, KEC 2026-12-15).
 *
 * <p>The list is split into slices, about four for each processor so that uneven slices even out.
 * Each slice is worked on its own subtask, in the list's order, into a part of its own that no
 * other thread touches; the caller merges the parts once every subtask has finished. A failure in
 * any slice cancels the others and is thrown from the call, with the slice's exception as its
 * cause, so a call never returns with a slice missing. The subtasks see the scoped values of the
 * calling thread.
 *
 * <p>A version read is the one {@link StampCalculator#forEachSemanticVersionOfPattern(long,
 * java.util.function.BiConsumer)} gives, under the same contract: the store's semantics of the
 * pattern, read at the view's position, defaults and templates excluded.
 */
final class PatternSlices {

    /** The fewest items a slice is given, so a small list is not split into many tiny tasks. */
    static final int FEWEST_PER_SLICE = 1_024;

    /**
     * The work on one slice of a list.
     *
     * @param <P> the type of a slice's part
     */
    @FunctionalInterface
    interface Slice<P> {

        /**
         * Works on the items at the indices {@code from} (inclusive) to {@code to} (exclusive).
         *
         * @param part the slice's part, touched by this thread only
         * @param from the index of the first item
         * @param to   the index after the last item
         */
        void work(P part, int from, int to);
    }

    private PatternSlices() {
    }

    /**
     * Reads the latest version of every semantic of the pattern under the calculator's view, slice
     * by slice in parallel.
     *
     * @param calculator the view's calculator
     * @param patternNid the pattern
     * @param newPart    makes the empty part of one slice
     * @param reader     puts a version into its slice's part; called on one thread for each part
     * @param <P>        the type of a part
     * @return the parts, one for each slice, in the order of the store's list of the semantics
     * @throws dev.ikm.tinkar.common.util.thread.SubtaskFailedException if the work on any slice fails
     */
    static <P> List<P> read(StampCalculator calculator, long patternNid, Supplier<P> newPart,
                            BiConsumer<P, SemanticEntityVersion> reader) {
        long[] nids = EntityService.get().semanticNidsOfPattern(patternNid);
        return read(calculator, patternNid, nids, perSlice(nids.length), newPart, reader);
    }

    /**
     * As {@link #read(StampCalculator, long, Supplier, BiConsumer)}, for the semantics of the
     * pattern among the given nids, with the size of a slice given.
     *
     * @param calculator the view's calculator
     * @param patternNid the pattern
     * @param nids       the nids to read; one that is not a semantic of the pattern is passed over
     * @param perSlice   how many nids each slice is given, at least one
     * @param newPart    makes the empty part of one slice
     * @param reader     puts a version into its slice's part; called on one thread for each part
     * @param <P>        the type of a part
     * @return the parts, one for each slice, in the order of the list
     */
    static <P> List<P> read(StampCalculator calculator, long patternNid, long[] nids, int perSlice,
                            Supplier<P> newPart, BiConsumer<P, SemanticEntityVersion> reader) {
        return inSlices(nids.length, perSlice, newPart, (part, from, to) ->
                calculator.forEachSemanticVersionOfPattern(patternNid, nids, from, to,
                        (version, _) -> reader.accept(part, version)));
    }

    /**
     * Reads every semantic of the pattern with all of its versions, slice by slice in parallel.
     *
     * @param patternNid the pattern
     * @param newPart    makes the empty part of one slice
     * @param reader     puts a semantic into its slice's part; called on one thread for each part
     * @param <P>        the type of a part
     * @return the parts, one for each slice, in the order of the store's list of the semantics
     */
    static <P> List<P> readChronologies(long patternNid, Supplier<P> newPart,
                                        BiConsumer<P, SemanticEntity<?>> reader) {
        long[] nids = EntityService.get().semanticNidsOfPattern(patternNid);
        return inSlices(nids.length, perSlice(nids.length), newPart, (part, from, to) -> {
            for (int index = from; index < to; index++) {
                if (EntityHandle.get(nids[index]).entity().orElse(null) instanceof SemanticEntity<?> semantic
                        && semantic.patternNid() == patternNid) {
                    reader.accept(part, semantic);
                }
            }
        });
    }

    /**
     * Gives every nid of a list to the worker, slice by slice in parallel.
     *
     * @param nids    the nids
     * @param newPart makes the empty part of one slice
     * @param worker  works on one nid into its slice's part; called on one thread for each part
     * @param <P>     the type of a part
     * @return the parts, one for each slice, in the order of the list
     */
    static <P> List<P> each(long[] nids, Supplier<P> newPart, ObjLongConsumer<P> worker) {
        return inSlices(nids.length, perSlice(nids.length), newPart, (part, from, to) -> {
            for (int index = from; index < to; index++) {
                worker.accept(part, nids[index]);
            }
        });
    }

    /**
     * Works on a list of the given size slice by slice, each slice on a subtask of one structured
     * scope.
     *
     * @param size     the size of the list
     * @param perSlice how many items each slice is given, at least one
     * @param newPart  makes the empty part of one slice
     * @param slice    the work on one slice
     * @param <P>      the type of a part
     * @return the parts, one for each slice, in the order of the list; none for an empty list
     * @throws dev.ikm.tinkar.common.util.thread.SubtaskFailedException if the work on any slice fails
     */
    static <P> List<P> inSlices(int size, int perSlice, Supplier<P> newPart, Slice<P> slice) {
        if (perSlice < 1) {
            throw new IllegalArgumentException("A slice has at least one item, not " + perSlice);
        }
        if (size == 0) {
            return List.of();
        }
        List<StructuredTaskScope.Subtask<P>> slices = new ArrayList<>();
        try (var scope = StructuredScopes.<P>open()) {
            for (int start = 0; start < size; start += perSlice) {
                int from = start;
                int to = Math.min(size, start + perSlice);
                slices.add(scope.fork(() -> {
                    P part = newPart.get();
                    slice.work(part, from, to);
                    return part;
                }));
            }
            scope.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted working through a list in parallel", interrupted);
        }
        List<P> parts = new ArrayList<>(slices.size());
        for (StructuredTaskScope.Subtask<P> done : slices) {
            parts.add(done.get());
        }
        return parts;
    }

    /** How many items each slice is given: about four slices for each processor. */
    static int perSlice(int total) {
        int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
        int slices = processors * 4;
        return Math.max(1, Math.min(total, Math.max(FEWEST_PER_SLICE, (total + slices - 1) / slices)));
    }
}
