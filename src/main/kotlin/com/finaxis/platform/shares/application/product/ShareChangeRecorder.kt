package com.finaxis.platform.shares.application.product

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.shares.application.ShareAuditCommands
import com.finaxis.platform.shares.domain.ShareAuditActions
import com.finaxis.platform.shares.domain.ShareVersionStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Records each successful share product act (#553), in the transaction of the write: one audit
 * row, and its changes in the change log (ADR 0060 D9). A new row adds one entry per column, a
 * later act modifies the status, and a supersession also the predecessor's end. An approval's rows
 * carry the approver. A rejection's reason is never recorded.
 */
@Component
class ShareChangeRecorder(
    private val auditService: AuditService,
    private val recorder: ConfigurationChangeRecorder,
) {
    /** A new product. */
    fun created(
        actorId: UUID,
        product: ShareProduct,
    ) {
        auditService.record(ShareAuditCommands.productCreated(actorId, product))
        recorder.record(
            ConfigurationChange(
                organisationId = product.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = "SHARE_PRODUCT",
                entityId = product.id,
                tableAffected = "share_product",
                columns =
                    listOf(
                        ColumnChange.added("code", product.code),
                        ColumnChange.added("name", product.name),
                        ColumnChange.added("share_class", product.shareClass),
                        ColumnChange.added("currency_code", product.currencyCode),
                    ),
            ),
        )
    }

    /** A new proposal. */
    fun proposed(
        actorId: UUID,
        version: ShareProductVersion,
    ) {
        audit(ShareAuditActions.PRODUCT_PROPOSE, actorId, version)
        val terms = version.terms
        record(
            actorId,
            version,
            listOf(
                ColumnChange.added("par_value", terms.parValue),
                ColumnChange.added("minimum_paid", terms.minimumPaid),
                ColumnChange.added("transferable", terms.transferable),
                ColumnChange.added("refund_rule", terms.refundRule),
                ColumnChange.added("seizable_on_default", terms.seizableOnDefault),
                ColumnChange.added("mapping_set_id", terms.mappingSetId),
                ColumnChange.added(
                    "regulator_approval_reference",
                    terms.regulatorApprovalReference,
                ),
                ColumnChange.added("effective_from", terms.effectiveFrom),
                ColumnChange.added(STATUS, version.status),
            ),
        )
    }

    /**
     * By [action], a PENDING version became [version]; [approvedBy] only on an approval, and
     * [selfApproved] when its proposer gave it.
     */
    fun decided(
        action: String,
        actorId: UUID,
        version: ShareProductVersion,
        approvedBy: UUID? = null,
        selfApproved: Boolean = false,
    ) {
        audit(action, actorId, version, selfApproved)
        record(
            actorId,
            version,
            listOf(ColumnChange.modified(STATUS, ShareVersionStatus.PENDING, version.status)),
            approvedBy,
        )
    }

    /** [before] was closed by its approved successor. */
    fun superseded(
        actorId: UUID,
        before: ShareProductVersion,
        after: ShareProductVersion,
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

    private fun audit(
        action: String,
        actorId: UUID,
        version: ShareProductVersion,
        selfApproved: Boolean = false,
    ) {
        auditService.record(
            ShareAuditCommands.versionSuccess(action, actorId, version, selfApproved),
        )
    }

    private fun record(
        actorId: UUID,
        version: ShareProductVersion,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        recorder.record(
            ConfigurationChange(
                organisationId = version.organisationId,
                actorId = actorId,
                module = MODULE,
                entityType = "SHARE_PRODUCT_VERSION",
                entityId = version.id,
                tableAffected = "share_product_version",
                columns = columns,
                approvedBy = approvedBy,
            ),
        )
    }

    private companion object {
        const val MODULE = "shares"
        const val STATUS = "status"
    }
}
