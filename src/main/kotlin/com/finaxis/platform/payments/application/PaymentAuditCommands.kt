package com.finaxis.platform.payments.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.profile.FileProfile
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import java.util.UUID

/**
 * The one place the payments module builds an audit command, so no row holds an amount, an account
 * number or typed text (ADR 0007): there is no `reason`, `before` or `after`, and the facts are
 * ids, enumeration names, dates and counts. `PaymentAuditFreeTextRuleTests` makes this the only
 * way in.
 */
object PaymentAuditCommands {
    /** A successful act on [profile]. */
    fun profile(
        action: String,
        actorId: UUID,
        profile: FileProfile,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = profile.organisationId.toString(),
            action = action,
            resourceType = "FILE_PROFILE",
            resourceId = profile.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            metadata =
                mapOf(
                    "kind" to profile.kind.name,
                    "format" to profile.format.name,
                    "status" to profile.status.name,
                ),
        )

    /**
     * An act on [account]. It succeeded unless [refusalCode] says why not; it is marked when its
     * proposer approved it (ADR 0066).
     */
    fun settlement(
        action: String,
        actorId: UUID,
        account: SettlementAccount,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = account.organisationId.toString(),
            action = action,
            resourceType = "SETTLEMENT_ACCOUNT",
            resourceId = account.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = account.branchId.toString(),
            metadata =
                buildMap {
                    put("kind", account.kind.name)
                    put("glAccountId", account.ledger.glAccountId.toString())
                    put("status", account.status.name)
                    if (account.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    private const val ACTOR_TYPE_USER = "USER"
}
