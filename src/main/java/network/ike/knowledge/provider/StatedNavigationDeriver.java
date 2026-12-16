package network.ike.knowledge.provider;

import dev.ikm.tinkar.terms.KernelConcept;
import dev.ikm.tinkar.terms.KernelPattern;
import dev.ikm.tinkar.common.id.LongIdSet;
import dev.ikm.tinkar.common.id.LongIds;
import dev.ikm.tinkar.common.id.PublicId;
import dev.ikm.tinkar.common.service.DiagnosticText;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.util.uuid.UuidT5Generator;
import dev.ikm.tinkar.coordinate.stamp.StampPosition;
import dev.ikm.tinkar.coordinate.stamp.calculator.Latest;
import dev.ikm.tinkar.coordinate.view.ViewCoordinateRecord;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.EntityHandle;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.PatternEntityVersion;
import dev.ikm.tinkar.entity.RecordListBuilder;
import dev.ikm.tinkar.entity.SemanticEntity;
import dev.ikm.tinkar.entity.SemanticEntityVersion;
import dev.ikm.tinkar.entity.SemanticRecord;
import dev.ikm.tinkar.entity.SemanticRecordBuilder;
import dev.ikm.tinkar.entity.SemanticVersionRecord;
import dev.ikm.tinkar.entity.StampEntity;
import dev.ikm.tinkar.entity.graph.DiTreeEntity;
import dev.ikm.tinkar.entity.graph.EntityVertex;
import dev.ikm.tinkar.entity.transaction.Transaction;
import dev.ikm.tinkar.terms.ConceptFacade;
import dev.ikm.tinkar.terms.State;
import org.eclipse.collections.api.factory.Lists;
import org.eclipse.collections.api.factory.primitive.LongBooleanMaps;
import org.eclipse.collections.api.factory.primitive.LongLists;
import org.eclipse.collections.api.factory.primitive.LongObjectMaps;
import org.eclipse.collections.api.factory.primitive.LongSets;
import org.eclipse.collections.api.list.ImmutableList;
import org.eclipse.collections.api.list.primitive.ImmutableLongList;
import org.eclipse.collections.api.list.primitive.MutableLongList;
import org.eclipse.collections.api.map.primitive.ImmutableLongObjectMap;
import org.eclipse.collections.api.map.primitive.MutableLongBooleanMap;
import org.eclipse.collections.api.map.primitive.MutableLongObjectMap;
import org.eclipse.collections.api.set.primitive.ImmutableLongSet;
import org.eclipse.collections.api.set.primitive.LongSet;
import org.eclipse.collections.api.set.primitive.MutableLongSet;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static dev.ikm.tinkar.common.service.PrimitiveData.SCOPED_PATTERN_PUBLICID_FOR_NID;

/**
 * Derives the stated navigation of every concept from its stated definition and writes
 * it into the open store (IKE-Network/ike-issues#1123).
 *
 * <p>A stated navigation semantic records, for one concept, the concepts its stated
 * definition names as parents and the concepts whose stated definitions name it as a
 * parent. A knowledge file carries such semantics as they stood when the file was
 * written; once a ledger re-declares a concept's definition, the file's navigation is
 * stale, and nothing else rewrites it: the reasoner writes inferred navigation only.
 * Browsers that navigate the stated view, such as Komet's login dialog, then show the
 * old parents.
 *
 * <p>The derivation reads, under the given view, the latest stated definition of every
 * concept and keeps those that are active. A parent is a concept named by a concept
 * reference inside a necessary set or a sufficient set; a concept naming itself, the
 * root's own encoding, is not its own parent. Children are the inverse. Every concept
 * that has an active definition or is named as a parent gets its navigation written:
 * a new version on the concept's existing stated navigation semantic when the latest
 * fields differ, a new semantic with the single-semantic identity of the pattern when
 * the concept has none, and nothing when the fields already agree, so a second
 * derivation over the same store writes nothing.
 *
 * <p>Written versions have the STAMP of derived content, the one the reasoner's results
 * have: the logic coordinate's classifier as author, the view's default module, and the
 * path and time of the view's position, where the stated definitions were read. At
 * Latest that time is the commit's. For a view at an earlier moment it is that moment,
 * so a view there reads the navigation of that moment, and a second derivation there
 * writes nothing.
 *
 * <p>A concept whose definition is retired, or that has none, is neither defined nor
 * named as a parent: its former parents' children lists drop it, but its own
 * navigation semantic would keep parents that list it nowhere. The derivation therefore
 * also empties the stated navigation of every such concept
 * (IKE-Network/ike-issues#1131). The reasoner's writer does the same for the inferred
 * navigation of a concept it did not classify.
 */
