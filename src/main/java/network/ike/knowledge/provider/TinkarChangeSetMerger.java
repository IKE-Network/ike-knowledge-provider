/*
 * Copyright © 2026 IKE Network (support@ike.network)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package network.ike.knowledge.provider;

import dev.ikm.tinkar.common.service.CachingService;
import dev.ikm.tinkar.common.service.DiagnosticText;
import dev.ikm.tinkar.common.service.EntityCountSummary;
import dev.ikm.tinkar.common.service.PrimitiveData;
import dev.ikm.tinkar.common.service.ServiceKeys;
import dev.ikm.tinkar.common.service.ServiceProperties;
import dev.ikm.tinkar.entity.aggregator.TemporalEntityAggregator;
import dev.ikm.tinkar.entity.changeset.ChangeSetVerification;
import dev.ikm.tinkar.entity.export.ExportEntitiesToProtobufFile;
import dev.ikm.tinkar.entity.load.LoadEntitiesFromProtobufFile;
import dev.ikm.tinkar.entity.transaction.PendingWork;
import network.ike.knowledge.spi.ChangeSetMerger;
import network.ike.knowledge.spi.ChangeSetReport;
import network.ike.knowledge.spi.ChangeSetRequest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The chronology-store {@link ChangeSetMerger}: verifies each change set against its format,
 * loads them all into an ephemeral store, where an entity in several of them merges into one
 * with every version kept, and exports the store, from the beginning of time, as one change
 * set in the current format. The change sets need no base: what they reference but do not
 * carry is written by public id, as each of them writes it.
 *
 * <p>The merged change set is content, so it carries no pending work. A version it would keep
 * under a stamp that no change set commits refuses the merge: a session that authored it and
 * never published it, whose transaction record the module filter leaves out, would otherwise
 * ship it with no owner. The report names each such component and the change set that brought
 * it; the work is published or discarded in the knowledge base it was authored in, and the
 * build run again. A stamp committed by a later session is not pending: the merge sees every
 * session at once. A pending stamp with nothing written under it is left out.
 */
public final class TinkarChangeSetMerger implements ChangeSetMerger {

    /** Creates the provider (ServiceLoader requirement). */
    public TinkarChangeSetMerger() {
    }

