package com.finaxis.platform.shares.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductVersion
import com.finaxis.platform.shares.domain.ShareAuditActions
import java.util.UUID

/**
 * The one place the shares module builds an audit command, so no row holds an amount or typed text
 * (ADR 0007): there is no `reason`, `before` or `after`, and the facts are ids, enumeration names,
 * dates and counts. `ShareAuditFreeTextRuleTests` makes this the only way in.
 */
object ShareAuditCommands {
    /** The creation of [product]. */
    fun productCreated(
        actorId: UUID,
        product: ShareProduct,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = product.organisationId.toString(),
            action = ShareAuditActions.PRODUCT_CREATE,
            resourceType = "SHARE_PRODUCT",
            resourceId = product.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            metadata = mapOf("shareClass" to product.shareClass.name),
        )

    /**
     * A successful act on [version], marked when its proposer approved it themselves (S19). A
     * rejection's reason is never a fact.
     */
    fun versionSuccess(
        action: String,
        actorId: UUID,
        version: ShareProductVersion,
        selfApproved: Boolean = false,
    ): AuditCommand =
        version(
            action,
            actorId,
            version,
            AuditOutcome.SUCCESS,
            if (selfApproved) mapOf("selfApproved" to true) else emptyMap(),
        )

    /** A refused act on [version], naming the refusal's code. */
    fun versionDenied(
        action: String,
        actorId: UUID,
        version: ShareProductVersion,
        refusalCode: String,
    ): AuditCommand =
        version(
            action,
            actorId,
            version,
            AuditOutcome.DENIED,
            mapOf("refusalCode" to refusalCode),
        )

    private fun version(
        action: String,
        actorId: UUID,
        version: ShareProductVersion,
        outcome: AuditOutcome,
        extra: Map<String, Any>,
    ) = AuditCommand(
        actorType = ACTOR_TYPE_USER,
        actorId = actorId.toString(),
        tenantId = version.organisationId.toString(),
        action = action,
        resourceType = "SHARE_PRODUCT_VERSION",
        resourceId = version.id.toString(),
        outcome = outcome,
        severity = AuditSeverity.HIGH,
        metadata =
            buildMap {
                put("shareProductId", version.shareProductId.toString())
                put("versionNumber", version.versionNumber)
                put("status", version.status.name)
                put("effectiveFrom", version.terms.effectiveFrom.toString())
                version.effectiveTo?.let { put("effectiveTo", it.toString()) }
                putAll(extra)
            },
    )

    private const val ACTOR_TYPE_USER = "USER"
}