public final class StatedNavigationDeriver {

    private static final Logger LOG = LoggerFactory.getLogger(StatedNavigationDeriver.class);

    /** No semantic: nid 0 names nothing. */
    private static final long NO_SEMANTIC = 0;

    /**
     * What one derivation did.
     *
     * @param conceptsConsidered the concepts with an active stated definition or named as a parent
     * @param semanticsUpdated   existing stated navigation semantics that received a new version
     * @param semanticsCreated   stated navigation semantics minted for concepts that had none
     * @param semanticsEmptied   stated navigation semantics of concepts with no active definition
     *                           that received an empty version
     */
    public record Summary(int conceptsConsidered, int semanticsUpdated, int semanticsCreated,
                          int semanticsEmptied) {

        /** Whether the derivation wrote anything. */
        public boolean wroteAnything() {
            return semanticsUpdated > 0 || semanticsCreated > 0 || semanticsEmptied > 0;
        }
    }

    private StatedNavigationDeriver() {
    }

    /**
     * Derives and writes the stated navigation of every concept in the open store, and
     * empties the stated navigation of every concept that has no active definition and
     * is not named as a parent by one.
     *
     * @param view the view the stated definitions are read under; the written versions
     *             have its classifier, its default module, and its position's path and time
     * @return what the derivation did
     */
    public static Summary derive(ViewCoordinateRecord view) {
        ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(view);
        return derive(view, calculator,
                Definitions.read(calculator, view.logicCoordinate().statedAxiomsPatternNid()));
    }

    /** As {@link #derive(ViewCoordinateRecord)}, from the stated definitions already read under the view. */
    private static Summary derive(ViewCoordinateRecord view, ViewCalculator calculator, Definitions definitions) {
        long navigationPatternNid = KernelPattern.STATED_NAVIGATION_PATTERN.nid();
        FieldOrder order = fieldOrder(calculator, navigationPatternNid);
        MutableLongList undefined = undefined(calculator, definitions, navigationPatternNid, order);
        return write(view, calculator, order, definitions, definitions.concepts(), undefined,
                definitions.concepts().size());
    }

    /**
     * The parents and children of the concepts a derivation writes: every concept with an active
     * stated definition or named as a parent by one.
     */
    interface Navigation {

        /** Whether the concept has an active definition or is named as a parent by one. */
        boolean considers(long concept);

        /** The parents the concept's active definitions name; none if it has none. */
        LongIdSet parents(long concept);

        /** The concepts whose active definitions name the concept as a parent. */
        LongIdSet children(long concept);
    }

    /**
     * Writes the navigation of the given concepts where the view reads other navigation, and
     * empties the given navigation semantics.
     *
     * @param view       the view the definitions were read under
     * @param calculator its calculator
     * @param order      the navigation pattern's field order
     * @param navigation the parents and children
     * @param concepts   the considered concepts to write, in nid order
     * @param undefined  navigation semantics of concepts not considered, whose latest version under
     *                   the view names children or parents; in nid order
     * @param considered how many concepts the navigation considers, for the summary
     * @return what was written
     */
    private static Summary write(ViewCoordinateRecord view, ViewCalculator calculator, FieldOrder order,
                                 Navigation navigation, ImmutableLongList concepts, MutableLongList undefined,
                                 int considered) {
        long navigationPatternNid = KernelPattern.STATED_NAVIGATION_PATTERN.nid();
        PublicId navigationPatternId = PrimitiveData.publicId(navigationPatternNid);

        // Each concept's navigation follows from the two maps alone, so the concepts are read
        // and written in parallel. Only minting is ordered: a concept without navigation gets
        // its semantic's nid in concept order, so a store's nids, and the exports that follow
        // them, are the same from one assembly to the next.
        ImmutableLongList existing = LongLists.immutable.of(IntStream.range(0, concepts.size()).parallel()
                .mapToLong(index -> navigationSemanticNid(concepts.get(index), navigationPatternNid))
                .toArray());
        mintInConceptOrder(concepts, existing, navigationPatternId);

        Transaction transaction = Transaction.make("Stated navigation derivation");
        StampEntity<?> stamp = derivedContentStamp(transaction, view);
        AtomicInteger updated = new AtomicInteger();
        AtomicInteger created = new AtomicInteger();
        IntStream.range(0, concepts.size()).parallel().forEach(index -> {
            long concept = concepts.get(index);
            LongIdSet children = navigation.children(concept);
            LongIdSet parents = navigation.parents(concept);
            ImmutableList<Object> fields = order.fields(children, parents);
            long semanticNid = existing.get(index);
            if (semanticNid == NO_SEMANTIC) {
                transaction.addComponent(mint(concept, navigationPatternId, navigationPatternNid,
                        stamp.nid(), fields));
                created.incrementAndGet();
            } else if (!agrees(calculator.latest(semanticNid), order, children, parents)) {
                SemanticRecord record = calculator.updateFields(semanticNid, fields, stamp.nid());
                transaction.addComponent(record);
                EntityService.get().putEntity(record);
                updated.incrementAndGet();
            }
        });
        ImmutableList<Object> empty = order.fields(LongIds.set.empty(), LongIds.set.empty());
        undefined.forEach(semanticNid -> {
            SemanticRecord record = calculator.updateFields(semanticNid, empty, stamp.nid());
            transaction.addComponent(record);
            EntityService.get().putEntity(record);
        });
        int emptied = undefined.size();
        if (updated.get() > 0 || created.get() > 0 || emptied > 0) {
            transaction.commit();
        } else {
            transaction.cancel();
        }
        Summary summary = new Summary(considered, updated.get(), created.get(), emptied);
        LOG.info("Stated navigation derived for {} concepts: {} semantics updated,"
                        + " {} created, {} emptied for concepts without an active definition",
                summary.conceptsConsidered(), summary.semanticsUpdated(), summary.semanticsCreated(),
                summary.semanticsEmptied());
        return summary;
    }

