package com.finaxis.platform.payments.application

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.payments.application.checkoff.CheckoffCycle
import com.finaxis.platform.payments.application.profile.FileProfile
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.application.till.CashTransfer
import com.finaxis.platform.payments.application.till.Till
import com.finaxis.platform.payments.application.till.TillSession
import com.finaxis.platform.payments.domain.PaymentAuditActions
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

    /** A successful act on [till]. */
    fun till(
        action: String,
        actorId: UUID,
        till: Till,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = till.organisationId.toString(),
            action = action,
            resourceType = "TILL",
            resourceId = till.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            branchId = till.branchId.toString(),
            metadata = mapOf("kind" to till.kind.name, "status" to till.status.name),
        )

    /** An act on [session] of [till]; it succeeded unless [refusalCode] says why not. */
    fun session(
        action: String,
        actorId: UUID,
        till: Till,
        session: TillSession,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = till.organisationId.toString(),
            action = action,
            resourceType = "TILL_SESSION",
            resourceId = session.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity =
                if (action in SUPERVISED) {
                    AuditSeverity.HIGH
                } else {
                    AuditSeverity.INFO
                },
            branchId = till.branchId.toString(),
            subjectUserId = session.tellerUserId.toString(),
            metadata =
                buildMap {
                    put("tillId", till.id.toString())
                    put("businessDate", session.businessDate.toString())
                    put("status", session.status.name)
                    session.count?.variance?.let { put("varianceStatus", it.status.name) }
                    session.count?.variance?.approval?.let {
                        put("journalEntryId", it.journalEntryId.toString())
                        if (it.selfApproved) put("selfApproved", true)
                    }
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** What an opening batch gave [tills] tills, or took back from them (#574). */
    fun opening(
        action: String,
        posting: OpeningDetailPosting,
        tills: Int,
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
            metadata = mapOf("tillCount" to tills),
        )

    /** An act on [transfer] out of [from]; it succeeded unless [refusalCode] says why not. */
    fun transfer(
        action: String,
        actorId: UUID,
        from: Till,
        transfer: CashTransfer,
        refusalCode: String? = null,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = transfer.organisationId.toString(),
            action = action,
            resourceType = "CASH_TRANSFER",
            resourceId = transfer.id.toString(),
            outcome = if (refusalCode == null) AuditOutcome.SUCCESS else AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = from.branchId.toString(),
            metadata =
                buildMap {
                    put("fromTillId", transfer.fromTillId.toString())
                    put("toTillId", transfer.toTillId.toString())
                    put("status", transfer.status.name)
                    transfer.receipt?.let { put("journalEntryId", it.journalEntryId.toString()) }
                    if (transfer.decision?.selfApproved == true) put("selfApproved", true)
                    refusalCode?.let { put("refusalCode", it) }
                },
        )

    /** A successful act on [import], a statement of [account]. */
    fun statement(
        action: String,
        actorId: UUID,
        account: SettlementAccount,
        import: StatementImport,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = import.organisationId.toString(),
            action = action,
            resourceType = "STATEMENT_IMPORT",
            resourceId = import.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            branchId = account.branchId.toString(),
            metadata =
                mapOf(
                    "settlementAccountId" to account.id.toString(),
                    "fileProfileId" to import.fileProfileId.toString(),
                    "periodFrom" to import.period.from.toString(),
                    "periodTo" to import.period.to.toString(),
                ),
        )

    /** A successful act on [cycle], the check-off month of an employer (#575). */
    fun checkoff(
        action: String,
        actorId: UUID,
        cycle: CheckoffCycle,
    ): AuditCommand =
        AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = cycle.organisationId.toString(),
            action = action,
            resourceType = "CHECKOFF_CYCLE",
            resourceId = cycle.id.toString(),
            outcome = AuditOutcome.SUCCESS,
            metadata =
                buildMap {
                    put("employerId", cycle.employerId.toString())
                    put("period", cycle.period.toString())
                    put("status", cycle.status.name)
                    cycle.request?.let {
                        put("scheduleRun", it.run)
                        put("fileProfileId", it.fileProfileId.toString())
                    }
                    cycle.schedule?.let { put("lineCount", it.lineCount) }
                },
        )

    private const val ACTOR_TYPE_USER = "USER"

    /** What a person who supervises does to another's session. */
    private val SUPERVISED =
        setOf(PaymentAuditActions.SESSION_REOPEN, PaymentAuditActions.VARIANCE_APPROVE)
}
