package network.ike.knowledge.provider;

import dev.ikm.tinkar.entity.changeset.ComponentTable;
import dev.ikm.tinkar.schema.PublicId;
import dev.ikm.tinkar.schema.StampChronology;
import dev.ikm.tinkar.schema.TinkarMsg;
import network.ike.knowledge.spi.ExportRequest;
import network.ike.knowledge.spi.ExportResult;
import network.ike.knowledge.spi.KnowledgeExporter;
import network.ike.knowledge.spi.KnowledgeServices;
import network.ike.knowledge.spi.ViewSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The exporter end-to-end against the real ledger source and the real in-memory store:
 * discovery through the actual ServiceLoader registration, replay, protobuf export,
 * koncept extraction from the same materialized store, and the wire round-trip of the
 * result — no mocks anywhere.
 *
 * <p>The ledger is the IKE foundation with the example's two concepts and one pattern on
 * it ({@link ExampleLedgerSource}), and this module's tests run with the closure gate
 * enforced, so the replay throws if the set names a component it does not hold: the
 * export is whole.
 *
 * <p>One test method by design: the engine's store lifecycle is JVM-global (a second
 * start after stop reports SHUTDOWN), which is exactly why production invocations run
 * one fork per goal. The test mirrors that: one lifecycle, everything verified inside
 * it.
 */
class ChronologyStoreExporterTest {

    @Test
    @DisplayName("Discovery, export, koncept extraction, and the result wire round-trip — one real lifecycle")
    void exportEndToEnd(@TempDir Path tempDir) throws Exception {
        KnowledgeExporter exporter = KnowledgeServices.select(KnowledgeExporter.class, Optional.empty());
        assertThat(exporter).isInstanceOf(ChronologyStoreExporter.class);

        Path changeSet = tempDir.resolve("example-changeset.zip");
        Path koncepts = tempDir.resolve("example-koncepts.yml");
        ExportRequest request = new ExportRequest(changeSet, Optional.of(koncepts),
                Optional.of(ExampleLedgerSource.class.getName()), ViewSpec.empty());

        // Through the same codec bridge the forked bootstrap uses.
        ExportResult result = exporter.execute(exporter.requestFromProperties(request.toProperties()));

        assertThat(result.outputFile()).isEqualTo(changeSet);
        assertThat(Files.size(changeSet)).isPositive();

        // The counts are the records the file holds: the foundation's, and the example's two
        // concepts, one pattern and one declared stamp, with its descriptions, dialects and
        // axioms as semantics.
        List<TinkarMsg> records = ExportRecords.read(changeSet);
        long time = Instant.parse(ExampleLedgerSource.EXAMPLE_TIME).toEpochMilli();
        List<PublicId> exampleStamps = records.stream()
                .filter(TinkarMsg::hasStampChronology).map(TinkarMsg::getStampChronology)
                .filter(stamp -> stamp.getFirstStampVersion().getTime() == time)
                .map(StampChronology::getPublicId)
                .toList();
        assertThat(exampleStamps).as("the example's one stamp").hasSize(1);
        Predicate<PublicId> example = refersTo(changeSet, exampleStamps.getFirst());

        long concepts = count(records, TinkarMsg::hasConceptChronology);
        long patterns = count(records, TinkarMsg::hasPatternChronology);
        long semantics = count(records, TinkarMsg::hasSemanticChronology);
        long stamps = count(records, TinkarMsg::hasStampChronology);
        assertThat(result.counts().concepts()).isEqualTo(concepts);
        assertThat(result.counts().patterns()).isEqualTo(patterns);
        assertThat(result.counts().semantics()).isEqualTo(semantics);
        assertThat(result.counts().stamps()).isEqualTo(stamps);

        long exampleConcepts = count(records, record -> record.hasConceptChronology()
                && record.getConceptChronology().getConceptVersionsList().stream()
                .anyMatch(version -> example.test(version.getStampChronologyPublicId())));
        long examplePatterns = count(records, record -> record.hasPatternChronology()
                && record.getPatternChronology().getPatternVersionsList().stream()
                .anyMatch(version -> example.test(version.getStampChronologyPublicId())));
        long exampleSemantics = count(records, record -> record.hasSemanticChronology()
                && record.getSemanticChronology().getSemanticVersionsList().stream()
                .anyMatch(version -> example.test(version.getStampChronologyPublicId())));
        assertThat(exampleConcepts).as("the example's concepts").isEqualTo(2);
        assertThat(examplePatterns).as("the example's pattern").isEqualTo(1);
        assertThat(exampleSemantics).as("the example's semantics").isGreaterThanOrEqualTo(6);
        // The rest is the foundation the example names.
        assertThat(concepts - exampleConcepts).as("the foundation's concepts").isPositive();
        assertThat(patterns - examplePatterns).as("the foundation's patterns").isPositive();
        assertThat(stamps - 1).as("the foundation's stamps").isPositive();

        String yaml = Files.readString(koncepts);
        assertThat(yaml).contains("Example root");
        assertThat(yaml).contains("Example child");
        assertThat(yaml).contains("Example membership pattern");
        // The child's broader identifiers include the in-set parent.
        assertThat(yaml).contains("broader");

        assertThat(ExportResult.fromProperties(exporter.resultToProperties(result))).isEqualTo(result);
    }

    private static long count(List<TinkarMsg> records, Predicate<TinkarMsg> which) {
        return records.stream().filter(which).count();
    }

    /**
     * Whether a reference in the export names the component whose own public id is given: by
     * its UUIDs, or, in format 3, by its sequence in the change set's component table, as a
     * version names its stamp.
     */
    private static Predicate<PublicId> refersTo(Path export, PublicId own) throws IOException {
        UUID uuid = ComponentTable.uuids(own.getUuidBitsList())[0];
        Set<Integer> sequences = new HashSet<>();
        try (ZipFile zip = new ZipFile(export.toFile())) {
            ComponentTable.forEach(zip, component -> {
                if (Arrays.asList(component.uuids()).contains(uuid)) {
                    sequences.add(component.sequence());
                }
            });
        }
        assertThat(sequences).as("the component table names %s once", uuid).hasSize(1);
        return reference -> reference.equals(own)
                || (reference.hasSequence() && sequences.contains(reference.getSequence()));
    }
}