    /**
     * The parents a stated definition names: every concept reference inside a necessary
     * set or a sufficient set, and, for a role concept, every super role its property set
     * names — the classifier places a role concept under the concepts of its super roles,
     * so the stated view does too. The concept itself is excluded, and so are a property
     * set's transitive and reflexive markers, which are characteristics of the role, not
     * roles above it.
     */
    static MutableLongSet statedParents(long concept, DiTreeEntity definition) {
        MutableLongSet parents = LongSets.mutable.empty();
        EntityVertex root = definition.root();
        for (EntityVertex set : definition.successors(root)) {
            long setMeaning = set.getMeaningNid();
            boolean classSet = setMeaning == KernelConcept.NECESSARY_SET.nid()
                    || setMeaning == KernelConcept.SUFFICIENT_SET.nid();
            boolean propertySet = setMeaning == KernelConcept.PROPERTY_SET.nid()
                    || setMeaning == KernelConcept.DATA_PROPERTY_SET.nid()
                    || setMeaning == KernelConcept.INTERVAL_PROPERTY_SET.nid();
            if (!classSet && !propertySet) {
                continue;
            }
            for (EntityVertex connective : definition.successors(set)) {
                if (connective.getMeaningNid() != KernelConcept.AND.nid()) {
                    continue;
                }
                for (EntityVertex atom : definition.successors(connective)) {
                    if (atom.getMeaningNid() != KernelConcept.CONCEPT_REFERENCE.nid()) {
                        continue;
                    }
                    Object reference = atom.propertyFast(KernelConcept.CONCEPT_REFERENCE);
                    if (reference instanceof ConceptFacade facade && facade.nid() != concept
                            && !(propertySet && roleCharacteristic(facade.nid()))) {
                        parents.add(facade.nid());
                    }
                }
            }
        }
        return parents;
    }

    /** Whether a property set's concept reference marks the role transitive or reflexive. */
    private static boolean roleCharacteristic(long nid) {
        return nid == KernelConcept.TRANSITIVE_PROPERTY.nid() || nid == KernelConcept.REFLEXIVE_PROPERTY.nid();
    }

    /**
     * Every navigation semantic of the pattern whose concept is neither defined nor named as a
     * parent and whose latest version still names children or parents: those a derivation
     * empties. The navigation is read in parallel ({@link PatternSlices}).
     *
     * @return the semantics, in nid order
     */
    private static MutableLongList undefined(ViewCalculator calculator, Navigation navigation,
                                             long navigationPatternNid, FieldOrder order) {
        MutableLongList undefined = LongLists.mutable.empty();
        PatternSlices.<MutableLongList>read(calculator, navigationPatternNid, LongLists.mutable::empty,
                        (slice, semanticVersion) -> {
                            if (!navigation.considers(semanticVersion.referencedComponentNid())
                                    && namesAny(semanticVersion, order)) {
                                slice.add(semanticVersion.nid());
                            }
                        })
                .forEach(undefined::addAll);
        return undefined.sortThis();
    }

