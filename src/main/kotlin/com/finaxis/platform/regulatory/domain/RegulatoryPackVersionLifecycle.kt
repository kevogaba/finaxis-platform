package com.finaxis.platform.regulatory.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.util.UUID

/**
 * The named state changes a pack version can undergo (#509, ADR 0060 W1). Each is audited as
 * `regulatory_pack_version.<name>` and logged as one row of the version's transition log.
 */
enum class RegulatoryPackVersionTransition {
    /** Creates the version as a `DRAFT` (the creation row, `DRAFT` to `DRAFT`). The maker's act. */
    PROPOSE,

    /** Replaces a `DRAFT`'s parameters with a new revision: the maker's act, `DRAFT` to `DRAFT`. */
    AMEND,

    /** Draft to awaiting a checker, recording the content digest. The maker's act. */
    SUBMIT,

    /** Draft to cancelled, by its author. Terminal; a pending version is returned first. */
    WITHDRAW,

    /** Awaiting a checker back to draft, with the checker's reason. The checker's act. */
    RETURN,

    /** Awaiting a checker to rejected, with a reason. Terminal. The checker's act. */
    REJECT,

    /** Awaiting a checker to approved, once every check passes. The checker's act. */
    APPROVE,

    /** Approved to superseded, when a successor is approved to take over its dates. */
    SUPERSEDE,
}

/**
 * A [RegulatoryPackVersion] as the transition executor sees it. Like the GL account aggregate it
 * carries no tenant: the regulatory catalogue is platform-wide, and the log's organisation is
 * supplied by the caller.
 */
class RegulatoryPackVersionAggregate(
    val versionId: UUID,
    initialStatus: RegulatoryPackVersionStatus,
) : Transitionable<RegulatoryPackVersionStatus> {
    override val aggregateId: String = versionId.toString()

    override val aggregateType: String = RegulatoryPackVersion.AGGREGATE_TYPE

    override var state: RegulatoryPackVersionStatus = initialStatus
        private set

    override fun transitionTo(state: RegulatoryPackVersionStatus) {
        this.state = state
    }
}

/**
 * The pack-version state machine (ADR 0060 W1): eight transitions over the six states
 * `chk_regulatory_pack_version_status` accepts. `PROPOSE` and `AMEND` are declared `DRAFT` to
 * `DRAFT` so that the creation and each amendment are rows of the log, as the ERD lists them.
 *
 * `REJECTED`, `CANCELLED` and `SUPERSEDED` are terminal. A rejected or cancelled version frees its
 * number for nothing: `uq_regulatory_pack_version_number` keeps it, so the next proposal takes the
 * following number. The graph has no edge from `APPROVED` other than supersession: an approved
 * version's content is immutable through the application (decision L).
 *
 * No `eventFactories`: nothing outside regulatory consumes a version's state change yet, and the
 * bindings that will (#512) read the approved row, not an event.
 */
object RegulatoryPackVersionLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH:
        TransitionGraph<
            RegulatoryPackVersionStatus,
            RegulatoryPackVersionTransition,
            RegulatoryPackVersionAggregate,
        > =
        TransitionGraph(
            listOf(
                definition(
                    RegulatoryPackVersionTransition.PROPOSE,
                    RegulatoryPackVersionStatus.DRAFT,
                    RegulatoryPackVersionStatus.DRAFT,
                ),
                definition(
                    RegulatoryPackVersionTransition.AMEND,
                    RegulatoryPackVersionStatus.DRAFT,
                    RegulatoryPackVersionStatus.DRAFT,
                ),
                definition(
                    RegulatoryPackVersionTransition.SUBMIT,
                    RegulatoryPackVersionStatus.DRAFT,
                    RegulatoryPackVersionStatus.PENDING_APPROVAL,
                ),
                definition(
                    RegulatoryPackVersionTransition.WITHDRAW,
                    RegulatoryPackVersionStatus.DRAFT,
                    RegulatoryPackVersionStatus.CANCELLED,
                ),
                definition(
                    RegulatoryPackVersionTransition.RETURN,
                    RegulatoryPackVersionStatus.PENDING_APPROVAL,
                    RegulatoryPackVersionStatus.DRAFT,
                ),
                definition(
                    RegulatoryPackVersionTransition.REJECT,
                    RegulatoryPackVersionStatus.PENDING_APPROVAL,
                    RegulatoryPackVersionStatus.REJECTED,
                ),
                definition(
                    RegulatoryPackVersionTransition.APPROVE,
                    RegulatoryPackVersionStatus.PENDING_APPROVAL,
                    RegulatoryPackVersionStatus.APPROVED,
                ),
                definition(
                    RegulatoryPackVersionTransition.SUPERSEDE,
                    RegulatoryPackVersionStatus.APPROVED,
                    RegulatoryPackVersionStatus.SUPERSEDED,
                ),
            ),
        )

    private fun definition(
        transition: RegulatoryPackVersionTransition,
        from: RegulatoryPackVersionStatus,
        to: RegulatoryPackVersionStatus,
    ) = TransitionDefinition<
        RegulatoryPackVersionStatus,
        RegulatoryPackVersionTransition,
        RegulatoryPackVersionAggregate,
    >(
        transition = transition,
        from = from,
        to = to,
    )
}
