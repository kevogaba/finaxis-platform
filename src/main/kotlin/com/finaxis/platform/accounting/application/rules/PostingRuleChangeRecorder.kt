package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records posting-rule creation, draft amendment and lifecycle transitions in the configuration
 * change log (#504, ADR 0060 D9; ERD "Writing a change row").
 *
 * A version's legs are one row, not one per leg (ERD "Writing a change row", decision C):
 * `table_affected = posting_rule_leg`, `column_affected = legs`. They are deleted and re-inserted
 * on every amendment and have no stable identity, so the ordered leg set is the configuration.
 * Each leg is keyed by its physical column name, in leg-number order. The rule's name and
 * description and the legs' narratives are configuration and are stored in clear (ERD "Writing a
 * change row", decision B); no value here is masked. `approved_by` is set only on an approval and
 * on the `SUPERSEDE` it causes (ERD "Writing a change row", decision E).
 *
 * Every call joins the caller's transaction through [ConfigurationChangeRecorder] (`MANDATORY`),
 * so a row commits or rolls back with the write it describes. A change with no differing column
 * writes nothing: the recorder skips an empty change.
 */
@Component
class PostingRuleChangeRecorder(
    private val recorder: ConfigurationChangeRecorder,
) {
    /** Records the rule's stored columns as added; a `null` column has no value to record. */
    fun ruleCreated(
        actorId: UUID,
        rule: PostingRule,
    ) {
        record(
            target = Target(rule.organisationId, RULE_ENTITY, rule.id, RULE_TABLE),
            actorId = actorId,
            columns =
                added(
                    "rule_code" to rule.code,
                    "rule_name" to rule.name,
                    "description" to rule.description,
                    "event_code" to rule.selector.eventCode,
                    "product_class" to rule.selector.productClass,
                    "currency_code" to rule.selector.currencyCode,
                ),
        )
    }

    /**
     * Records a new version's stored columns as added, then its leg set as one `legs` row. A
     * version is created with no effective-to, so that column is absent.
     */
    fun versionCreated(
        actorId: UUID,
        version: PostingRuleVersion,
        legs: List<PostingRuleLeg>,
    ) {
        record(
            target = Target(version.organisationId, VERSION_ENTITY, version.id, VERSION_TABLE),
            actorId = actorId,
            columns =
                added(
                    "posting_rule_id" to version.ruleId,
                    "version_number" to version.versionNumber,
                    "status" to version.status,
                    "effective_from" to version.effectiveFrom,
                    "effective_to" to version.effectiveTo,
                    "description" to version.description,
                ),
        )
        record(
            target = Target(version.organisationId, VERSION_ENTITY, version.id, LEG_TABLE),
            actorId = actorId,
            columns = listOf(ColumnChange.added(LEGS_COLUMN, legsValue(legs))),
        )
    }

    /**
     * Records the columns and the leg set that a draft amendment changed. An amendment that
     * changes nothing writes nothing, because each column is recorded only when its normalised
     * value differs.
     */
    fun draftAmended(
        actorId: UUID,
        before: PostingRuleVersion,
        beforeLegs: List<PostingRuleLeg>,
        after: PostingRuleVersion,
        afterLegs: List<PostingRuleLeg>,
    ) {
        record(
            target = Target(after.organisationId, VERSION_ENTITY, after.id, VERSION_TABLE),
            actorId = actorId,
            columns =
                changed(
                    Triple("effective_from", before.effectiveFrom, after.effectiveFrom),
                    Triple("description", before.description, after.description),
                ),
        )
        record(
            target = Target(after.organisationId, VERSION_ENTITY, after.id, LEG_TABLE),
            actorId = actorId,
            columns =
                changed(Triple(LEGS_COLUMN, legsValue(beforeLegs), legsValue(afterLegs))),
        )
    }

    /**
     * Records a lifecycle transition as the status and closing-date changes it made. [approvedBy]
     * is set on an approval and on the supersession it causes (ERD "Writing a change row",
     * decision E).
     */
    fun transitioned(
        actorId: UUID,
        before: PostingRuleVersion,
        after: PostingRuleVersion,
        approvedBy: UUID?,
    ) {
        record(
            target = Target(after.organisationId, VERSION_ENTITY, after.id, VERSION_TABLE),
            actorId = actorId,
            columns =
                changed(
                    Triple("status", before.status, after.status),
                    Triple("effective_to", before.effectiveTo, after.effectiveTo),
                ),
            approvedBy = approvedBy,
        )
    }

    /**
     * The ordered leg set as the list of leg maps the change log stores: each leg keyed by its
     * physical column name, sorted by leg number so that the same legs always serialise alike.
     */
    private fun legsValue(legs: List<PostingRuleLeg>): List<Map<String, Any?>> =
        legs.sortedBy { it.legNumber }.map { leg ->
            linkedMapOf(
                "leg_number" to leg.legNumber,
                "direction" to leg.side,
                "account_resolution" to leg.accountResolution,
                "gl_account_id" to leg.fixedAccountId,
                "account_role" to leg.role,
                "amount_source" to leg.amountSource,
                "amount_percentage" to leg.amountPercentage,
                "is_residual" to leg.isResidual,
                "narrative" to leg.narrative,
                "is_rounding" to leg.isRounding,
                "settles_at_carrying" to leg.settlesAtCarrying,
            )
        }

    /** The columns that hold a value, each as an addition; a `null` value has nothing to record. */
    private fun added(vararg columns: Pair<String, Any?>): List<ColumnChange> =
        columns.mapNotNull { (column, value) -> value?.let { ColumnChange.added(column, it) } }

    /** The columns whose normalised before and after values differ, each as a modification. */
    private fun changed(vararg columns: Triple<String, Any?, Any?>): List<ColumnChange> =
        columns.mapNotNull { (column, old, new) -> ColumnChange.diff(column, old, new) }

    /** The entity a change row belongs to: its tenant, type, identifier and affected table. */
    private class Target(
        val organisationId: UUID,
        val entityType: String,
        val entityId: UUID,
        val tableAffected: String,
    )

    private fun record(
        target: Target,
        actorId: UUID,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = target.organisationId,
                actorId = actorId,
                module = ACCOUNTING_MODULE,
                entityType = target.entityType,
                entityId = target.entityId,
                tableAffected = target.tableAffected,
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val ACCOUNTING_MODULE = "accounting"
        const val RULE_ENTITY = "POSTING_RULE"
        const val RULE_TABLE = "posting_rule"
        const val VERSION_ENTITY = "POSTING_RULE_VERSION"
        const val VERSION_TABLE = "posting_rule_version"
        const val LEG_TABLE = "posting_rule_leg"
        const val LEGS_COLUMN = "legs"
    }
}