    /** Whether a navigation version is active and names children or parents. */
    private static boolean namesAny(SemanticEntityVersion semanticVersion, FieldOrder order) {
        if (!semanticVersion.active()) {
            return false;
        }
        ImmutableList<Object> fields = semanticVersion.fieldValues();
        return !((LongIdSet) fields.get(order.childrenIndex())).isEmpty()
                || !((LongIdSet) fields.get(order.parentsIndex())).isEmpty();
    }

    /**
     * The STAMP of what is derived under the view: on the path of the view's position, at
     * its time, which at Latest is the commit's. A STAMP with a time of its own is committed
     * when it is made, and what is written under it is final at the put.
     */
    private static StampEntity<?> derivedContentStamp(Transaction transaction, ViewCoordinateRecord view) {
        StampPosition position = view.stampCoordinate().stampPosition();
        return transaction.getStamp(State.ACTIVE,
                position.time(),
                view.logicCoordinate().classifierNid(),
                view.getDefaultModuleNid(),
                position.getPathForPositionNid());
    }

    private static FieldOrder fieldOrder(ViewCalculator calculator, long navigationPatternNid) {
        Latest<PatternEntityVersion> navigationPattern = calculator.latest(navigationPatternNid);
        if (navigationPattern.isAbsent()) {
            throw new IllegalStateException("The navigation pattern " + DiagnosticText.component(navigationPatternNid)
                    + " has no version under the view");
        }
        return FieldOrder.of(navigationPattern.get());
    }

    private static boolean agrees(Latest<SemanticEntityVersion> latest, FieldOrder order,
                                  LongIdSet children, LongIdSet parents) {
        if (latest.isAbsent() || !latest.get().active()) {
            return false;
        }
        ImmutableList<Object> fields = latest.get().fieldValues();
        return sameMembers((LongIdSet) fields.get(order.childrenIndex()), children)
                && sameMembers((LongIdSet) fields.get(order.parentsIndex()), parents);
    }

    private static boolean sameMembers(LongIdSet left, LongIdSet right) {
        return LongSets.immutable.of(left.toArray()).equals(LongSets.immutable.of(right.toArray()));
    }

    /** The nid of the concept's semantic of the navigation pattern, or {@link #NO_SEMANTIC}. */
    private static long navigationSemanticNid(long concept, long navigationPatternNid) {
        return EntityService.get().semanticsForComponentOfPattern(concept, navigationPatternNid).findFirst()
                .map(SemanticEntity::nid).orElse(NO_SEMANTIC);
    }

    /**
     * Mints, in concept order, the nid of the navigation semantic of every concept that has
     * none, so the parallel pass that writes them finds each nid already assigned. Their UUIDs,
     * which take a name-based hash each, are computed in parallel; only the minting is ordered.
     */
    private static void mintInConceptOrder(ImmutableLongList concepts, ImmutableLongList existing,
                                           PublicId navigationPatternId) {
        List<UUID> uuids = IntStream.range(0, concepts.size()).parallel()
                .filter(index -> existing.get(index) == NO_SEMANTIC)
                .mapToObj(index -> UuidT5Generator.singleSemanticUuid(navigationPatternId,
                        PrimitiveData.publicId(concepts.get(index))))
                .toList();
        ScopedValue.where(SCOPED_PATTERN_PUBLICID_FOR_NID, navigationPatternId)
                .run(() -> uuids.forEach(uuid -> PrimitiveData.nid(uuid)));
    }

    /**
     * Mints a navigation semantic for a concept under the pattern's single-semantic
     * identity, with one version at the given stamp, and puts it in the store.
     *
     * @param concept    the concept the semantic navigates
     * @param patternId  the navigation pattern's identity
     * @param patternNid the navigation pattern
     * @param stampNid   the stamp of the one version
     * @param fields     the version's fields, in the pattern's field order
     * @return the record put in the store
     */
    static SemanticRecord mint(long concept, PublicId patternId, long patternNid, long stampNid,
                               ImmutableList<Object> fields) {
        UUID uuid = UuidT5Generator.singleSemanticUuid(patternId, PrimitiveData.publicId(concept));
        long semanticNid = ScopedValue.where(SCOPED_PATTERN_PUBLICID_FOR_NID, patternId)
                .call(() -> PrimitiveData.nid(uuid));
        RecordListBuilder<SemanticVersionRecord> versions = RecordListBuilder.make();
        SemanticRecord record = SemanticRecordBuilder.builder()
                .nid(semanticNid)
                .referencedComponentNid(concept)
                .leastSignificantBits(uuid.getLeastSignificantBits())
                .mostSignificantBits(uuid.getMostSignificantBits())
                .patternNid(patternNid)
                .versions(versions)
                .build();
        versions.add(new SemanticVersionRecord(record, stampNid, fields));
        EntityService.get().putEntity(record);
        return record;
    }

