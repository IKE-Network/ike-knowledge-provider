package network.ike.knowledge.provider;

import dev.ikm.tinkar.terms.KernelPattern;
import dev.ikm.tinkar.common.id.impl.NidLayout;
import dev.ikm.tinkar.common.service.CachingService;
import dev.ikm.tinkar.common.service.EntityCountSummary;
import dev.ikm.tinkar.common.service.PluggableService;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.service.SearchService;
import dev.ikm.tinkar.common.service.ServiceKeys;
import dev.ikm.tinkar.common.service.ServiceLifecycleManager;
import dev.ikm.tinkar.common.service.ServiceProperties;
import dev.ikm.tinkar.common.service.TrackingCallable;
import dev.ikm.tinkar.coordinate.Calculators;
import dev.ikm.tinkar.coordinate.Coordinates;
import dev.ikm.tinkar.coordinate.view.ViewCoordinateRecord;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculator;
import dev.ikm.tinkar.coordinate.view.calculator.ViewCalculatorWithCache;
import dev.ikm.tinkar.entity.EntityService;
import dev.ikm.tinkar.entity.aggregator.TemporalEntityAggregator;
import dev.ikm.tinkar.entity.export.ExportEntitiesToProtobufFile;
import dev.ikm.tinkar.entity.load.LoadEntitiesFromProtobufFile;
import dev.ikm.tinkar.importer.ImportReport;
import dev.ikm.tinkar.importer.ImportSource;
import dev.ikm.tinkar.importer.KnowledgeImporters;
import dev.ikm.tinkar.importer.StoreWriter;
import dev.ikm.tinkar.importer.registry.Registry;
import dev.ikm.tinkar.reasoner.service.ClassifierResults;
import dev.ikm.tinkar.reasoner.service.ReasonerService;
import network.ike.knowledge.spi.ArtifactInput;
import network.ike.knowledge.spi.AssembleRequest;
import network.ike.knowledge.spi.AssembleResult;
import network.ike.knowledge.spi.ClassificationSummary;
import network.ike.knowledge.spi.EntityCounts;
import network.ike.knowledge.spi.KnowledgeBaseAssembler;
import network.ike.knowledge.spi.LoadSummary;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Assembles a knowledge base in the 64-bit Spined Array store, or in a Rocks store when the
 * knowledge base will not fit in the heap the Spined Array store needs, or in the store the
 * controller {@value #STORE_CONTROLLER_PROPERTY} names ({@link #storeController}) — the chronology-store
 * {@link KnowledgeBaseAssembler}: an optional store-seed layer, ordered entity loads
 * inside the bulk-load bracket and source releases written by their knowledge importers, the stated navigation derived from the loaded stated
 * definitions ({@link StatedNavigationDeriver}), and, by default, a full classification
 * whose inferred axiom and navigation semantics make the assembled KB navigable the
 * moment a browser opens it. The reasoner's writer retires the inferred definition and
 * empties the inferred navigation of every concept whose definition is retired
 * (IKE-Network/ike-issues#1131). When the build names moments
 * ({@value #REASONER_MOMENTS_PROPERTY}), the stated navigation is derived and the reasoner
 * runs at each of them first, in time order, so a view at a past moment reads the results
 * of that moment. With the ELK reasoner, one reasoner is held from moment to moment and reasons
 * incrementally, unless the change is one only a full classification takes ({@link MomentReasoner}).
 * Assembling under a data-source directory (the install
 * directory) makes the result directly selectable. The result reports what only the store's
 * builder knows, for the manifest the goal writes into it: the controller that opens it, its
 * nid layout and entity format, and the assembly registration it holds.
 *
 * <p>The view specification's resolution into coordinate records is the resolver
 * increment (IKE-Network/ike-issues#849); classification currently runs under the
 * engine's default view, matching the headless precedent. The effective view is
 * reported beside the store root.
 */
public final class ChronologyStoreAssembler implements KnowledgeBaseAssembler {

    private static final String DEFAULT_REASONER = "ElkSnomedReasonerService";

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ChronologyStoreAssembler.class);

    /**
     * The system property naming the store controller to assemble in, chosen by the size of
     * the inputs when it is unset ({@link #storeController}). A Rocks knowledge base names
     * {@value #ROCKS_CONTROLLER}; measuring one store against another names either
     * (IKE-Network/ike-issues#1301).
     */
    public static final String STORE_CONTROLLER_PROPERTY = "ike.knowledge.storeController";

    /**
     * The system property naming the moments the reasoner runs at before it runs at Latest
     * (KEC 2026-12-11), by their granularity (KEC 2026-12-12): {@code latest}, the default, for
     * none; {@code all} for every time a stated definition changes; {@code hour}, {@code day},
     * {@code week}, {@code month} or {@code year} for the last change of each such period in which
     * one changes; or a length of time as ISO 8601 writes one, such as {@code PT6H} or {@code P7D}
     * ({@link ReasonerMoments.Granularity}).
     * A moment's results are written on its path with its time, so a view there reads them. A
     * moment at which the starter set cannot be read is passed over. What was done is
     * reported to the build's log ({@link #MOMENTS_LOGGER}) and in the store's manifest
     * ({@link #REASONER_MOMENTS} and the attributes after it).
     */
    public static final String REASONER_MOMENTS_PROPERTY = "ike.knowledge.reasonerMoments";

    /**
     * The logger a build reads the reasoner's moments from. The seam prints what this provider
     * logs, and the provider's logging configuration prints warnings and errors only; it prints
     * this one logger from INFO, so the moments classified and passed over are in the build's log.
     */
    public static final String MOMENTS_LOGGER = "network.ike.knowledge.provider.moments";

    private static final org.slf4j.Logger MOMENTS_LOG = org.slf4j.LoggerFactory.getLogger(MOMENTS_LOGGER);

    /**
     * The store a knowledge base is assembled in when it fits the heap (KEC 2026-10-23): the
     * 64-bit Spined Array store, the fastest way to a protobuf export. The export is the
     * lingua franca, neither 32- nor 64-bit; the store only builds it.
     */
    static final String SPINED_ARRAY_CONTROLLER = "Open 64-bit SpinedArrayStore";

    /** The store a knowledge base too large for the heap is assembled in, holding its records on disk. */
    static final String ROCKS_CONTROLLER = "Open Rocks KB";

    /**
     * Store bytes per uncompressed protobuf byte: SNOMED CT's 0.57 GB export fills a 1.02 GB
     * 64-bit Spined Array store in entity format 3, rounded up for the arrays' own overhead.
     */
    static final double STORE_BYTES_PER_PB_BYTE = 2.0;

    /**
     * The share of the heap the Spined Array store may fill, which holds every record as a
     * byte array on the heap; the rest is for the importers, the classifier and the indexes.
     */
    static final double STORE_SHARE_OF_HEAP = 0.5;

    /** The manifest attribute naming the data-source controller that opens the store. */
    static final String OPEN_CONTROLLER = "Ike-Open-Controller";

    /** The manifest attribute naming the store's nid layout. */
    static final String STORE_LAYOUT = "Ike-Store-Layout";

    /** The manifest attribute holding the entity format the store writes. */
    static final String ENTITY_FORMAT = "Ike-Entity-Format";

    /** The manifest attribute holding the identity of the assembly registration the store holds. */
    static final String ASSEMBLY_IDENTITY = "Ike-Assembly-Identity";

    /**
     * The manifest attribute holding the size of the store's stated axioms, bytes
     * ({@link #statedAxiomBytes}): what the IKE Dashboard sizes the reasoner's heap by when the store was
     * edited after its heap was measured.
     */
    static final String STATED_AXIOM_BYTES = "Ike-Stated-Axiom-Bytes";

    /** The manifest attribute holding the live heap the store needs loaded, bytes, measured at assembly. */
    static final String LOADED_HEAP_BYTES = "Ike-Loaded-Heap-Bytes";

    /** The manifest attribute holding the live heap running the reasoner adds, bytes, measured at assembly. */
    static final String REASONER_HEAP_BYTES = "Ike-Reasoner-Heap-Bytes";

    /**
     * The manifest attribute holding the most running the reasoner may add, bytes, measured at assembly
     * from every collection while it ran: an upper bound on {@link #REASONER_HEAP_BYTES}.
     */
    static final String REASONER_HEAP_UPPER_BYTES = "Ike-Reasoner-Heap-Upper-Bytes";

    /**
     * The manifest attribute naming the moments the build chose for the reasoner
     * ({@link #REASONER_MOMENTS_PROPERTY}), their granularity as a build names it: {@code latest},
     * {@code all}, {@code day}, or another of {@link ReasonerMoments.Granularity#named}.
     */
    static final String REASONER_MOMENTS = "Ike-Reasoner-Moments";

    /** The manifest attribute with the number of moments the reasoner ran at before Latest. */
    static final String REASONER_MOMENTS_CLASSIFIED = "Ike-Reasoner-Moments-Classified";

    /**
     * The manifest attribute with the number of moments passed over, where the starter set
     * cannot be read: a view at one of them reads no result of the reasoner for it.
     */
    static final String REASONER_MOMENTS_PASSED_OVER = "Ike-Reasoner-Moments-Passed-Over";

    /**
     * The manifest attribute with the time of the earliest moment the reasoner ran at, as an
     * ISO-8601 instant: from that time on a view reads the reasoner's results of its own moment.
     * Absent when the reasoner ran at Latest only.
     */
    static final String REASONER_MOMENTS_FROM = "Ike-Reasoner-Moments-From";

    /** Where a knowledge browser keeps its preferences, relative to the store root. */
    private static final String PREFERENCES = "preferences";

    /**
     * The size of the open store's stated axioms: the bytes of every semantic of the EL++ stated
     * axioms pattern, all of its versions. The heap the reasoner needs is proportional to it (KEC,
     * 2026-10-25), whichever store holds them, and the store's database size says too little about it.
     *
     * @return the bytes
     */
    static long statedAxiomBytes() {
        long[] total = {0};
        EntityService.get().forEachSemanticOfPattern(KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN.nid(),
                semantic -> total[0] += semantic.getBytes().length);
        return total[0];
    }

    /**
     * The store to assemble in (KEC 2026-10-23): the one named, when one is; otherwise the
     * 64-bit Spined Array store, unless the inputs' estimated store would fill more than
     * {@link #STORE_SHARE_OF_HEAP} of the heap, when Rocks. The estimate counts the protobuf and
     * change-set inputs; a source release is left out, since its size before import says little
     * about the store's (GUDID's 0.4 GB release becomes a 3.3 GB export).
     *
     * @param inputs  the assembly's inputs
     * @param named   the controller the build names, or null
     * @param maxHeap the heap's limit, bytes
     * @return the controller's name
     */
    static String storeController(List<ArtifactInput> inputs, String named, long maxHeap) {
        if (named != null && !named.isBlank()) {
            return named;
        }
        long estimate = estimatedStoreBytes(inputs);
        long budget = (long) (maxHeap * STORE_SHARE_OF_HEAP);
        if (estimate > budget) {
            LOG.info("Assembling in a Rocks store: the inputs would fill an estimated {} MB of 64-bit Spined Array store, "
                    + "more than half of the {} MB heap", estimate >> 20, maxHeap >> 20);
            return ROCKS_CONTROLLER;
        }
        LOG.info("Assembling in a 64-bit Spined Array store: an estimated {} MB of store, within half of the {} MB heap",
                estimate >> 20, maxHeap >> 20);
        return SPINED_ARRAY_CONTROLLER;
    }

    /**
     * The store bytes the protobuf and change-set inputs are estimated to fill: their
     * uncompressed size times {@link #STORE_BYTES_PER_PB_BYTE}.
     *
     * @param inputs the assembly's inputs
     * @return the estimate, bytes
     */
    static long estimatedStoreBytes(List<ArtifactInput> inputs) {
        long uncompressed = 0;
        for (ArtifactInput input : inputs) {
            if (input.role() == ArtifactInput.Role.PB || input.role() == ArtifactInput.Role.CHANGESET) {
                uncompressed += uncompressedSize(input.path());
            }
        }
        return (long) (uncompressed * STORE_BYTES_PER_PB_BYTE);
    }

    /** The uncompressed size of a zip's entries, or the file's own size when it is not a readable zip. */
    private static long uncompressedSize(Path file) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file.toFile())) {
            long total = 0;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                long size = entries.nextElement().getSize();
                total += Math.max(0, size);
            }
            return total;
        } catch (IOException e) {
            try {
                return Files.size(file);
            } catch (IOException unreadable) {
                return 0;
            }
        }
    }

    /** Creates the provider (ServiceLoader requirement). */
    public ChronologyStoreAssembler() {
    }

    @Override
    public AssembleResult assemble(AssembleRequest request) {
        try {
            Path storeRoot = request.storeRoot();
            if (request.cleanStart() && Files.exists(storeRoot)) {
                deleteRecursively(storeRoot);
            }
            Files.createDirectories(storeRoot);

            List<ArtifactInput> inputs = request.inputs();
            int firstLoad = 0;
            if (inputs.getFirst().role() == ArtifactInput.Role.STORE_SEED) {
                unzipInto(inputs.getFirst().path(), storeRoot);
                firstLoad = 1;
            }

            List<LoadSummary> loads = new ArrayList<>();
            Optional<ClassificationSummary> classification;
            Optional<Path> reasonedPb;
            // What only this implementation knows about the store, for its manifest.
            java.util.Map<String, String> storeAttributes = new java.util.LinkedHashMap<>();

            CachingService.clearAll();
            ServiceProperties.set(ServiceKeys.DATA_STORE_ROOT, storeRoot.toFile());
            String controller = storeController(inputs, System.getProperty(STORE_CONTROLLER_PROPERTY), Runtime.getRuntime().maxMemory());
            PrimitiveData.selectControllerByName(controller);
            Optional<HeapRecorder> heap = HeapRecorder.start();
            PrimitiveData.start();
            storeAttributes.put(OPEN_CONTROLLER, controller);
            try {
                // Loads run inside the bulk-load bracket; each source's importer in a bracket of its own.
                int i = firstLoad;
                boolean searchIndexStale = false;
                // The stamps the source imports wrote under, new or not: what a source delta export carries.
                java.util.Set<Long> sourceStamps = new java.util.HashSet<>();
                // The release registrations, in the order they arrived (IKE-Network/ike-issues#1304).
                List<Long> releases = arrivals(List.of(), Registry.releaseRegistrations());
                // Each input's checksum, by path: a source's is taken for its registration, and reused.
                java.util.Map<Path, String> checksums = new java.util.HashMap<>();
                while (i < inputs.size()) {
                    if (inputs.get(i).role() == ArtifactInput.Role.SOURCE) {
                        ArtifactInput input = inputs.get(i);
                        java.util.Set<Long> before = stampNids();
                        java.util.Set<Long> base = Registry.releaseRegistrations();
                        ImportedSource imported = importSource(input);
                        // What the writer wrote under, and anything the importer wrote around it.
                        java.util.Set<Long> written = new java.util.HashSet<>(imported.stampsWritten());
                        java.util.Set<Long> created = stampNids();
                        created.removeAll(before);
                        written.addAll(created);
                        Optional<Long> registered = Registry.registerRelease(
                                new Registry.Release(artifact(input), input.resolvedVersion(),
                                        checksums.computeIfAbsent(input.path(), Registry::checksum)),
                                imported.importer(), input.options(), imported.report(), written, base);
                        registered.ifPresent(written::add);
                        loads.add(registered.isPresent() ? imported.summary() : new LoadSummary(
                                imported.summary().artifact() + "; " + NOT_REGISTERED, imported.summary().counts()));
                        sourceStamps.addAll(written);
                        releases = arrivals(releases, Registry.releaseRegistrations());
                        // Past the live-index threshold the load phase stops indexing; the next
                        // bracket resets the policy, so the need is remembered here.
                        searchIndexStale |= EntityService.get().loadPhaseSearchPolicy().recreateRequired();
                        i++;
                        continue;
                    }
                    EntityService.get().beginLoadPhase();
                    try {
                        for (; i < inputs.size() && inputs.get(i).role() != ArtifactInput.Role.SOURCE; i++) {
                            ArtifactInput input = inputs.get(i);
                            EntityCountSummary summary =
                                    new LoadEntitiesFromProtobufFile(input.path().toFile()).compute();
                            loads.add(new LoadSummary(input.path().getFileName().toString(),
                                    new EntityCounts(summary.conceptCount(), summary.semanticCount(),
                                            summary.patternCount(), summary.stampCount())));
                        }
                    } finally {
                        EntityService.get().endLoadPhase();
                    }
                    releases = arrivals(releases, Registry.releaseRegistrations());
                }
                if (searchIndexStale) {
                    recreateSearchIndex();
                }

                // One source's artifact: what its import wrote, before anything is derived from it.
                if (request.sourceDeltaFile().isPresent()) {
                    Path delta = request.sourceDeltaFile().get();
                    EntityCountSummary exported = exportSourceDelta(delta, sourceStamps);
                    Registry.registerExport(delta, "source delta: the versions under the "
                            + sourceStamps.size() + " stamps the source imports wrote under, unclassified",
                            exported.getTotalCount(), java.time.Instant.now());
                }

                // The moments the build names, before Latest, so the run at Latest writes only
                // what differs from the last of them.
                String reasonerName = request.reasonerService().orElse(DEFAULT_REASONER);
                if (request.classify()) {
                    classifyAtMoments(reasonerName,
                            ReasonerMoments.Granularity.named(System.getProperty(REASONER_MOMENTS_PROPERTY)))
                            .describe(storeAttributes);
                }

                // The loaded files carry stated navigation as it stood when they were
                // written; a ledger that re-declares definitions leaves it stale, and the
                // reasoner writes inferred navigation only (IKE-Network/ike-issues#1123).
                StatedNavigationDeriver.derive(Coordinates.View.DefaultView());

                // The live heap with the store loaded, then what the reasoner adds while it holds
                // its model: measured here, so the store says up front what opening it needs.
                heap.ifPresent(HeapRecorder::storeLoaded);
                classification = request.classify()
                        ? Optional.of(classify(reasonerName, Calculators.View.Default(), heap))
                        : Optional.empty();
                heap.flatMap(HeapRecorder::measured).ifPresent(measured -> {
                    storeAttributes.put(LOADED_HEAP_BYTES, Long.toString(measured.loadedHeap()));
                    measured.reasonerHeap().ifPresent(bytes -> storeAttributes.put(REASONER_HEAP_BYTES, Long.toString(bytes)));
                    measured.reasonerHeapUpperBound().ifPresent(bytes ->
                            storeAttributes.put(REASONER_HEAP_UPPER_BYTES, Long.toString(bytes)));
                    LOG.info("Heap measured: {} MB live with the store loaded, {} MB more while the reasoner holds its model"
                                    + " (at most {} MB)",
                            measured.loadedHeap() >> 20,
                            measured.reasonerHeap().map(bytes -> bytes >> 20).map(String::valueOf).orElse("no"),
                            measured.reasonerHeapUpperBound().map(bytes -> bytes >> 20).map(String::valueOf).orElse("no"));
                });
                // The extension's koncepts, read from the whole classified store, so a concept
                // authored under a release's concept keeps its parent's name.
                if (request.konceptsYmlFile().isPresent()) {
                    writeExtensionKoncepts(request.konceptsYmlFile().get(), request.konceptsModules());
                }

                // What the knowledge base is made of, registered in it before it is exported.
                List<Registry.AssemblyInput> assemblyInputs = inputs.stream()
                        .map(input -> new Registry.AssemblyInput(input.role().name(), artifact(input),
                                input.resolvedVersion(),
                                checksums.computeIfAbsent(input.path(), Registry::checksum)))
                        .toList();
                if (Registry.registerAssembly(assemblyInputs, releases, classification.map(ClassificationSummary::service),
                        java.time.Instant.now()).isPresent()) {
                    storeAttributes.put(ASSEMBLY_IDENTITY, Registry.assemblyRegistrationUuid(assemblyInputs).toString());
                }

                // The reasoned-pb export must see the classified store while it is
                // still open: full standalone export, inferred semantics included
                // (IKE-Network/ike-issues#933). Registered after it is written, so the
                // store remembers it; the file itself cannot hold its own checksum.
                if (request.reasonedPbFile().isPresent()) {
                    Path file = request.reasonedPbFile().get();
                    EntityCountSummary exported = exportReasonedPb(file);
                    Registry.registerExport(file, "reasoned: every component, all time, inferred semantics included",
                            exported.getTotalCount(), java.time.Instant.now());
                    reasonedPb = Optional.of(file);
                } else {
                    reasonedPb = Optional.empty();
                }
                // The layout the open store activated, and the entity format it writes.
                storeAttributes.put(STORE_LAYOUT, NidLayout.active().displayName());
                storeAttributes.put(ENTITY_FORMAT, Byte.toString(NidLayout.active().entityFormat()));
                storeAttributes.put(STATED_AXIOM_BYTES, Long.toString(statedAxiomBytes()));
            } finally {
                heap.ifPresent(HeapRecorder::close);
                PrimitiveData.stop();
            }

            Path report = writeEffectiveViewReport(request);

            if (request.installDirectory().isPresent()) {
                Path install = request.installDirectory().get();
                // The browser's preferences (its windows, and the view and edit coordinates a
                // person chose) belong to the person, not the build: kept across the install.
                // Captured change sets the goal has harvested before assembly; the replaced store
                // starts with none.
                Path preferences = install.resolve(PREFERENCES);
                Path keptPreferences = null;
                if (Files.isDirectory(preferences)) {
                    keptPreferences = Files.createTempDirectory("kb-preferences-");
                    copyRecursively(preferences, keptPreferences);
                }
                if (Files.exists(install)) {
                    deleteRecursively(install);
                }
                copyRecursively(storeRoot, install);
                if (keptPreferences != null) {
                    copyRecursively(keptPreferences, install.resolve(PREFERENCES));
                    deleteRecursively(keptPreferences);
                }
            }

            return new AssembleResult(loads, classification, Optional.of(report), reasonedPb, storeAttributes);
        } catch (IOException e) {
            throw new UncheckedIOException("Knowledge-base assembly failed", e);
        }
    }

    /** Every stamp in the store, by nid. */
    private static java.util.Set<Long> stampNids() {
        java.util.Set<Long> nids = java.util.concurrent.ConcurrentHashMap.newKeySet();
        EntityService.get().forEachStampEntity(stamp -> nids.add(stamp.nid()));
        return new java.util.HashSet<>(nids);
    }

    /**
     * Exports what the source imports wrote, and only that: every version under a stamp they
     * wrote under, new or not, unclassified; references to the inputs before them travel by
     * public id.
     */
    private static EntityCountSummary exportSourceDelta(Path file, java.util.Set<Long> sourceStamps) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return new ExportEntitiesToProtobufFile(file.toFile(),
                new TemporalEntityAggregator(Long.MIN_VALUE, Long.MAX_VALUE), sourceStamps::contains).compute();
    }

    /**
     * Writes the koncepts YAML of the store's extension: the concepts and patterns with a
     * version in one of the extension's modules.
     *
     * @param file        the YAML file
     * @param moduleUuids the extension's modules, by UUID
     */
    private static void writeExtensionKoncepts(Path file, java.util.Set<String> moduleUuids) throws IOException {
        java.util.Set<Long> moduleNids = new java.util.HashSet<>();
        for (String uuid : moduleUuids) {
            moduleNids.add(PrimitiveData.nid(dev.ikm.tinkar.common.id.PublicIds.of(java.util.UUID.fromString(uuid))));
        }
        java.util.function.LongPredicate inExtension = nid -> dev.ikm.tinkar.entity.EntityHandle.get(nid).entity()
                .map(entity -> entity.versions().anySatisfy(version ->
                        moduleNids.contains(((dev.ikm.tinkar.entity.EntityVersion) version).stamp().moduleNid())))
                .orElse(false);
        long narrativePatternNid = EntityService.get().nidForPublicId(
                dev.ikm.tinkar.common.id.PublicIds.of(ChronologyStoreExporter.NARRATIVE_PATTERN_UUID));
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, dev.ikm.tinkar.entity.builder.KonceptExtractor.extractYaml(narrativePatternNid, inExtension));
    }

    /**
     * Rebuilds the search index from the store. A source import writes far more semantics than
     * the load phase indexes live, and unlike a protobuf load it does not rebuild the index
     * itself: without this, a browser's search finds only the first few thousand descriptions.
     */
    private static void recreateSearchIndex() {
        Optional<SearchService> search = ServiceLifecycleManager.get().getRunningService(SearchService.class);
        if (search.isEmpty()) {
            return;
        }
        try {
            search.get().recreateIndex().get();
        } catch (Exception e) {
            throw new IllegalStateException("Rebuilding the search index after source imports failed", e);
        }
    }

    /**
     * Writes a source release into the open store with the knowledge importer it names,
     * found on the classpath ({@code dev.ikm.tinkar:importer-api}), on the development view.
     * An importer counts what it wrote, not entities by kind, so the summary names the
     * release, the importer and its counts, and carries no entity counts.
     */
    private static ImportedSource importSource(ArtifactInput input) {
        String importerName = input.importer().orElseThrow();
        dev.ikm.tinkar.importer.KnowledgeImporter importer = KnowledgeImporters.named(importerName);
        // Inside the bulk-load bracket, as a load: outside it every write is indexed and the
        // searcher refreshed, one write at a time, which a release of millions of rows cannot
        // afford. The bracket is not nested; an importer that loads a file midway re-enters it.
        ImportReport report;
        StoreWriter writer = new StoreWriter(Calculators.Stamp.DevelopmentLatest());
        EntityService.get().beginLoadPhase();
        try {
            report = importer.importInto(new ImportSource(input.path(), input.options()), writer);
        } finally {
            EntityService.get().endLoadPhase();
        }
        return new ImportedSource(new LoadSummary(report.sourceVersion() + " via " + importerName + " (written "
                + report.written() + ", versioned " + report.versioned() + ", unchanged " + report.unchanged()
                + ", in " + report.elapsed() + ")", new EntityCounts(0, 0, 0, 0)), report, importer,
                writer.stampsWritten());
    }

    /**
     * A source import: its load summary, its importer's report, the importer that ran, and the
     * stamps its writer wrote under.
     */
    private record ImportedSource(LoadSummary summary, ImportReport report,
                                 dev.ikm.tinkar.importer.KnowledgeImporter importer, java.util.Set<Long> stampsWritten) {
    }

    /** The note a source's load summary carries when the store does not declare the registry. */
    static final String NOT_REGISTERED = "not registered: the starter set does not declare the registry";

    /** The input as it was named: its Maven coordinate as written, otherwise its file name. */
    static String artifact(ArtifactInput input) {
        return input.coordinate().orElseGet(() -> String.valueOf(input.path().getFileName()));
    }

    /**
     * The nids a list holds, in order, followed by those of a set it does not, in nid order.
     *
     * @param arrived the nids so far, in arrival order
     * @param now     the nids the store holds now
     * @return the extended arrival order
     */
    static List<Long> arrivals(List<Long> arrived, java.util.Set<Long> now) {
        List<Long> order = new ArrayList<>(arrived);
        now.stream().filter(nid -> !arrived.contains(nid)).sorted().forEach(order::add);
        return order;
    }

    /**
     * Exports the open, classified store as a full standalone reasoned protobuf — the
     * {@code reasoned-pb} classifier form: every entity across all time, inferred
     * semantics included, via the same temporal-aggregator export Komet's own export
     * controller drives (IKE-Network/ike-issues#933). All time starts at the earliest
     * representable instant, not at the epoch: a loaded file's versions stamped before
     * the epoch are part of the store and belong in its export
     * (IKE-Network/ike-issues#1123).
     *
     * @param file the export file to write
     * @return what was written
     * @throws IOException if the parent directory cannot be created
     */
    static EntityCountSummary exportReasonedPb(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return new ExportEntitiesToProtobufFile(file.toFile(),
                new TemporalEntityAggregator(Long.MIN_VALUE, Long.MAX_VALUE)).compute();
    }

    /**
     * What the stated navigation step and the reasoner did at one moment.
     *
     * @param moment         the moment
     * @param navigation     what the stated navigation step wrote there
     * @param classification what the reasoner classified and wrote there
     * @param reasoning      how the reasoner reasoned there: incrementally, in full, or with nothing changed
     */
    record MomentSummary(ReasonerMoments.Moment moment, StatedNavigationDeriver.Summary navigation,
                         ClassificationSummary classification, MomentReasoner.Reasoning reasoning) {

        /** Whether anything was written at the moment. */
        boolean wroteAnything() {
            return navigation.wroteAnything() || classification.inferredChanges() > 0
                    || classification.navigationChanges() > 0;
        }
    }

    /**
     * What the reasoner did at the moments a build chose, before Latest.
     *
     * @param granularity how fine the moments are that the build chose
     * @param moments     how many moments the granularity gave in the store
     * @param classified  what was done at each moment that was classified, in the order they ran
     */
    record MomentsReport(ReasonerMoments.Granularity granularity, int moments, List<MomentSummary> classified) {

        MomentsReport {
            classified = List.copyOf(classified);
        }

        /** How many moments were passed over, where the starter set cannot be read. */
        int passedOver() {
            return moments - classified.size();
        }

        /** The time of the earliest moment that was classified, when any was. */
        Optional<java.time.Instant> from() {
            return classified.stream().map(summary -> summary.moment().time()).min(Long::compare)
                    .map(java.time.Instant::ofEpochMilli);
        }

        /** The time of the earliest moment that was classified, as the report writes it. */
        Optional<String> fromName() {
            return classified.stream().map(summary -> summary.moment().time()).min(Long::compare)
                    .map(ReasonerMoments::timeName);
        }

        /** The inferred definitions written at the moments. */
        long inferredChanges() {
            return classified.stream().mapToLong(summary -> summary.classification().inferredChanges()).sum();
        }

        /** The inferred navigation semantics written at the moments. */
        long navigationChanges() {
            return classified.stream().mapToLong(summary -> summary.classification().navigationChanges()).sum();
        }

        /** How many moments were reasoned the way given. */
        long reasoned(MomentReasoner.Way way) {
            return classified.stream().filter(summary -> summary.reasoning().way() == way).count();
        }

        /**
         * Puts the report among the store's manifest attributes: the granularity, the moments classified
         * and passed over, and the time of the earliest one classified.
         *
         * @param storeAttributes the attributes the assembly reports for the store's manifest
         */
        void describe(java.util.Map<String, String> storeAttributes) {
            storeAttributes.put(REASONER_MOMENTS, granularity.name());
            storeAttributes.put(REASONER_MOMENTS_CLASSIFIED, Integer.toString(classified.size()));
            storeAttributes.put(REASONER_MOMENTS_PASSED_OVER, Integer.toString(passedOver()));
            fromName().ifPresent(name -> storeAttributes.put(REASONER_MOMENTS_FROM, name));
        }

        /** The report as one line of the build's log. */
        String line() {
            if (moments == 0) {
                return "Reasoner moments (" + granularity.name() + "): no stated definition gives a moment before Latest";
            }
            return "Reasoner ran at " + classified.size() + " of " + moments + " moments (" + granularity.name() + ")"
                    + fromName().map(name -> ", from " + name).orElse("") + "; " + passedOver()
                    + " passed over, where the starter set cannot be read; " + reasoned(MomentReasoner.Way.INCREMENTAL)
                    + " reasoned incrementally, " + reasoned(MomentReasoner.Way.FULL) + " in full and "
                    + reasoned(MomentReasoner.Way.UNCHANGED) + " with nothing changed; " + inferredChanges()
                    + " inferred definitions and " + navigationChanges()
                    + " inferred navigation semantics written at them, so the run at Latest writes only what differs";
        }
    }

    /**
     * Derives the stated navigation and runs the reasoner at each moment of the open store the
     * granularity gives, in the order of {@link ReasonerMoments#of}. Each moment's results are written
     * on its path with its time, and only where they differ from what the view there already
     * reads, so a second run writes nothing. A moment at which the starter set cannot be read
     * ({@link ReasonerMoments#classifiable}) is passed over and counted. Each moment classified, and the count of all of them,
     * is a line of the build's log ({@link #MOMENTS_LOGGER}); with the granularity {@code latest}
     * there is no moment and no line.
     *
     * <p>With the ELK reasoner ({@code ElkSnomedReasonerService}), one reasoner is held from the first
     * moment to the last and reasons incrementally at each, unless the change since the moment
     * before is one only a full classification takes ({@link MomentReasoner}). Another reasoner
     * classifies in full, afresh, at every moment.
     *
     * <p>The stated definitions and navigation are read once, before the first moment, for where
     * they have versions ({@link MomentIndex}). A moment after another on the same path then reads
     * only the definitions with a version on the path since: the stated navigation is kept from
     * the moment before and changed for them ({@link StatedNavigationDeriver.Kept}), and the held
     * reasoner takes its changes from them.
     *
     * @param reasonerName the reasoner service
     * @param granularity  how fine the moments are
     * @return what was done: the moments the granularity gave, and each one that was classified
     */
    static MomentsReport classifyAtMoments(String reasonerName, ReasonerMoments.Granularity granularity) {
        return classifyAtMoments(reasonerName, granularity, true);
    }

    /**
     * As {@link #classifyAtMoments(String, ReasonerMoments.Granularity)}, with the incremental
     * reasoning chosen: off, a fresh reasoner classifies in full at every moment.
     *
     * @param reasonerName the reasoner service
     * @param granularity  how fine the moments are
     * @param incremental  whether the ELK reasoner is held from moment to moment and reasons incrementally
     * @return what was done: the moments the granularity gave, and each one that was classified
     */
    static MomentsReport classifyAtMoments(String reasonerName, ReasonerMoments.Granularity granularity,
                                           boolean incremental) {
        ViewCoordinateRecord latest = Coordinates.View.DefaultView();
        // One pass over the stated definitions and navigation gives the moments, and at each moment
        // the definitions that can read differently than at the moment before on its path.
        Optional<MomentIndex> index = granularity.latestOnly() ? Optional.empty()
                : Optional.of(MomentIndex.read(latest.logicCoordinate().statedAxiomsPatternNid(),
                        KernelPattern.STATED_NAVIGATION_PATTERN.nid()));
        List<ReasonerMoments.Moment> moments = index
                .map(read -> ReasonerMoments.of(granularity, read))
                .orElse(List.of());
        Optional<StatedNavigationDeriver.Kept> navigationKept = index.map(StatedNavigationDeriver.Kept::new);
        Optional<MomentReasoner> held = incremental && reasonerName.equals(DEFAULT_REASONER)
                ? Optional.of(new MomentReasoner(reasonerName, new TrackingCallable<Void>() {
                    @Override
                    protected Void compute() {
                        return null;
                    }
                }, index))
                : Optional.empty();
        MomentReasoner.Reasoning afresh = MomentReasoner.Reasoning.full("a fresh reasoner at every moment");
        List<MomentSummary> summaries = new ArrayList<>();
        for (ReasonerMoments.Moment moment : moments) {
            ViewCoordinateRecord view = moment.view(latest);
            if (!ReasonerMoments.classifiable(view)) {
                continue;
            }
            StatedNavigationDeriver.Summary navigation = navigationKept.orElseThrow().deriveAt(view);
            ViewCalculator calculator = ViewCalculatorWithCache.getCalculator(view);
            ClassificationSummary classification = held
                    .map(reasoner -> reasoner.classifyAt(calculator))
                    .orElseGet(() -> classify(reasonerName, calculator, Optional.empty()));
            MomentReasoner.Reasoning reasoning = held.map(MomentReasoner::lastReasoning).orElse(afresh);
            MOMENTS_LOG.info("Reasoner at {}, {}: {} concepts, {} inferred definitions and {} inferred navigation"
                            + " semantics written, in {} ms", moment, reasoning.describe(),
                    classification.conceptCount(), classification.inferredChanges(),
                    classification.navigationChanges(), classification.elapsedMillis());
            summaries.add(new MomentSummary(moment, navigation, classification, reasoning));
        }
        MomentsReport report = new MomentsReport(granularity, moments.size(), summaries);
        if (!granularity.latestOnly()) {
            MOMENTS_LOG.info(report.line());
        }
        navigationKept.ifPresent(kept -> {
            MOMENTS_LOG.info("Stated navigation kept from the moment before at {} of {} moments",
                    kept.keptMoments(), summaries.size());
            if (kept.checked() > 0) {
                MOMENTS_LOG.info("Kept stated navigation checked against a full derivation at {} moments:"
                        + " {} differences", kept.checked(), kept.differences());
            }
        });
        return report;
    }

    /**
     * Runs the full classification sequence under a view and returns its summary. Derived
     * semantics (inferred axioms and inferred navigation) are written into the open store, on
     * the path and at the time of the view's position.
     *
     * @param reasonerName the reasoner service
     * @param view         the view the stated definitions are read under
     * @param heap         the recorder to mark while the reasoner has its model, when the heap is measured
     * @return what was classified and written
     */
    static ClassificationSummary classify(String reasonerName, ViewCalculator view,
                                          Optional<HeapRecorder> heap) {
        List<ReasonerService> found = new ArrayList<>();
        PluggableService.load(ReasonerService.class).forEach(found::add);
        ReasonerService reasoner = found.stream()
                .filter(candidate -> candidate.getClass().getSimpleName().equals(reasonerName))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Reasoner service \"" + reasonerName
                        + "\" is not on the classpath — found "
                        + found.stream().map(candidate -> candidate.getClass().getSimpleName()).toList()));

        long started = System.currentTimeMillis();
        TrackingCallable<Void> progress = new TrackingCallable<>() {
            @Override
            protected Void compute() {
                return null;
            }
        };
        try {
            reasoner.init(view,
                    KernelPattern.EL_PLUS_PLUS_STATED_AXIOMS_PATTERN,
                    KernelPattern.EL_PLUS_PLUS_INFERRED_AXIOMS_PATTERN);
            reasoner.extractData(progress);
            reasoner.loadData(progress);
            reasoner.computeInferences(progress);
            heap.ifPresent(HeapRecorder::reasonerHolding);
            reasoner.buildNecessaryNormalForm(progress);
            heap.ifPresent(HeapRecorder::reasonerHolding);
            ClassifierResults results = reasoner.writeInferredResults(progress);
            heap.ifPresent(HeapRecorder::reasonerHolding);
            return new ClassificationSummary(reasonerName,
                    results.getClassificationConceptSet().size(),
                    results.getConceptsWithInferredChanges().size(),
                    results.getConceptsWithNavigationChanges().size(),
                    System.currentTimeMillis() - started);
        } catch (Exception e) {
            throw new IllegalStateException("Classification failed in " + reasonerName, e);
        }
    }

    /**
     * Reports the view the assembly ran under — the stated dimensions plus the marker
     * that unresolved dimensions took the engine's default view. Replaced by the fully
     * resolved report when the resolver increment lands.
     */
    private static Path writeEffectiveViewReport(AssembleRequest request) throws IOException {
        Path report = request.storeRoot().toAbsolutePath().getParent()
                .resolve(request.storeRoot().getFileName() + "-effective-view.properties");
        Properties properties = request.view().toProperties("view.");
        properties.setProperty("defaults", "engine default view (resolver: ike-issues#849)");
        try (var out = Files.newOutputStream(report)) {
            properties.store(out, "Effective view of the knowledge-base assembly");
        }
        return report;
    }

    static void unzipInto(Path zip, Path targetRoot) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry entry = in.getNextEntry();
            while (entry != null) {
                Path target = targetRoot.resolve(entry.getName()).normalize();
                if (!target.startsWith(targetRoot)) {
                    throw new IOException("Store seed entry escapes the store root: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                entry = in.getNextEntry();
            }
        }
    }

    static void deleteRecursively(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, target.resolve(source.relativize(file).toString()),
                        StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

}
