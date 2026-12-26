package com.finaxis.platform.shares.application

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareMovement
import com.finaxis.platform.shares.application.account.ShareOffset
import com.finaxis.platform.shares.application.account.ShareReversal
import com.finaxis.platform.shares.application.account.ShareTransfer
import com.finaxis.platform.shares.application.dividend.DividendDeclaration
import com.finaxis.platform.shares.application.product.ShareProduct
import com.finaxis.platform.shares.application.product.ShareProductVersion
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.ShareAuditActions
import java.util.UUID

/**
 * The one place the shares module builds an audit command, so no row holds an amount or typed text
 * (ADR 0007): there is no `reason`, `before` or `after`, and the facts are ids, enumeration names,
 * dates and counts. `ShareAuditFreeTextRuleTests` makes this the only way in.
 */
@Suppress("TooManyFunctions") // One function per audited act.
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

    /** A [movement] of [account]; it says what moved and when, never how much. */
    fun moved(
        action: String,
        actorId: UUID,
        account: ShareAccount,
        movement: ShareMovement,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = action,
            resourceType = "SHARE_MOVEMENT",
            resourceId = movement.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            branchId = account.branchId.toString(),
            metadata =
                mapOf(
                    "shareAccountId" to account.id.toString(),
                    "memberId" to account.memberId.toString(),
                    "movementType" to movement.type.name,
                    "valueDate" to movement.valueDate.toString(),
                    "journalEntryId" to movement.journalEntryId.toString(),
                ),
        )

    /**
     * An act on [reversal]. It succeeded unless [refusalCode] says why not; it is marked when the
     * person who asked also approved (S19).
     */
    fun reversal(
        action: String,
        actorId: UUID,
        reversal: ShareReversal,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = reversal.organisationId.toString(),
            action = action,
            resourceType = "SHARE_REVERSAL",
            resourceId = reversal.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = reversal.branchId.toString(),
            metadata =
                buildMap {
                    put("shareMovementId", reversal.shareMovementId.toString())
                    put("shareAccountId", reversal.shareAccountId.toString())
                    put("status", reversal.status.name)
                    if (reversal.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /**
     * An act on [transfer]. It succeeded unless [refusalCode] says why not; it is marked when the
     * person who asked also approved (S19). The committee's minute is on the transfer.
     */
    fun transfer(
        action: String,
        actorId: UUID,
        transfer: ShareTransfer,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = transfer.organisationId.toString(),
            action = action,
            resourceType = "SHARE_TRANSFER",
            resourceId = transfer.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = transfer.branchId.toString(),
            metadata =
                buildMap {
                    put("fromAccountId", transfer.fromAccountId.toString())
                    put("toMemberId", transfer.toMemberId.toString())
                    transfer.toAccountId?.let { put("toAccountId", it.toString()) }
                    put("status", transfer.status.name)
                    if (transfer.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /**
     * An act on [offset]. It succeeded unless [refusalCode] says why not; it is marked when the
     * person who asked also approved (S19). The loan it pays and the officers are on the offset.
     */
    fun offset(
        action: String,
        actorId: UUID,
        offset: ShareOffset,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = offset.organisationId.toString(),
            action = action,
            resourceType = "SHARE_OFFSET",
            resourceId = offset.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = offset.branchId.toString(),
            metadata =
                buildMap {
                    put("shareAccountId", offset.shareAccountId.toString())
                    put("offsetKind", offset.grounds.kind.name)
                    put("status", offset.status.name)
                    if (offset.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /**
     * An act on a dividend: ids, its state and its run; never a rate or an amount. It succeeded
     * unless [refusalCode] says why not, and is marked when a maker approved it (S19).
     */
    fun dividend(
        action: String,
        actorId: UUID,
        declaration: DividendDeclaration,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = declaration.organisationId.toString(),
            action = action,
            resourceType = "DIVIDEND_DECLARATION",
            resourceId = declaration.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            metadata =
                buildMap {
                    put("appropriationId", declaration.appropriationId.toString())
                    put("status", declaration.status.name)
                    put("requestedRun", declaration.requestedRun)
                    if (declaration.decision.selfApproved) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** The dividends of [account] go by [route] from now on, null for the by-laws' default. */
    fun payoutRoute(
        actorId: UUID,
        account: ShareAccount,
        route: DividendPayoutRoute?,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = ShareAuditActions.PAYOUT_ROUTE_SET,
            resourceType = "SHARE_ACCOUNT",
            resourceId = account.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            branchId = account.branchId.toString(),
            metadata =
                mapOf(
                    "memberId" to account.memberId.toString(),
                    "route" to (route?.name ?: "BYLAW_DEFAULT"),
                ),
        )

    /** The closing of [account] when its member left by [exitId]. */
    fun accountClosed(
        actorId: UUID,
        account: ShareAccount,
        exitId: UUID,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = ShareAuditActions.ACCOUNT_CLOSE,
            resourceType = "SHARE_ACCOUNT",
            resourceId = account.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            branchId = account.branchId.toString(),
            metadata =
                mapOf(
                    "memberId" to account.memberId.toString(),
                    "memberExitId" to exitId.toString(),
                ),
        )

    /** An opening batch that moved the shares of [accounts] accounts, or took them back. */
    fun opening(
        action: String,
        posting: OpeningDetailPosting,
        accounts: Int,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = posting.actorId.toString(),
            tenantId = posting.organisationId.toString(),
            action = action,
            resourceType = "OPENING_BALANCE_BATCH",
            resourceId = posting.batchId.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            metadata =
                mapOf("accounts" to accounts, "valueDate" to posting.openingDate.toString()),
        )

    /** What [lines] members had paid was stated for the draft [batchId]. */
    fun openingStated(
        actorId: UUID,
        organisationId: UUID,
        batchId: UUID,
        lines: Int,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = organisationId.toString(),
            action = ShareAuditActions.OPENING_STATE,
            resourceType = "OPENING_BALANCE_BATCH",
            resourceId = batchId.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = AuditSeverity.HIGH,
            metadata = mapOf("lineCount" to lines),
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
