package com.finaxis.platform.deposits.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.deposits.application.product.DepositProduct
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.domain.DepositAuditActions
import java.util.UUID

/**
 * The one place the deposits module builds an audit command, so no row holds an amount or typed
 * text (ADR 0007): there is no `reason`, `before` or `after`, and the facts are ids, enumeration
 * names, dates and counts. `DepositAuditFreeTextRuleTests` makes this the only way in.
 */
object DepositAuditCommands {
    /** The creation of [product]. */
    fun productCreated(
        actorId: UUID,
        product: DepositProduct,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = product.organisationId.toString(),
            action = DepositAuditActions.PRODUCT_CREATE,
            resourceType = "DEPOSIT_PRODUCT",
            resourceId = product.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            metadata =
                mapOf(
                    "family" to product.family.name,
                    "productType" to product.type.name,
                ),
        )

    /**
     * An act on [version]. It succeeded unless [refusalCode] says why not; it is marked when the
     * proposer approved it themselves (N13). A rejection's reason is never a fact.
     */
    fun version(
        action: String,
        actorId: UUID,
        version: DepositProductVersion,
        selfApproved: Boolean = false,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = version.organisationId.toString(),
            action = action,
            resourceType = "DEPOSIT_PRODUCT_VERSION",
            resourceId = version.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("family", version.family.name)
                    put("depositProductId", version.depositProductId.toString())
                    put("versionNumber", version.versionNumber)
                    put("status", version.status.name)
                    put("effectiveFrom", version.terms.effectiveFrom.toString())
                    if (selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    private const val ACTOR_TYPE_USER = "USER"
}