    /**
     * The stated definitions under a view: the concepts that have an active definition
     * or are named as a parent by one, with the parents each names and the children
     * that name it.
     *
     * <p>The definitions are read in parallel, each slice of them into maps of its own
     * ({@link PatternSlices}); the maps are merged on one thread and frozen before the
     * derivation reads them from many.
     *
     * @param concepts          every defined or named concept, in nid order
     * @param parentsByConcept  the parents each defined concept names
     * @param childrenByConcept the concepts whose definitions name each parent
     */
    record Definitions(ImmutableLongList concepts, ImmutableLongObjectMap<ImmutableLongSet> parentsByConcept,
                       ImmutableLongObjectMap<ImmutableLongSet> childrenByConcept) implements Navigation {

        /** Reads the active stated definitions of the pattern under the calculator's view. */
        static Definitions read(ViewCalculator calculator, long statedPatternNid) {
            Part read = readMutable(calculator, statedPatternNid);
            return new Definitions(LongLists.immutable.of(read.concepts().toSortedArray()),
                    frozen(read.parentsByConcept()), frozen(read.childrenByConcept()));
        }

        /**
         * Reads the active stated definitions of the pattern under the calculator's view into maps
         * the caller may change.
         */
        static Part readMutable(ViewCalculator calculator, long statedPatternNid) {
            List<Part> parts = PatternSlices.read(calculator, statedPatternNid, Part::new, Part::add);
            Part merged = new Part();
            for (Part part : parts) {
                merge(part.parentsByConcept(), merged.parentsByConcept());
                merge(part.childrenByConcept(), merged.childrenByConcept());
            }
            return merged;
        }

        /**
         * The parents and children read from stated definitions: from one slice of them, on one
         * thread, or from all of them, merged.
         *
         * @param parentsByConcept  the parents each concept with an active definition names
         * @param childrenByConcept the concepts whose definitions name each parent; a parent named
         *                          by none is not a key
         */
        record Part(MutableLongObjectMap<MutableLongSet> parentsByConcept,
                    MutableLongObjectMap<MutableLongSet> childrenByConcept) {

            Part() {
                this(LongObjectMaps.mutable.empty(), LongObjectMaps.mutable.empty());
            }

            void add(SemanticEntityVersion semanticVersion) {
                if (!semanticVersion.active()) {
                    return;
                }
                long concept = semanticVersion.referencedComponentNid();
                MutableLongSet parents = statedParents(concept, (DiTreeEntity) semanticVersion.fieldValues().get(0));
                parentsByConcept.getIfAbsentPut(concept, LongSets.mutable::empty).addAll(parents);
                parents.forEach(parent -> childrenByConcept.getIfAbsentPut(parent, LongSets.mutable::empty).add(concept));
            }

            /** Every concept with an active definition or named as a parent by one. */
            MutableLongSet concepts() {
                MutableLongSet concepts = LongSets.mutable.withAll(parentsByConcept.keySet());
                concepts.addAll(childrenByConcept.keySet());
                return concepts;
            }
        }

        /** Adds a slice's sets to the merged ones: a concept in both gets the union. */
        private static void merge(MutableLongObjectMap<MutableLongSet> slice, MutableLongObjectMap<MutableLongSet> into) {
            slice.forEachKeyValue((concept, nids) -> {
                MutableLongSet merged = into.get(concept);
                if (merged == null) {
                    into.put(concept, nids);
                } else {
                    merged.addAll(nids);
                }
            });
        }

        private static ImmutableLongObjectMap<ImmutableLongSet> frozen(MutableLongObjectMap<MutableLongSet> map) {
            MutableLongObjectMap<ImmutableLongSet> frozen = LongObjectMaps.mutable.ofInitialCapacity(map.size());
            map.forEachKeyValue((key, set) -> frozen.put(key, set.toImmutable()));
            return frozen.toImmutable();
        }

        @Override
        public boolean considers(long concept) {
            return parentsByConcept.containsKey(concept) || childrenByConcept.containsKey(concept);
        }

        @Override
        public LongIdSet parents(long concept) {
            return idSet(parentsByConcept.get(concept));
        }

        @Override
        public LongIdSet children(long concept) {
            return idSet(childrenByConcept.get(concept));
        }
    }

