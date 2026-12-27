package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementMatchStatus
import com.finaxis.platform.payments.domain.StatementText
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A statement line as it is matched. [toString] shows neither the amount nor any text. */
data class MatchableLine(
    val id: UUID,
    val organisationId: UUID,
    val importId: UUID,
    val settlementAccountId: UUID,
    val bookedOn: LocalDate,
    val valueDate: LocalDate,
    val direction: StatementDirection,
    val amount: BigDecimal,
    val reference: String?,
    val text: StatementText,
    val status: StatementMatchStatus,
) {
    override fun toString(): String = "MatchableLine(id=$id, status=$status)"
}

/** Finds what a statement line may be, in the account's own tenant (#579). */
interface StatementLineCandidates {
    /** The payout of the account that the reference of [line] names, whatever its amount. */
    fun payoutNamedBy(line: MatchableLine): UUID?

    /** The payout whose bank reference and amount are those of [line]. */
    fun payoutReferencedBy(line: MatchableLine): UUID?

    /** The transfer that left the account under the reference and amount of [line]. */
    fun transferReferencedBy(line: MatchableLine): UUID?

    /** The receipt whose money was sent back under the reference and amount of [line]. */
    fun refundReferencedBy(line: MatchableLine): UUID?

    /** Whether a transfer of the amount of [line] is on its way to the account. */
    fun awaitsTransfer(line: MatchableLine): Boolean

    /**
     * Whether a payout of the amount of [line] left the account, failed, and may be back. A line
     * that names [memberId] is such a return only of a payout to that member.
     */
    fun awaitsReturn(
        line: MatchableLine,
        memberId: UUID?,
    ): Boolean
}

/** Finds what statement lines are, and keeps it (#579). Tenant-scoped throughout. */
interface StatementLineMatches : StatementLineCandidates {
    /** The lines of [import] that nothing explains and no open exception is about, in order. */
    fun waiting(import: StatementImport): List<UUID>

    /** One line, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        lineId: UUID,
        forUpdate: Boolean = false,
    ): MatchableLine?

    /** Records what the locked, unmatched [line] is; [record] exactly for a match. */
    fun mark(
        line: MatchableLine,
        status: StatementMatchStatus,
        record: Reconciled? = null,
    )

    /** Whether a line shows [record] going [direction]. */
    fun isShown(
        organisationId: UUID,
        record: Reconciled,
        direction: StatementDirection,
    ): Boolean

    /**
     * The amount [record] took from or brought to [accountId] in the books when it went
     * [direction], or null when it never did.
     */
    fun amountOf(
        organisationId: UUID,
        accountId: UUID,
        record: Reconciled,
        direction: StatementDirection,
    ): BigDecimal?

    /** Whether [record] was called off, so that the books no longer hold it. */
    fun isUndone(
        organisationId: UUID,
        record: Reconciled,
    ): Boolean

    /** The business date from which the statements of [accountId] count, or null for all. */
    fun countedFrom(
        organisationId: UUID,
        accountId: UUID,
    ): LocalDate?
}
