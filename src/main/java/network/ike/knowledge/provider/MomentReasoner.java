package network.ike.knowledge.provider;

import dev.ikm.elk.snomed.model.Concept;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.service.TrackingCallable;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.coordinate.stamp.StampPosition;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.graph.DiTreeEntity;
import dev.ikm.tinkar.entity.graph.EntityVertex;
import dev.ikm.tinkar.entity.graph.adaptor.axiom.LogicalAxiomSemantic;
import dev.ikm.tinkar.reasoner.elksnomed.ElkSnomedDataBuilder;
import dev.ikm.tinkar.reasoner.elksnomed.ElkSnomedReasonerService;
import dev.ikm.tinkar.reasoner.service.ClassifierResults;
import dev.ikm.tinkar.terms.KernelPattern;
import network.ike.knowledge.spi.ClassificationSummary;
import org.eclipse.collections.api.factory.primitive.LongObjectMaps;
import org.eclipse.collections.api.factory.primitive.LongSets;
import org.eclipse.collections.api.map.primitive.MutableLongObjectMap;
import org.eclipse.collections.api.set.primitive.LongSet;
import org.eclipse.collections.api.set.primitive.MutableLongSet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The ELK reasoner held from one moment of an assembly to the next (KEC, 2026-12-14;
 * IKE-Network/ike-issues#1478). At each moment it reads which stated definitions differ from
 * what it read at the moment before, and reasons incrementally: only those definitions go to
 * ELK, which classifies what they touch, and the necessary normal form is generated again only
 * for the concepts the change can reach (see {@code NecessaryNormalFormBuilder.update}).
 * It classifies in full instead, as a fresh reasoner would, when the change is one the
 * incremental path cannot take or is not worth taking for:
 * <ul>
 * <li>no model is held yet: the first moment;</li>
 * <li>a stated definition was retired, or is no longer read: the incremental path drops a
 *     retired concept that a definition still names, which the full build keeps with its last
 *     active definition, and keeps it in ELK's ontology as a concept with no definition;</li>
 * <li>a changed definition is a role's, or states a property set: ELK's incremental path does
 *     not take a change to a role;</li>
 * <li>a changed definition states nothing, so the incremental update would refuse it;</li>
 * <li>a changed concept has more than one stated definition: an update replaces all of a
 *     concept's definitions with the one it carries;</li>
 * <li>a changed concept is in ELK's ontology but no longer in the reasoner's data;</li>
 * <li>more than {@link #MOST_CHANGED} of the model's concepts changed at once;</li>
 * <li>and, after the fact, when the reasoner refuses the change, or leaves a concept of its data
 *     outside its ontology.</li>
 * </ul>
 * When no stated definition changed, the model and its necessary normal form stand as they are.
 * However the moment was reasoned, the results are written at the moment's view, only where
 * they differ from what that view already reads. After a moment on the same path, only the
 * concepts whose results can differ are compared: those the change reached, and those with a
 * result the store already held between the two moments, which the view now reads (see
 * {@code ElkSnomedReasonerService.writeInferredResults}).
 *
 * <p>In a trial on solor-nuva-kb's 74 moments, this gave the same parents, equivalents,
 * children and necessary normal form of every concept at every moment as a fresh reasoner at
 * each, and wrote the same counts; the reasoner's time fell from 752 to 531 seconds.
 */
final class MomentReasoner extends ElkSnomedReasonerService {

    /** The share of the model's concepts above which a moment is classified in full. */
    static final double MOST_CHANGED = 0.10;

    /** How a moment was reasoned. */
    enum Way {
        /** Only the stated definitions that changed went to the reasoner. */
        INCREMENTAL,
        /** The reasoner read every stated definition and classified them all. */
        FULL,
        /** No stated definition changed: the model stood, and only the writing ran. */
        UNCHANGED
    }

    /**
     * How a moment was reasoned, and why.
     *
     * @param way how
     * @param why why, in words for the build's log
     */
    record Reasoning(Way way, String why) {

        static Reasoning full(String why) {
            return new Reasoning(Way.FULL, why);
        }

        /** How and why, as the build's log writes it. */
        String describe() {
            return switch (way) {
                case INCREMENTAL -> "incrementally (" + why + ")";
                case FULL -> "in full (" + why + ")";
                case UNCHANGED -> "with nothing changed";
            };
        }
    }

    /** What was read of a stated definition at the moment before. */
    private record Seen(long stampNid, boolean active, long conceptNid) {
    }

    /**
     * The stated definitions whose version read at this moment differs from the one read at
     * the moment before.
     *
     * @param retired      concepts whose definition was retired, or is no longer read
     * @param updated      the active versions of the definitions that changed, by concept
     * @param definitions  how many active stated definitions each changed concept has
     */
    private record Changes(List<Long> retired, List<SemanticEntityVersion> updated, Map<Long, Integer> definitions) {

        int size() {
            return retired.size() + updated.size();
        }
    }

    /**
     * The share of the definitions read at the moment before above which a moment's definitions
     * are all read again, rather than only those with a version since.
     */
    static final double MOST_READ = 0.25;

    private final String service;
    private final TrackingCallable<?> progress;
    private final Optional<MomentIndex> index;
    private final Map<Long, Seen> seen = new ConcurrentHashMap<>();
    private Reasoning last;

    /** Whether {@link #seen} holds what was read at the position below: false until a read finishes. */
    private boolean seenHeld;
    private long seenPathNid;
    private long seenTime;

    /** The time of the view the results were last written at; none before the first write. */
    private OptionalLong lastWriteTime = OptionalLong.empty();

    /**
     * For every time a result semantic the store held when first asked has a version at, the
     * concepts those versions are of; read once, at the second moment. And the times, in order.
     */
    private MutableLongObjectMap<MutableLongSet> resultsAt;
    private long[] resultTimes;

    /**
     * @param service  the reasoner service's name, as the summaries report it
     * @param progress where the reasoner reports its progress
     */
    MomentReasoner(String service, TrackingCallable<?> progress) {
        this(service, progress, Optional.empty());
    }

    /**
     * @param service  the reasoner service's name, as the summaries report it
     * @param progress where the reasoner reports its progress
     * @param index    where the store's stated definitions have versions, read before the first
     *                 moment: with it, a moment after another on the same path reads only the
     *                 definitions with a version on the path since; without it, every moment
     *                 reads them all
     */
    MomentReasoner(String service, TrackingCallable<?> progress, Optional<MomentIndex> index) {
        this.service = service;
        this.progress = progress;
        this.index = index;
    }

    /** How the last moment was reasoned. */
    Reasoning lastReasoning() {
        return last;
    }

    /**
     * Reasons at a moment and writes the results at its view.
     *
     * @param view the view the moment's stated definitions are read under
     * @return what was classified and written
     */
    ClassificationSummary classifyAt(ViewCalculator view) {
        long started = System.currentTimeMillis();
        Changes changes = changesAt(view);
        last = assess(changes);
        switch (last.way()) {
            case UNCHANGED -> moveTo(view);
            case INCREMENTAL -> applyOrClassify(view, changes);
            case FULL -> classifyInFull(view);
        }
        if (last.way() != Way.UNCHANGED) {
            buildNecessaryNormalForm(progress);
        }
        if (last.way() == Way.INCREMENTAL) {
            last = new Reasoning(Way.INCREMENTAL, last.why() + "; "
                    + count(normalFormsGenerated(), "normal form", "normal forms") + " generated again");
        }
        long time = view.viewCoordinateRecord().stampCoordinate().stampPosition().time();
        LongSet writtenElsewhere = last.way() == Way.FULL || lastWriteTime.isEmpty() ? null
                : resultsBetween(lastWriteTime.getAsLong(), time);
        lastWriteTime = OptionalLong.empty();
        ClassifierResults results = writeInferredResults(progress, writtenElsewhere);
        lastWriteTime = OptionalLong.of(time);
        if (last.way() != Way.FULL) {
            last = new Reasoning(last.way(), last.why() + "; results compared for "
                    + count(resultsCompared(), "concept", "concepts"));
        }
        return new ClassificationSummary(service,
                results.getClassificationConceptSet().size(),
                results.getConceptsWithInferredChanges().size(),
                results.getConceptsWithNavigationChanges().size(),
                System.currentTimeMillis() - started);
    }

    private Reasoning assess(Changes changes) {
        if (!isIncrementalReady()) {
            return Reasoning.full("the first moment");
        }
        if (changes.size() == 0) {
            return new Reasoning(Way.UNCHANGED, "no stated definition changed");
        }
        if (!changes.retired().isEmpty()) {
            return Reasoning.full(count(changes.retired().size(), "stated definition", "stated definitions") + " retired");
        }
        int roles = 0;
        int empty = 0;
        int shared = 0;
        int back = 0;
        for (SemanticEntityVersion update : changes.updated()) {
            long nid = update.referencedComponentNid();
            if (data.getRoleType(nid) != null || data.getConcreteRoleType(nid) != null || statesARole(update)) {
                roles++;
            }
            if (statesNothing(update)) {
                empty++;
            }
            if (changes.definitions().getOrDefault(nid, 0) > 1) {
                shared++;
            }
            if (data.getConcept(nid) == null && ontology.getConcept(nid) != null) {
                back++;
            }
        }
        if (roles > 0) {
            return Reasoning.full(count(roles, "role definition", "role definitions") + " changed");
        }
        if (empty > 0) {
            return Reasoning.full(count(empty, "changed definition states", "changed definitions state") + " nothing");
        }
        if (shared > 0) {
            return Reasoning.full(count(shared, "changed concept has", "changed concepts have") + " more than one stated definition");
        }
        if (back > 0) {
            return Reasoning.full(count(back, "changed concept is", "changed concepts are") + " in the ontology but not the data");
        }
        int model = data.getConcepts().size();
        String share = count(changes.size(), "stated definition", "stated definitions") + " changed, "
                + Math.round(1000.0 * changes.size() / Math.max(1, model)) / 10.0 + "% of " + model + " concepts";
        if (changes.size() > MOST_CHANGED * model) {
            return Reasoning.full(share);
        }
        return new Reasoning(Way.INCREMENTAL, share);
    }

    private void applyOrClassify(ViewCalculator view, Changes changes) {
        try {
            moveTo(view);
            processIncremental(changes.retired(), changes.updated(), progress);
        } catch (CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            last = Reasoning.full("the reasoner refused the change: " + e.getMessage());
            classifyInFull(view);
            return;
        }
        int outside = outsideOntology();
        if (outside > 0) {
            last = Reasoning.full(count(outside, "concept", "concepts") + " outside the ontology after the change");
            classifyInFull(view);
        }
    }

    private void classifyInFull(ViewCalculator view) {
        init(view, KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN, KernelPattern.EL_PLUS_PLUS_INFERRED_AXIOMS_PATTERN);
        try {
            extractData(progress);
            loadData(progress);
        } catch (Exception e) {
            throw new IllegalStateException("Classification failed in " + service, e);
        }
        computeInferences(progress);
    }

    /** Reads and writes under the moment's view from now on; the model stays as it is. */
    private void moveTo(ViewCalculator view) {
        this.viewCalculator = view;
        this.builder = new ElkSnomedDataBuilder(view, statedAxiomPattern, data);
    }

    /** Concepts the reasoner's data has that its ontology lacks. */
    private int outsideOntology() {
        int count = 0;
        for (Concept concept : data.getConcepts()) {
            if (ontology.getConcept(concept.getId()) == null) {
                count++;
            }
        }
        return count;
    }

    /**
     * The stated definitions that read differently under the view than at the moment before, and
     * keeps what was read for the next moment.
     *
     * <p>A view moved along one path to a later time reads differently only the definitions with a
     * version on the path after the earlier time, up to the later one ({@link MomentIndex}). So a
     * moment after another on the same path reads only those, when an index is given and they are
     * no more than {@link #MOST_READ} of the definitions; any other moment reads them all.
     */
    private Changes changesAt(ViewCalculator view) {
        StampPosition position = view.viewCoordinateRecord().stampCoordinate().stampPosition();
        long path = position.getPathForPositionNid();
        long time = position.time();
        Optional<long[]> candidates = index
                .filter(_ -> seenHeld && path == seenPathNid && time >= seenTime)
                .map(kept -> kept.definitionsBetween(path, seenTime, time))
                .filter(among -> among.length <= MOST_READ * seen.size());
        seenHeld = false;
        Changes changes = candidates.isPresent() ? changesAmong(view, candidates.get()) : changesOfAll(view);
        seenHeld = true;
        seenPathNid = path;
        seenTime = time;
        return changes;
    }

    /**
     * Reads the given stated definitions under the view, the only ones that can read differently
     * than at the moment before, and keeps what it read for the next moment.
     */
    private Changes changesAmong(ViewCalculator view, long[] candidates) {
        long statedPattern = KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid();
        List<List<SemanticEntityVersion>> parts = PatternSlices.<List<SemanticEntityVersion>>read(view,
                statedPattern, candidates, PatternSlices.perSlice(candidates.length), ArrayList::new, List::add);
        MutableLongSet read = LongSets.mutable.empty();
        List<Long> retired = new ArrayList<>();
        List<SemanticEntityVersion> updated = new ArrayList<>();
        for (List<SemanticEntityVersion> part : parts) {
            for (SemanticEntityVersion version : part) {
                long nid = version.chronology().nid();
                read.add(nid);
                Seen here = new Seen(version.stampNid(), version.active(), version.referencedComponentNid());
                Seen before = seen.put(nid, here);
                if (before != null && before.stampNid() == here.stampNid()) {
                    continue;
                }
                if (here.active()) {
                    updated.add(version);
                } else if (before != null && before.active()) {
                    retired.add(here.conceptNid());
                }
            }
        }
        for (long candidate : candidates) {
            if (!read.contains(candidate)) {
                Seen before = seen.remove(candidate);
                if (before != null && before.active()) {
                    retired.add(before.conceptNid());
                }
            }
        }
        Map<Long, Integer> definitions = new HashMap<>();
        for (SemanticEntityVersion update : updated) {
            long concept = update.referencedComponentNid();
            if (!definitions.containsKey(concept)) {
                int[] active = {0};
                EntityService.get().semanticsForComponentOfPattern(concept, statedPattern).forEach(semantic -> {
                    Seen definition = seen.get(semantic.nid());
                    if (definition != null && definition.active()) {
                        active[0]++;
                    }
                });
                definitions.put(concept, active[0]);
            }
        }
        updated.sort(Comparator.comparingLong(SemanticEntityVersion::referencedComponentNid));
        return new Changes(List.copyOf(retired), updated, definitions);
    }

    /**
     * Reads every stated definition under the view, of the pattern the reasoner reads, and keeps
     * what it read for the next moment.
     */
    private Changes changesOfAll(ViewCalculator view) {
        long statedPattern = KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid();
        Map<Long, Seen> now = new ConcurrentHashMap<>(Math.max(16, seen.size() * 2));
        List<Long> retired = Collections.synchronizedList(new ArrayList<>());
        List<SemanticEntityVersion> updated = Collections.synchronizedList(new ArrayList<>());
        view.forEachSemanticVersionOfPatternParallel(statedPattern, (version, _) -> {
            Seen here = new Seen(version.stampNid(), version.active(), version.referencedComponentNid());
            now.put(version.chronology().nid(), here);
            Seen before = seen.get(version.chronology().nid());
            if (before != null && before.stampNid() == here.stampNid()) {
                return;
            }
            if (here.active()) {
                updated.add(version);
            } else if (before != null && before.active()) {
                retired.add(here.conceptNid());
            }
        });
        for (Map.Entry<Long, Seen> entry : seen.entrySet()) {
            if (entry.getValue().active() && !now.containsKey(entry.getKey())) {
                retired.add(entry.getValue().conceptNid());
            }
        }
        Map<Long, Integer> definitions = new HashMap<>();
        if (!updated.isEmpty()) {
            for (SemanticEntityVersion update : updated) {
                definitions.put(update.referencedComponentNid(), 0);
            }
            for (Seen definition : now.values()) {
                if (definition.active()) {
                    definitions.computeIfPresent(definition.conceptNid(), (_, count) -> count + 1);
                }
            }
        }
        seen.clear();
        seen.putAll(now);
        List<SemanticEntityVersion> byConcept = new ArrayList<>(updated);
        byConcept.sort(Comparator.comparingLong(SemanticEntityVersion::referencedComponentNid));
        return new Changes(List.copyOf(retired), byConcept, definitions);
    }

    /**
     * The concepts with a version of a result semantic after one time and no later than another:
     * those the store held when first asked, on any path.
     */
    private LongSet resultsBetween(long after, long upTo) {
        if (resultTimes == null) {
            indexResults();
        }
        MutableLongSet concepts = LongSets.mutable.empty();
        for (int at = firstAfter(after); at < resultTimes.length && resultTimes[at] <= upTo; at++) {
            concepts.addAll(resultsAt.get(resultTimes[at]));
        }
        return concepts;
    }

    /** The index of the first result version later than the time. */
    private int firstAfter(long time) {
        int low = 0;
        int high = resultTimes.length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (resultTimes[middle] <= time) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return low;
    }

    /** Reads the time and concept of every version of every result semantic the store holds. */
    private void indexResults() {
        MutableLongObjectMap<MutableLongSet> at = LongObjectMaps.mutable.empty();
        List<Long> patterns = new ArrayList<>(List.of(KernelPattern.EL_PLUS_PLUS_INFERRED_AXIOMS_PATTERN.nid(),
                KernelPattern.INFERRED_NAVIGATION_PATTERN.nid()));
        // Asked by public id first: a Rocks store cannot give a nid to a pattern it does not hold.
        if (PrimitiveData.get().hasPublicId(KernelPattern.INFERRED_EQUIVALENCE_PATTERN.publicId())) {
            patterns.add(KernelPattern.INFERRED_EQUIVALENCE_PATTERN.nid());
        }
        for (long pattern : patterns) {
            EntityService.get().forEachSemanticOfPattern(pattern, semantic -> {
                synchronized (at) {
                    for (SemanticEntityVersion version : semantic.versions()) {
                        at.getIfAbsentPut(version.stamp().time(), LongSets.mutable::empty)
                                .add(semantic.referencedComponentNid());
                    }
                }
            });
        }
        resultsAt = at;
        resultTimes = at.keySet().toSortedArray();
    }

    private static String count(long count, String one, String more) {
        return count + " " + (count == 1 ? one : more);
    }

    /** Whether a definition states a property set, which makes its concept a role. */
    private static boolean statesARole(SemanticEntityVersion update) {
        if (!(update.fieldValues().getFirst() instanceof DiTreeEntity definition)) {
            return false;
        }
        for (EntityVertex set : definition.successors(definition.root())) {
            LogicalAxiomSemantic meaning = LogicalAxiomSemantic.get(set.getMeaningNid());
            if (meaning == LogicalAxiomSemantic.PROPERTY_SET || meaning == LogicalAxiomSemantic.DATA_PROPERTY_SET
                    || meaning == LogicalAxiomSemantic.INTERVAL_PROPERTY_SET) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a definition gives the reasoner nothing: no set under its root, or only sufficient
     * sets with nothing in them, which the reasoner's data builder leaves out.
     */
    private static boolean statesNothing(SemanticEntityVersion update) {
        if (!(update.fieldValues().getFirst() instanceof DiTreeEntity definition)) {
            return true;
        }
        for (EntityVertex set : definition.successors(definition.root())) {
            if (LogicalAxiomSemantic.get(set.getMeaningNid()) != LogicalAxiomSemantic.SUFFICIENT_SET) {
                return false;
            }
            for (EntityVertex element : definition.successors(set)) {
                if (LogicalAxiomSemantic.get(element.getMeaningNid()) != LogicalAxiomSemantic.AND
                        || !definition.successors(element).isEmpty()) {
                    return false;
                }
            }
        }
        return true;
    }
}