    private static LongIdSet idSet(LongSet nids) {
        return nids == null ? LongIds.set.empty() : LongIds.set.of(nids.toSortedArray());
    }

    /**
     * The stated navigation kept from one moment of an assembly to the next (KEC 2026-12-15,
     * IKE-Network/ike-issues#1478): the parents and children of the last moment derived, changed
     * at the next moment for the stated definitions that can read differently there.
     *
     * <p>A view moved along one path to a later time reads differently only what has a version on
     * that path after the earlier time, up to the later one ({@link MomentIndex}). After a
     * derivation every concept's navigation under the view agrees with the maps, so at the next
     * moment on the path only these concepts can disagree: those whose stated definition has such a
     * version, the parents such a definition named or names now, and those whose stated navigation
     * has a version there that the store held before the moments. Their definitions are read again,
     * all of each concept's, the maps changed, and only these concepts written where the view reads
     * other navigation, as a full derivation would write them.
     *
     * <p>The first moment, a moment on another path, and a moment at which more than
     * {@link #MOST_CHANGED} of the concepts have a changed definition are derived in full, and the
     * maps read afresh. With {@code -Dike.reasoner.verifyKeptNavigation=true} a full derivation
     * follows each moment derived from the kept maps, and the maps are compared with a full read:
     * any difference is a line of the build's log.
     */
    static final class Kept implements Navigation {

        /** The share of the considered concepts above which a moment is derived in full. */
        static final double MOST_CHANGED = 0.25;

        /** The switch that checks each moment derived from the kept maps against a full derivation. */
        static final String VERIFY = "ike.reasoner.verifyKeptNavigation";

        private final MomentIndex index;
        private final boolean verify = Boolean.getBoolean(VERIFY);
        private Definitions.Part maps;
        private int considered;
        private boolean held;
        private long pathNid;
        private long time;
        private int keptMoments;
        private int checked;
        private int differences;

        /**
         * @param index where the stated definitions and navigation of the store have versions, read
         *              before the first moment
         */
        Kept(MomentIndex index) {
            this.index = index;
        }

        /**
         * Derives and writes the stated navigation at the view, as {@link #derive(ViewCoordinateRecord)}
         * would: in full, or from the maps of the moment before on the view's path.
         *
         * @param view the view at a moment
         * @return what the derivation did
         */
        Summary deriveAt(ViewCoordinateRecord view) {
            StampPosition position = view.stampCoordinate().stampPosition();
            long path = position.getPathForPositionNid();
            long at = position.time();
            long[] changed = held && path == pathNid && at >= time ? index.definitionsBetween(path, time, at) : null;
            long[] navigation = changed == null ? null : index.navigationBetween(path, time, at);
            // Until this derivation has finished, the maps are not the view's.
            held = false;
            ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(view);
            Summary summary;
            if (changed == null || changed.length > MOST_CHANGED * considered) {
                summary = inFull(view, calculator);
            } else {
                summary = changedOnly(view, calculator, changed, navigation);
                keptMoments++;
                if (verify) {
                    check(view, calculator, summary);
                }
            }
            held = true;
            pathNid = path;
            time = at;
            return summary;
        }

        /** How many moments were derived from the kept maps. */
        int keptMoments() {
            return keptMoments;
        }

        /** How many of those were checked against a full derivation, with the switch on. */
        int checked() {
            return checked;
        }

        /** How many checks found a difference. */
        int differences() {
            return differences;
        }

        @Override
        public boolean considers(long concept) {
            return maps.parentsByConcept().containsKey(concept) || maps.childrenByConcept().containsKey(concept);
        }

        @Override
        public LongIdSet parents(long concept) {
            return idSet(maps.parentsByConcept().get(concept));
        }

        @Override
        public LongIdSet children(long concept) {
            return idSet(maps.childrenByConcept().get(concept));
        }

        private Summary inFull(ViewCoordinateRecord view, ViewCalculator calculator) {
            maps = Definitions.readMutable(calculator, view.logicCoordinate().statedAxiomsPatternNid());
            MutableLongSet concepts = maps.concepts();
            considered = concepts.size();
            long navigationPatternNid = KernelPattern.STATED_NAVIGATION_PATTERN.nid();
            FieldOrder order = fieldOrder(calculator, navigationPatternNid);
            return write(view, calculator, order, this, LongLists.immutable.of(concepts.toSortedArray()),
                    undefined(calculator, this, navigationPatternNid, order), considered);
        }

