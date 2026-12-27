package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.payments.PaymentDeadline
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationResolution
import com.finaxis.platform.payments.domain.ReconciliationStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What an exception is about; the reason fixes which are set (`V121`). */
data class ExceptionSubject(
    val reason: ReconciliationReason,
    val settlementAccountId: UUID,
    val lineId: UUID? = null,
    val record: Reconciled? = null,
    val importId: UUID? = null,
)

/** How an exception was settled. */
data class ExceptionSettlement(
    val resolution: ReconciliationResolution,
    /** Null when what was missing came after all. */
    val by: UUID?,
    val journalId: UUID? = null,
    /** Typed by the person, so personal data may be in it; set exactly with [by]. */
    val note: String? = null,
    /** Whoever settled it was involved, and the tenant allows that. */
    val independenceWaived: Boolean = false,
) {
    override fun toString(): String = "ExceptionSettlement(resolution=$resolution)"
}

/** A stored exception. */
data class ReconciliationException(
    val id: UUID,
    val organisationId: UUID,
    val subject: ExceptionSubject,
    val status: ReconciliationStatus,
    val openedOn: LocalDate,
    /** The last days to settle it and to tell management; null where the pack gives none. */
    val resolveBy: LocalDate?,
    val escalateOn: LocalDate?,
    val escalatedOn: LocalDate?,
    val settlement: ExceptionSettlement?,
    val settledAt: Instant?,
    val rowVersion: Long,
)

/** Which exceptions a list shows; a null shows all. */
data class ReconciliationFilter(
    val status: ReconciliationStatus? = null,
    val reason: ReconciliationReason? = null,
    val settlementAccountId: UUID? = null,
    /** Only those that were, or were not, brought to management. */
    val escalated: Boolean? = null,
    /** Only open ones whose last day to be settled is before this one. */
    val overdueOn: LocalDate? = null,
)

/** Stores the exceptions of a tenant. */
@Suppress("TooManyFunctions") // One method per write and query of the port.
interface ReconciliationStore {
    /** Opens an exception about [subject], unless one is open. */
    fun open(
        organisationId: UUID,
        subject: ExceptionSubject,
        openedOn: LocalDate,
        deadline: PaymentDeadline,
    )

    /** One exception, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): ReconciliationException?

    /** A page, the oldest first. */
    fun list(
        organisationId: UUID,
        filter: ReconciliationFilter,
        page: Int,
        size: Int,
    ): PaymentPage<ReconciliationException>

    /** Settles the locked, open [exception]. */
    fun settle(
        exception: ReconciliationException,
        settlement: ExceptionSettlement,
    ): ReconciliationException

    /** Marks every open one past its last day on [today] that is not marked, and counts them. */
    fun escalate(
        organisationId: UUID,
        today: LocalDate,
    ): Int

    /** The open exceptions about a record that is shown, undone or arrived by now, with how. */
    fun overtaken(organisationId: UUID): Map<ReconciliationException, ReconciliationResolution>

    /** The open exception that says the books and the statements of [accountId] differ. */
    fun openBalanceException(
        organisationId: UUID,
        accountId: UUID,
    ): ReconciliationException?

    /** The accounts whose books were found to differ from their statements. */
    fun accountsThatDiffer(organisationId: UUID): List<UUID>

    /**
     * Everybody who had a part in what [exception] is about, in the statement it came from, or in
     * the [record] somebody says it is.
     */
    fun peopleIn(
        exception: ReconciliationException,
        record: Reconciled?,
    ): Set<UUID>
}

/** What a statement says an account held at the end of [asOf]. */
data class StatementBalance(
    val importId: UUID,
    val asOf: LocalDate,
    val closingBalance: BigDecimal,
    /** Somebody accepted that the books differ from this very statement. */
    val accepted: Boolean,
) {
    override fun toString(): String = "StatementBalance(importId=$importId)"
}

/** Compares the statements of a tenant with its books. */
interface StatementComparison {
    /**
     * The receipts, payouts and transfers of [account] from [from] on and before [until] that no
     * line shows, and that no such exception was ever about.
     */
    fun unshown(
        account: SettlementAccount,
        from: LocalDate?,
        until: LocalDate,
    ): List<Reconciled>

    /** The transfers that should have arrived before [today] and did not. */
    fun overdueTransfers(
        organisationId: UUID,
        today: LocalDate,
    ): List<ExceptionSubject>

    /** The newest statement of [accountId] that says what the account holds. */
    fun newestBalance(
        organisationId: UUID,
        accountId: UUID,
    ): StatementBalance?

    /**
     * What payments knows the books of [account] to hold beyond a statement that ends on [asOf]:
     * all it moved there, and what an ordinary journal explained, less the lines from [from] to
     * [asOf].
     */
    fun knownDifference(
        account: SettlementAccount,
        from: LocalDate?,
        asOf: LocalDate,
    ): BigDecimal

    /** The read imports that still have lines to match. */
    fun unmatchedImports(organisationId: UUID): List<UUID>

    /**
     * The last day of the newest statement that was matched and ended before what [exception] is
     * about; null when there is none.
     */
    fun lastReconciledDay(exception: ReconciliationException): LocalDate?

    /** Marks the read [import] matched when no line of it waits for anything. */
    fun concludeIfDone(import: StatementImport)

    /** Lets the lines of [importId] be matched again, and says which version asks. */
    fun reopen(
        organisationId: UUID,
        importId: UUID,
    ): Long
}
