package com.finaxis.platform.accounting.domain

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Whether a chart template is offered, matching `chk_chart_template_status` (`V73`). */
enum class ChartTemplateStatus {
    /** Offered to tenants of its pack from its effective date. */
    ACTIVE,

    /** Kept for the adoptions that used it, and offered no more. */
    RETIRED,
}

/**
 * A chart of accounts a pack offers a new tenant (ADR 0061 D8): global reference data keyed to
 * the pack, written by migrations only.
 */
data class ChartTemplate(
    val id: UUID,
    val packId: UUID,
    val code: String,
    val versionNumber: Int,
    val name: String,
    val status: ChartTemplateStatus,
    val effectiveFrom: LocalDate,
)

/**
 * One account of a template. [names] is keyed by language code; [classifications] is scheme to
 * statement code to line code, resolved to the line in force when the template is adopted.
 */
data class ChartTemplateAccount(
    val accountCode: String,
    val parentCode: String?,
    val accountClass: AccountClass,
    val usage: AccountUsage,
    val isContraAccount: Boolean,
    val manualPostingAllowed: Boolean,
    val isMonetary: Boolean,
    val controlSubledgerKind: ControlSubledgerKind?,
    val designation: GlAccountDesignation?,
    val balanceWatch: BalanceWatchKind?,
    val names: Map<String, String>,
    val classifications: Map<ClassificationScheme, Map<String, String>>,
    val sortOrder: Int,
)

/** The adoption's states, matching `chk_chart_template_adoption_status` (`V73`). */
enum class ChartTemplateAdoptionStatus {
    /** Requested and awaiting a second person. */
    PENDING_APPROVAL,

    /** Approved: every account of the template exists and is `ACTIVE`. */
    APPROVED,

    /** Refused by the second person, with a reason. Terminal. */
    REJECTED,

    /** Withdrawn by its maker. Terminal. */
    WITHDRAWN,
}

/** The state changes of an adoption, each from `PENDING_APPROVAL`. */
enum class ChartTemplateAdoptionTransition {
    /** The second person's approval, which creates the chart. */
    APPROVE,

    /** The second person's refusal. */
    REJECT,

    /** The maker's own withdrawal. */
    WITHDRAW,
}

/** An adoption as the transition executor sees it. */
class ChartTemplateAdoptionAggregate(
    val adoptionId: UUID,
    initialStatus: ChartTemplateAdoptionStatus,
) : Transitionable<ChartTemplateAdoptionStatus> {
    override val aggregateId: String = adoptionId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: ChartTemplateAdoptionStatus = initialStatus
        private set

    override fun transitionTo(state: ChartTemplateAdoptionStatus) {
        this.state = state
    }

    /** Identifies adoption rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "CHART_TEMPLATE_ADOPTION"
    }
}

/** The adoption state machine: a request is decided or withdrawn once. */
object ChartTemplateAdoptionLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH:
        TransitionGraph<
            ChartTemplateAdoptionStatus,
            ChartTemplateAdoptionTransition,
            ChartTemplateAdoptionAggregate,
        > =
        TransitionGraph(
            listOf(
                definition(
                    ChartTemplateAdoptionTransition.APPROVE,
                    ChartTemplateAdoptionStatus.APPROVED,
                ),
                definition(
                    ChartTemplateAdoptionTransition.REJECT,
                    ChartTemplateAdoptionStatus.REJECTED,
                ),
                definition(
                    ChartTemplateAdoptionTransition.WITHDRAW,
                    ChartTemplateAdoptionStatus.WITHDRAWN,
                ),
            ),
        )

    private fun definition(
        transition: ChartTemplateAdoptionTransition,
        to: ChartTemplateAdoptionStatus,
    ) = TransitionDefinition<
        ChartTemplateAdoptionStatus,
        ChartTemplateAdoptionTransition,
        ChartTemplateAdoptionAggregate,
    >(
        transition = transition,
        from = ChartTemplateAdoptionStatus.PENDING_APPROVAL,
        to = to,
    )
}

/**
 * One tenant's request to adopt a template (ADR 0061 B8). [createdBy] is the maker;
 * [accountCount] is set only when approved.
 */
data class ChartTemplateAdoption(
    val id: UUID,
    val organisationId: UUID,
    val chartTemplateId: UUID,
    val languageCode: String,
    val accountCount: Int?,
    val status: ChartTemplateAdoptionStatus,
    val statusReason: String?,
    val createdBy: UUID,
    val createdAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val rowVersion: Long,
)