        /**
         * Changes the maps for the definitions with a version since the moment before and writes the
         * concepts they touch.
         *
         * @param changed    the stated definitions with a version on the path since the moment before
         * @param navigation the concepts whose stated navigation has one, from before the moments
         */
        private Summary changedOnly(ViewCoordinateRecord view, ViewCalculator calculator, long[] changed,
                                    long[] navigation) {
            long statedPatternNid = view.logicCoordinate().statedAxiomsPatternNid();
            long navigationPatternNid = KernelPattern.STATED_NAVIGATION_PATTERN.nid();
            MutableLongSet changedConcepts = LongSets.mutable.empty();
            PatternSlices.<MutableLongSet>each(changed, LongSets.mutable::empty, (part, semanticNid) -> {
                if (EntityHandle.get(semanticNid).entity().orElse(null) instanceof SemanticEntity<?> semantic) {
                    part.add(semantic.referencedComponentNid());
                }
            }).forEach(changedConcepts::addAll);
            long[] concepts = changedConcepts.toSortedArray();
            // Each changed concept's parents now, from all of its stated definitions; none when no
            // definition of it is active.
            MutableLongObjectMap<MutableLongSet> parentsNow = LongObjectMaps.mutable.empty();
            PatternSlices.<MutableLongObjectMap<MutableLongSet>>each(concepts, LongObjectMaps.mutable::empty,
                    (part, concept) -> {
                        MutableLongSet parents = parentsNow(calculator, statedPatternNid, concept);
                        if (parents != null) {
                            part.put(concept, parents);
                        }
                    }).forEach(parentsNow::putAll);

            MutableLongObjectMap<MutableLongSet> parentsByConcept = maps.parentsByConcept();
            MutableLongObjectMap<MutableLongSet> childrenByConcept = maps.childrenByConcept();
            MutableLongBooleanMap consideredBefore = LongBooleanMaps.mutable.empty();
            MutableLongSet touched = LongSets.mutable.with(concepts);
            for (long concept : concepts) {
                MutableLongSet before = parentsByConcept.get(concept);
                MutableLongSet now = parentsNow.get(concept);
                remember(consideredBefore, concept);
                if (now == null) {
                    parentsByConcept.remove(concept);
                } else {
                    parentsByConcept.put(concept, now);
                }
                if (before != null) {
                    before.forEach(parent -> {
                        if (now == null || !now.contains(parent)) {
                            remember(consideredBefore, parent);
                            MutableLongSet children = childrenByConcept.get(parent);
                            children.remove(concept);
                            if (children.isEmpty()) {
                                childrenByConcept.remove(parent);
                            }
                            touched.add(parent);
                        }
                    });
                }
                if (now != null) {
                    now.forEach(parent -> {
                        if (before == null || !before.contains(parent)) {
                            remember(consideredBefore, parent);
                            childrenByConcept.getIfAbsentPut(parent, LongSets.mutable::empty).add(concept);
                            touched.add(parent);
                        }
                    });
                }
            }
            consideredBefore.forEachKeyValue((concept, wasConsidered) -> {
                boolean isConsidered = considers(concept);
                if (isConsidered != wasConsidered) {
                    considered += isConsidered ? 1 : -1;
                }
            });
            touched.addAll(navigation);

            FieldOrder order = fieldOrder(calculator, navigationPatternNid);
            MutableLongList toWrite = LongLists.mutable.empty();
            MutableLongList others = LongLists.mutable.empty();
            for (long concept : touched.toSortedArray()) {
                (considers(concept) ? toWrite : others).add(concept);
            }
            return write(view, calculator, order, this, toWrite.toImmutable(),
                    undefinedAmong(calculator, others, navigationPatternNid, order), considered);
        }

        /** Notes whether a concept was considered, before the first change to it at this moment. */
        private void remember(MutableLongBooleanMap consideredBefore, long concept) {
            if (!consideredBefore.containsKey(concept)) {
                consideredBefore.put(concept, considers(concept));
            }
        }

        /**
         * The parents a concept's active stated definitions name under the view, or null when none is
         * active, as the full read gives them.
         */
        private static MutableLongSet parentsNow(ViewCalculator calculator, long statedPatternNid, long concept) {
            long[] definitions = EntityService.get().semanticsForComponentOfPattern(concept, statedPatternNid)
                    .mapToLong(SemanticEntity::nid).toArray();
            MutableLongSet[] parents = {null};
            calculator.forEachSemanticVersionOfPattern(statedPatternNid, definitions, 0, definitions.length,
                    (version, _) -> {
                        if (version.active()) {
                            if (parents[0] == null) {
                                parents[0] = LongSets.mutable.empty();
                            }
                            parents[0].addAll(statedParents(concept, (DiTreeEntity) version.fieldValues().get(0)));
                        }
                    });
            return parents[0];
        }