    @Override
    public ChangeSetReport merge(ChangeSetRequest request) {
        Path target = request.requireTarget("ike:changeset-merge");
        List<Path> changeSets = changeSets(request.changeSet());
        List<String> lines = new ArrayList<>();
        boolean verified = true;
        for (Path changeSet : changeSets) {
            ChangeSetVerification.Verification verification =
                    TinkarChangeSetTools.call(new ChangeSetVerification(changeSet.toFile()));
            lines.add((verification.ok() ? "verified " : "error: failed verification ") + changeSet.getFileName());
            if (!verification.ok()) {
                verified = false;
                for (String line : verification.text().strip().split("\\R")) {
                    lines.add("  " + line);
                }
            }
        }
        if (!verified) {
            return new ChangeSetReport(false, "Not merged: a change set failed verification", lines);
        }
        try {
            Files.createDirectories(target.toAbsolutePath().getParent());
            Path storeRoot = Files.createTempDirectory("ike-changeset-merge");
            CachingService.clearAll();
            ServiceProperties.set(ServiceKeys.DATA_STORE_ROOT, storeRoot.toFile());
            PrimitiveData.selectControllerByName("Load Memory-Only 64-bit Store");
            PrimitiveData.start();
            try {
                // The change set that first brought each uncommitted stamp, for the report.
                java.util.Map<Long, String> broughtBy = new java.util.concurrent.ConcurrentHashMap<>();
                for (Path changeSet : changeSets) {
                    new LoadEntitiesFromProtobufFile(changeSet.toFile()).compute();
                    String name = changeSet.getFileName().toString();
                    PendingWork.forEachUncommittedStamp(dev.ikm.tinkar.entity.EntityService.get(),
                            stamp -> broughtBy.putIfAbsent(stamp.nid(), name));
                }
                // With modules, only the versions stamped in them: the extension's content, not
                // what a browser wrote on its own in the same session.
                java.util.function.LongPredicate keep = null;
                java.util.Set<Long> moduleNids = new java.util.HashSet<>();
                if (!request.modules().isEmpty()) {
                    for (String uuid : request.modules()) {
                        // A module none of the change sets holds stamps nothing, so it keeps nothing;
                        // looking it up must not mint it, which a store keyed by pattern refuses.
                        dev.ikm.tinkar.common.id.PublicId module = dev.ikm.tinkar.common.id.PublicIds.of(java.util.UUID.fromString(uuid));
                        if (PrimitiveData.get().hasPublicId(module)) {
                            moduleNids.add(PrimitiveData.nid(module));
                        }
                    }
                    keep = stampNid -> dev.ikm.tinkar.entity.EntityService.get().getStamp(stampNid)
                            .map(stamp -> moduleNids.contains(stamp.moduleNid())).orElse(false);
                    lines.add("keeping only versions in modules " + new java.util.TreeSet<>(request.modules()));
                }
                List<PendingWork.Pending> pending = PendingWork.find(dev.ikm.tinkar.entity.EntityService.get(),
                        stamp -> request.modules().isEmpty() || moduleNids.contains(stamp.moduleNid()));
                ChangeSetReport refused = refusePending(pending, broughtBy, lines);
                if (refused != null) {
                    return refused;
                }
                if (!pending.isEmpty()) {
                    // Only pending stamps with nothing written under them are left: they carry nothing.
                    java.util.Set<Long> unused = new java.util.HashSet<>();
                    pending.forEach(work -> unused.add(work.stamp().nid()));
                    java.util.function.LongPredicate kept = keep == null ? stampNid -> true : keep;
                    keep = stampNid -> !unused.contains(stampNid) && kept.test(stampNid);
                    lines.add("left out " + unused.size() + " uncommitted stamp(s) with nothing written under them");
                }
                EntityCountSummary summary = new ExportEntitiesToProtobufFile(target.toFile(),
                        new TemporalEntityAggregator(Long.MIN_VALUE, Long.MAX_VALUE), keep).compute();
                return new ChangeSetReport(true, "Merged " + changeSets.size() + " change set(s) into "
                        + target.getFileName() + ": " + summary.conceptCount() + " concepts, "
                        + summary.semanticCount() + " semantics, " + summary.patternCount() + " patterns, "
                        + summary.stampCount() + " stamps", lines);
            } finally {
                PrimitiveData.stop();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Merging change sets into " + target + " failed", e);
        }
    }

    /**
     * The refusal when a version the merge would keep is pending: written under a stamp no change
     * set commits. The components are named by the concept or pattern they are on, with how many
     * there are, the stamps' authors, and the change sets that brought them.
     *
     * @param pending   the uncommitted stamps the merge would keep, with what is written under each
     * @param broughtBy the change set that first brought each uncommitted stamp, by stamp nid
     * @param lines     the report's lines so far, to which the refusal's are added
     * @return the refusal; null when no kept version is pending
     */
    static ChangeSetReport refusePending(List<PendingWork.Pending> pending, java.util.Map<Long, String> broughtBy,
                                         List<String> lines) {
        record On(java.util.Set<Long> components, java.util.Set<Long> authors, java.util.Set<String> changeSets) {
        }
        java.util.Map<Long, On> byTop = new java.util.LinkedHashMap<>();
        int components = 0;
        for (PendingWork.Pending work : pending) {
            for (long componentNid : work.componentNids()) {
                components++;
                On on = byTop.computeIfAbsent(topOf(componentNid), _ -> new On(new java.util.HashSet<>(),
                        new java.util.LinkedHashSet<>(), new java.util.TreeSet<>()));
                on.components().add(componentNid);
                on.authors().add(work.stamp().authorNid());
                on.changeSets().add(broughtBy.getOrDefault(work.stamp().nid(), "an unknown change set"));
            }
        }
        if (components == 0) {
            return null;
        }
        byTop.forEach((top, on) -> {
            StringBuilder authors = new StringBuilder();
            on.authors().forEach(author -> authors.append(authors.isEmpty() ? "" : ", ").append(name(author)));
            lines.add("error: " + name(top) + " carries pending work, never committed: " + on.components().size()
                    + " component(s) on it, by " + authors + ", from " + String.join(", ", on.changeSets()));
        });
        return new ChangeSetReport(false, "Not merged: " + components + " component(s) carry pending work that was"
                + " never committed. Open the knowledge base it was authored in, publish or discard it under"
                + " Unpublished changes, close Komet, and build again.", lines);
    }

    /** The concept or pattern a component is on: itself, or what the semantics it is on lead up to. */
    private static long topOf(long nid) {
        long at = nid;
        for (int depth = 0; depth < 64; depth++) {
            Object found = dev.ikm.tinkar.entity.EntityService.get().getChronology(at).orElse(null);
            if (!(found instanceof dev.ikm.tinkar.entity.SemanticEntity<?> semantic)) {
                return at;
            }
            at = semantic.referencedComponentNid();
        }
        return at;
    }

    /**
     * A component's name for the report: its fully qualified name (or else its regular name), read
     * from its description semantics in the merge's own store, which has no language coordinate to
     * ask; otherwise what {@link DiagnosticText} gives, which is its UUIDs.
     */
    private static String name(long nid) {
        String uuids = DiagnosticText.component(nid);
        dev.ikm.tinkar.common.service.PrimitiveDataService data = PrimitiveData.get();
        if (!data.hasPublicId(dev.ikm.tinkar.terms.KernelPattern.DESCRIPTION_PATTERN.publicId())) {
            return uuids;
        }
        long fullyQualified = data.hasPublicId(dev.ikm.tinkar.terms.KernelConcept.FULLY_QUALIFIED_NAME_DESCRIPTION_TYPE.publicId())
                ? dev.ikm.tinkar.terms.KernelConcept.FULLY_QUALIFIED_NAME_DESCRIPTION_TYPE.nid() : 0;
        long regular = data.hasPublicId(dev.ikm.tinkar.terms.KernelConcept.REGULAR_NAME_DESCRIPTION_TYPE.publicId())
                ? dev.ikm.tinkar.terms.KernelConcept.REGULAR_NAME_DESCRIPTION_TYPE.nid() : 0;
        String[] names = new String[2];
        dev.ikm.tinkar.entity.EntityService.get().forEachSemanticForComponentOfPattern(nid,
                dev.ikm.tinkar.terms.KernelPattern.DESCRIPTION_PATTERN.nid(), semantic -> {
                    dev.ikm.tinkar.entity.SemanticEntityVersion latest = null;
                    for (Object object : semantic.versions()) {
                        dev.ikm.tinkar.entity.SemanticEntityVersion version = (dev.ikm.tinkar.entity.SemanticEntityVersion) object;
                        if (latest == null || version.stamp().time() > latest.stamp().time()) {
                            latest = version;
                        }
                    }
                    // The description pattern's fields: language, text, case significance, description type.
                    if (latest == null || latest.fieldValues().size() < 4
                            || !(latest.fieldValues().get(1) instanceof String text)
                            || !(latest.fieldValues().get(3) instanceof dev.ikm.tinkar.terms.EntityFacade type)) {
                        return;
                    }
                    if (type.nid() == fullyQualified && names[0] == null) {
                        names[0] = text;
                    } else if (type.nid() == regular && names[1] == null) {
                        names[1] = text;
                    }
                });
        String text = names[0] != null ? names[0] : names[1];
        return text == null ? uuids : "\"" + text + "\" (" + uuids.replaceFirst("^UUIDs? ", "") + ")";
    }

    /** The change sets a request names: the file, or every zip in the directory in name order. */
    private static List<Path> changeSets(Path source) {
        if (!Files.isDirectory(source)) {
            return List.of(source);
        }
        try (Stream<Path> list = Files.list(source)) {
            return list.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".zip"))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Listing change sets in " + source, e);
        }
    }
}
