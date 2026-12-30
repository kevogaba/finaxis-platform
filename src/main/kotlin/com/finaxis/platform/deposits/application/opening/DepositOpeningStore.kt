package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.TermInstruction
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The term a fixed or call deposit is in when it is brought in. */
data class OpeningTerm(
    /** What the old books pay a year on it. */
    val ratePercent: BigDecimal,
    val placedOn: LocalDate,
    /** Exactly for a fixed deposit, as is [instruction], which places it again. */
    val maturesOn: LocalDate?,
    val instruction: TermInstruction?,
) {
    override fun toString(): String = "OpeningTerm(placedOn=$placedOn)"
}

/** An account to bring in, ready to store. Its string form holds no amount or typed text. */
data class NewOpeningLine(
    val memberId: UUID,
    val depositProductId: UUID,
    val branchId: UUID,
    /** The start of the account's number, which a counter follows when it is taken. */
    val numberStem: String,
    /** The account's old number, where a member may have several of the product. */
    val lineReference: String?,
    val amount: BigDecimal,
    val monthlyAmount: BigDecimal?,
    val lastActivityOn: LocalDate?,
    val accruedInterest: BigDecimal?,
    val term: OpeningTerm?,
    /** The version whose other rules [term] is held under. */
    val termVersionId: UUID?,
) {
    override fun toString(): String = "NewOpeningLine(memberId=$memberId)"
}

/** What names a line of a batch: the old number where there is one, else the member. */
data class OpeningLineKey(
    val depositProductId: UUID,
    val memberId: UUID,
    val lineReference: String?,
) {
    override fun toString(): String = "OpeningLineKey(depositProductId=$depositProductId)"
}

/** A stored line, and the account it is for once there is one. */
data class StatedDepositOpening(
    val id: UUID,
    val memberId: UUID,
    val depositProductId: UUID,
    val productCode: String,
    val branchId: UUID,
    val currencyCode: String,
    val lineReference: String?,
    val amount: BigDecimal,
    val monthlyAmount: BigDecimal?,
    val lastActivityOn: LocalDate?,
    val accruedInterest: BigDecimal?,
    val term: OpeningTerm?,
    val depositAccountId: UUID?,
    val accountNumber: String?,
) {
    override fun toString(): String = "StatedDepositOpening(id=$id)"
}

/** What a batch opens for a family in one branch and currency. */
data class DepositOpeningTotal(
    val branchId: UUID,
    val currencyCode: String,
    val amount: BigDecimal,
    val accounts: Long,
    val accruedInterest: BigDecimal,
    /** How many of the accounts were owed interest. */
    val owedInterest: Long,
) {
    override fun toString(): String = "DepositOpeningTotal(branchId=$branchId)"
}

/** The account a member already has of a product, which a line for it opens with. */
data class AccountToOpen(
    val memberId: UUID,
    val depositProductId: UUID,
    val branchId: UUID,
    val status: DepositAccountStatus,
)

/**
 * The persistence port of an opening batch's detail (`V129`) and of the accounts and movements its
 * approval makes. **Only the opening services may use it** (`DepositLedgerRuleTests`): beside
 * `DepositPositionStore` it is the one thing that moves a balance. Each method is scoped to one
 * tenant and family and joins the caller's transaction.
 */
@Suppress("TooManyFunctions") // One method per query of the port.
interface DepositOpeningStore {
    /** Replaces the lines [keys] name by [lines]; the rest of the batch stays. */
    fun putLines(
        scope: FamilyScope,
        batchId: UUID,
        keys: List<OpeningLineKey>,
        lines: List<NewOpeningLine>,
        actorId: UUID,
    )

    /** A page of the batch's lines, by account number. */
    fun page(
        scope: FamilyScope,
        batchId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StatedDepositOpening>

    /** What the batch's lines total by branch and currency. */
    fun totals(
        scope: FamilyScope,
        batchId: UUID,
    ): List<DepositOpeningTotal>

    /** The accounts [memberIds] have in the family. */
    fun accountsOf(
        scope: FamilyScope,
        memberIds: Set<UUID>,
    ): List<AccountToOpen>

    /** The members the batch's lines are for. */
    fun membersOf(
        scope: FamilyScope,
        batchId: UUID,
    ): Set<UUID>

    /**
     * Whether a line says its account was used after [openingDate], or is in a term that does not
     * run on it.
     */
    fun contradicts(
        scope: FamilyScope,
        batchId: UUID,
        openingDate: LocalDate,
    ): Boolean

    /**
     * Opens the accounts of the batch's lines that do not exist yet, credits each with its amount,
     * starts the terms they are in and records the agreed monthly amounts from [monthlyFrom] on.
     * Answers how many it credited, which is fewer than the lines when an account was closed since.
     */
    fun open(
        scope: FamilyScope,
        posting: OpeningDetailPosting,
        monthlyFrom: LocalDate,
    ): Int

    /**
     * Holds the accounts the batch credited; whether each still has the money, not pledged, and
     * has earned nothing since.
     */
    fun stillHeld(
        scope: FamilyScope,
        batchId: UUID,
    ): Boolean

    /**
     * Takes back what the batch credited and closes the accounts it opened that are then empty,
     * where a member may have several. A monthly amount the batch recorded gives way to the one
     * agreed before it, unless another was agreed since. Answers how many movements it made.
     */
    fun reverse(
        scope: FamilyScope,
        posting: OpeningDetailPosting,
    ): Int
}
