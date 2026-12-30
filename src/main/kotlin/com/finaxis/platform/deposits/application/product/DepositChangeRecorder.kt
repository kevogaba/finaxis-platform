package com.finaxis.platform.deposits.application.product

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.DepositVersionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records each successful deposit product act (#587), in the transaction of the write: one audit
 * row, and its changes in the change log (ADR 0060 D9). A new row adds one entry per column, a
 * later act modifies the status, and a supersession also the predecessor's end. An approval's rows
 * carry the approver. A rejection's reason is never recorded.
 */
@Component
class DepositChangeRecorder(
    private val auditService: AuditService,
    private val recorder: ConfigurationChangeRecorder,
) {
    /** A new product. */
    fun created(
        actorId: UUID,
        product: DepositProduct,
    ) {
        auditService.record(DepositAuditCommands.productCreated(actorId, product))
        recorder.record(
            ConfigurationChange(
                organisationId = product.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = "DEPOSIT_PRODUCT",
                entityId = product.id,
                tableAffected = "deposit_product",
                columns =
                    listOf(
                        ColumnChange.added("code", product.code),
                        ColumnChange.added("name", product.name),
                        ColumnChange.added("deposit_family", product.family),
                        ColumnChange.added("product_type", product.type),
                        ColumnChange.added("currency_code", product.currencyCode),
                    ),
            ),
        )
    }

    /** A new proposal. */
    fun proposed(
        actorId: UUID,
        version: DepositProductVersion,
    ) {
        audit(DepositAuditActions.PRODUCT_PROPOSE, actorId, version)
        record(
            actorId,
            version,
            columnsOf(version.terms) + ColumnChange.added(STATUS, version.status),
        )
    }

    /**
     * By [action], a PENDING version became [version]; [approvedBy] only on an approval, and
     * [selfApproved] when its proposer gave it.
     */
    fun decided(
        action: String,
        actorId: UUID,
        version: DepositProductVersion,
        approvedBy: UUID? = null,
        selfApproved: Boolean = false,
    ) {
        audit(action, actorId, version, selfApproved)
        record(
            actorId,
            version,
            listOf(ColumnChange.modified(STATUS, DepositVersionStatus.PENDING, version.status)),
            approvedBy,
        )
    }

    /** [before] was closed by its approved successor. */
    fun superseded(
        actorId: UUID,
        before: DepositProductVersion,
        after: DepositProductVersion,
    ) {
        record(
            actorId,
            after,
            listOf(
                ColumnChange.modified("effective_to", before.effectiveTo, after.effectiveTo),
                ColumnChange.modified(STATUS, before.status, after.status),
            ),
            actorId,
        )
    }

    /** What [terms] state; a term they leave out is no change. */
    private fun columnsOf(terms: DepositTerms): List<ColumnChange> =
        listOf(
            "effective_from" to terms.effectiveFrom,
            "mapping_set_id" to terms.mappingSetId,
            "day_count" to terms.dayCount,
            "interest_payment" to terms.interestPayment,
            "rate_tiers" to
                terms.rateTiers
                    .map { mapOf("from" to it.from, "rate" to it.rate) }
                    .ifEmpty { null },
            "tier_method" to terms.tierMethod,
            "minimum_interest_balance" to terms.minimumInterestBalance,
            "minimum_balance" to terms.minimumBalance,
            "withdrawal_limit_count" to terms.withdrawalLimitCount,
            "withdrawals_from" to terms.withdrawalsFrom,
            "withdrawals_to" to terms.withdrawalsTo,
            "charges" to terms.charges?.let(::amountsOf),
            "dormancy_months" to terms.dormancyMonths,
            "term_months_min" to terms.termMonthsMin,
            "term_months_max" to terms.termMonthsMax,
            "call_notice_days" to terms.callNoticeDays,
            "early_interest_percent" to terms.earlyInterestPercent,
        ).filter { (_, value) -> value != null }
            .map { (column, value) -> ColumnChange.added(column, value) }

    private fun amountsOf(charges: DepositCharges) =
        mapOf(
            "withdrawal" to charges.withdrawal,
            "monthly" to charges.monthly,
            "below_minimum" to charges.belowMinimum,
        ).filterValues { it != null }

    private fun audit(
        action: String,
        actorId: UUID,
        version: DepositProductVersion,
        selfApproved: Boolean = false,
    ) {
        auditService.record(
            DepositAuditCommands.version(action, actorId, version, selfApproved),
        )
    }

    private fun record(
        actorId: UUID,
        version: DepositProductVersion,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = version.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = "DEPOSIT_PRODUCT_VERSION",
                entityId = version.id,
                tableAffected = "deposit_product_version",
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val MODULE = "deposits"
        const val STATUS = "status"
    }
}
