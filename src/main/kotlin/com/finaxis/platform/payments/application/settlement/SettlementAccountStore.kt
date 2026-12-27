package com.finaxis.platform.payments.application.settlement

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.SettlementAccountKind
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What may still be edited on an approved settlement account. */
data class SettlementSettings(
    val name: String,
    val statementProfileId: UUID? = null,
    val payoutProfileId: UUID? = null,
    /** Whether a statement is due each business day (ADR 0067 M14). */
    val statementExpected: Boolean = false,
    val floatMinimum: BigDecimal? = null,
    val floatMaximum: BigDecimal? = null,
)

/**
 * A settlement account as it is proposed. It holds the society's own account number, so its text
 * form leaves that out.
 */
data class SettlementProposal(
    val code: String,
    val kind: SettlementAccountKind,
    val branchId: UUID,
    val mappingSetId: UUID,
    val providerCode: String?,
    val accountNumber: String?,
    val settings: SettlementSettings,
) {
    /** Shows the code and kind only. */
    override fun toString(): String = "SettlementProposal(code=$code, kind=$kind)"
}

/** Where the money of a proposal is booked, as the service resolved it. */
data class SettlementLedger(
    val glAccountId: UUID,
    val currencyCode: String,
)

/** Who decided on a settlement account, when and why. */
data class SettlementDecision(
    val decidedBy: UUID,
    val decidedAt: Instant,
    val reason: String?,
    val selfApproved: Boolean,
)

/** Who closed a settlement account, and when. */
data class SettlementClosing(
    val closedBy: UUID,
    val closedAt: Instant,
)

/** A stored settlement account (`V113`); its account number is only ever shown masked. */
data class SettlementAccount(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val kind: SettlementAccountKind,
    val branchId: UUID,
    val mappingSetId: UUID,
    val ledger: SettlementLedger,
    val providerCode: String?,
    val accountNumberMasked: String?,
    val settings: SettlementSettings,
    val status: SettlementAccountStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decision: SettlementDecision?,
    val closing: SettlementClosing?,
    val rowVersion: Long,
)

/** Stores the settlement accounts of a tenant. */
interface SettlementAccountStore {
    /**
     * Inserts a `PENDING` account, its number sealed.
     *
     * @throws org.springframework.dao.DuplicateKeyException when a live one has the code or stands
     *   on the GL account
     * @throws org.springframework.dao.DataIntegrityViolationException when the GL account is in
     *   another currency
     */
    fun insert(
        organisationId: UUID,
        proposal: SettlementProposal,
        ledger: SettlementLedger,
        actorId: UUID,
    ): SettlementAccount

    /** One account of the tenant, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): SettlementAccount?

    /** A page of the tenant's accounts by code, of one [status] when given. */
    fun list(
        organisationId: UUID,
        status: SettlementAccountStatus?,
        page: Int,
        size: Int,
    ): PaymentPage<SettlementAccount>

    /**
     * Decides the locked, pending account and returns it. An approved one is compared with its
     * statements from [reconciledFrom] on.
     */
    fun decide(
        account: SettlementAccount,
        to: SettlementAccountStatus,
        actorId: UUID,
        reason: String?,
        reconciledFrom: LocalDate? = null,
    ): SettlementAccount

    /** Replaces the settings of the locked account and returns it. */
    fun updateSettings(
        account: SettlementAccount,
        settings: SettlementSettings,
        actorId: UUID,
    ): SettlementAccount

    /** Whether a payout batch out of the locked [account] is neither settled nor given up. */
    fun isPayingOut(account: SettlementAccount): Boolean

    /** Closes the locked, approved account and returns it. */
    fun close(
        account: SettlementAccount,
        actorId: UUID,
    ): SettlementAccount
}