        /**
         * The navigation semantics of the given concepts, none of them considered, whose latest
         * version under the view still names children or parents.
         *
         * @return the semantics, in nid order
         */
        private static MutableLongList undefinedAmong(ViewCalculator calculator, MutableLongList concepts,
                                                      long navigationPatternNid, FieldOrder order) {
            MutableLongList semantics = LongLists.mutable.empty();
            concepts.forEach(concept -> EntityService.get()
                    .semanticsForComponentOfPattern(concept, navigationPatternNid)
                    .forEach(semantic -> semantics.add(semantic.nid())));
            long[] nids = semantics.toArray();
            MutableLongList undefined = LongLists.mutable.empty();
            calculator.forEachSemanticVersionOfPattern(navigationPatternNid, nids, 0, nids.length,
                    (version, _) -> {
                        if (namesAny(version, order)) {
                            undefined.add(version.nid());
                        }
                    });
            return undefined.sortThis();
        }

        /**
         * Compares the kept maps with a full read under the view, and runs a full derivation there,
         * which writes nothing when the kept derivation wrote what it would have.
         */
        private void check(ViewCoordinateRecord view, ViewCalculator calculator, Summary kept) {
            checked++;
            Definitions fresh = Definitions.read(calculator, view.logicCoordinate().statedAxiomsPatternNid());
            List<String> found = new ArrayList<>();
            if (fresh.concepts().size() != considered) {
                found.add(fresh.concepts().size() + " concepts considered, not " + considered);
            }
            int[] parentsDiffer = {0};
            int[] childrenDiffer = {0};
            fresh.concepts().forEach(concept -> {
                if (!considers(concept)) {
                    parentsDiffer[0]++;
                    return;
                }
                if (!sameMembers(fresh.parents(concept), parents(concept))) {
                    parentsDiffer[0]++;
                }
                if (!sameMembers(fresh.children(concept), children(concept))) {
                    childrenDiffer[0]++;
                }
            });
            if (parentsDiffer[0] > 0 || childrenDiffer[0] > 0) {
                found.add(parentsDiffer[0] + " concepts with other parents, " + childrenDiffer[0]
                        + " with other children");
            }
            Summary full = derive(view, calculator, fresh);
            if (full.wroteAnything()) {
                found.add("the full derivation wrote " + full.semanticsUpdated() + " updated, "
                        + full.semanticsCreated() + " created and " + full.semanticsEmptied() + " emptied");
            }
            if (!found.isEmpty()) {
                differences++;
                LOG.warn("Kept stated navigation differs from a full derivation at {} on {} ({}): {}",
                        ReasonerMoments.timeName(view.stampCoordinate().stampPosition().time()),
                        PrimitiveData.text(view.stampCoordinate().stampPosition().getPathForPositionNid()),
                        kept, String.join("; ", found));
            }
        }
    }

    /** Which field of the navigation pattern holds the children and which the parents. */
    record FieldOrder(int childrenIndex, int parentsIndex) {

        /**
         * Reads the order off the pattern's field meanings: relationship destination
         * for children, relationship origin for parents; the pattern's own declared order
         * of the two fields otherwise.
         */
        static FieldOrder of(PatternEntityVersion pattern) {
            int fieldCount = pattern.fieldDefinitions().size();
            if (fieldCount != 2) {
                throw new IllegalStateException("A navigation pattern carries two fields, not " + fieldCount);
            }
            int children = 0;
            int parents = 1;
            for (int index = 0; index < fieldCount; index++) {
                long meaning = pattern.fieldDefinitions().get(index).meaningNid();
                if (meaning == KernelConcept.RELATIONSHIP_DESTINATION.nid()) {
                    children = index;
                } else if (meaning == KernelConcept.RELATIONSHIP_ORIGIN.nid()) {
                    parents = index;
                }
            }
            if (children == parents) {
                throw new IllegalStateException("The navigation pattern's fields do not tell children from parents");
            }
            return new FieldOrder(children, parents);
        }

        ImmutableList<Object> fields(LongIdSet children, LongIdSet parents) {
            Object[] values = new Object[2];
            values[childrenIndex] = children;
            values[parentsIndex] = parents;
            return Lists.immutable.of(values);
        }
    }
}
