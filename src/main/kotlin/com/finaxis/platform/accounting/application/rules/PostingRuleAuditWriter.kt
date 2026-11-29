package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionTransition
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Writes the audit rows of posting-rule operations, all through [AccountingAuditCommands].
 *
 * A rule's lifecycle is the transition log's: each version transition has its own row there, and
 * the audit row exists only for what an auditor must find without reading it. Approval and
 * retirement both change what a product module will post and are `CRITICAL`; creating a rule or a
 * version and cancelling a draft are `HIGH` (cancellation can withdraw another administrator's
 * work); submission and rejection move a draft that has never governed anything and write nothing.
 *
 * The reason is free text that already sits in the version's transition log, which
 * `posting_rule.view` gates; the audit row is read by every `audit.view` holder and kept for seven
 * years, so it carries the reason's length and not its text (#366).
 */
@Component
class PostingRuleAuditWriter(
    private val auditService: AuditService,
) {
    /** Records that a rule was created. */
    fun ruleCreated(
        organisationId: UUID,
        actorId: UUID,
        ruleId: UUID,
    ) = record(organisationId, actorId, AccountingAuditActions.POSTING_RULE_CREATE, ruleId)

    /** Records that a draft version was created. */
    fun versionCreated(
        organisationId: UUID,
        actorId: UUID,
        versionId: UUID,
    ) = record(
        organisationId,
        actorId,
        AccountingAuditActions.POSTING_RULE_CREATE_VERSION,
        versionId,
    )

    /**
     * Records [transition] of [version], when it is one an auditor must find: approval, retirement
     * and cancellation.
     *
     * An approval also carries what an auditor needs to see what was activated and when it takes
     * effect without reading a transition log (#365, RUL-17): the rule and version number and the
     * `effective_from` date, all identifiers, a date and a count.
     */
    fun transitioned(
        organisationId: UUID,
        actorId: UUID,
        transition: PostingRuleVersionTransition,
        version: PostingRuleVersion,
        reason: String?,
    ) {
        val action =
            when (transition) {
                PostingRuleVersionTransition.APPROVE -> {
                    AccountingAuditActions.POSTING_RULE_APPROVE
                }

                PostingRuleVersionTransition.RETIRE -> {
                    AccountingAuditActions.POSTING_RULE_RETIRE
                }

                PostingRuleVersionTransition.CANCEL -> {
                    AccountingAuditActions.POSTING_RULE_CANCEL_VERSION
                }

                else -> {
                    return
                }
            }
        val facts =
            AccountingAuditCommands.reasonLength(reason) +
                if (transition == PostingRuleVersionTransition.APPROVE) {
                    mapOf(
                        AccountingAuditCommands.EFFECTIVE_FROM to version.effectiveFrom.toString(),
                        AccountingAuditCommands.POSTING_RULE_ID to version.ruleId.toString(),
                        AccountingAuditCommands.VERSION_NUMBER to version.versionNumber,
                    )
                } else {
                    emptyMap()
                }
        record(organisationId, actorId, action, version.id, facts)
    }

    private fun record(
        organisationId: UUID,
        actorId: UUID,
        action: String,
        resourceId: UUID,
        facts: Map<String, Any?> = emptyMap(),
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = actorId,
                organisationId = organisationId,
                action = action,
                resourceType = RESOURCE_TYPE,
                resourceId = resourceId,
                severity =
                    if (action in CRITICAL_ACTIONS) AuditSeverity.CRITICAL else AuditSeverity.HIGH,
                facts = facts,
            ),
        )
    }

    /** The audit resource type of a posting rule and its versions. */
    companion object {
        /** The audit resource type of a posting rule and its versions. */
        const val RESOURCE_TYPE = "POSTING_RULE"

        /** The transitions an auditor must be able to find without reading a transition log. */
        val CRITICAL_ACTIONS =
            setOf(
                AccountingAuditActions.POSTING_RULE_APPROVE,
                AccountingAuditActions.POSTING_RULE_RETIRE,
            )
    }
}
