package network.ike.knowledge.provider;

import network.ike.foundation.ike.bindings.IkeConcept;
import network.ike.foundation.ike.terms.IkeSource;
import dev.ikm.tinkar.terms.KernelConcept;
import dev.ikm.tinkar.entity.builder.ActiveStamp;
import dev.ikm.tinkar.entity.builder.KnowledgeSet;
import dev.ikm.tinkar.entity.builder.KnowledgeSetSource;
import dev.ikm.tinkar.entity.builder.Stamp;

/**
 * A real, minimal ledger source for the provider's end-to-end tests (the house rule:
 * no mocks — the export path runs against a real composed session in a real store).
 * Two concepts and one membership pattern under one declared stamp, on the IKE
 * foundation they name.
 *
 * <p>The foundation composes first, as the starter set's own export composes it
 * ({@link IkeSource}), and the example's content joins the same set. The exporter
 * replays the set into an empty store and writes it as a whole change set, so the set
 * must hold every component its content names: without the foundation, the example's
 * stamp dimensions, description and axiom patterns and its parent were references to
 * components the export did not carry (IKE-Network/ike-issues#937).
 */
public final class ExampleLedgerSource implements KnowledgeSetSource {

    /** When the example's content was authored: the time of its one stamp. */
    static final String EXAMPLE_TIME = "2026-07-11T00:00:00Z";

    /** Creates the source (ServiceLoader requirement). */
    public ExampleLedgerSource() {
    }

    @Override
    public KnowledgeSet compose() {
        KnowledgeSet set = new IkeSource().compose();

        ActiveStamp inception = Stamp.active(EXAMPLE_TIME,
                KernelConcept.USER, IkeConcept.DEVELOPMENT_MODULE, KernelConcept.DEVELOPMENT_PATH);

        set.concept("Example root (Example)").at(inception)
                .synonym("Example root")
                .definition("Root concept of the provider's end-to-end test set.")
                .isA(IkeConcept.MODEL_CONCEPT);

        set.concept("Example child (Example)").at(inception)
                .synonym("Example child")
                .isA(set.conceptRef("Example root (Example)"));

        set.pattern("Example membership pattern (Example)").at(inception)
                .meaning(IkeConcept.MODEL_CONCEPT).purpose(IkeConcept.MEMBERSHIP_SEMANTIC)
                .synonym("Example membership");

        return set;
    }
}
