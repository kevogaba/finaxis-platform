package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DeclarationKind
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.InterestRoute
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The write port of `rebate_declaration` (`V131`). A change is of a row its caller locked with
 * [find], and every method is scoped to one tenant.
 */
interface InterestDeclarationStore {
    /** Records [terms] for [productId], or answers null when a live one of the kind is there. */
    fun insert(
        scope: FamilyScope,
        productId: UUID,
        terms: DeclaredTerms,
        actorId: UUID,
    ): InterestDeclaration?

    /** The declaration [id], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): InterestDeclaration?

    /** Ends the draft: its accounts get [total] together. */
    fun computed(
        declaration: InterestDeclaration,
        total: BigDecimal,
    )

    /** Records what [actorId] decided, with a [reason] when they rejected it. */
    fun decide(
        declaration: InterestDeclaration,
        to: DeclarationStatus,
        actorId: UUID,
        reason: String? = null,
    ): InterestDeclaration

    /** Attaches the general meeting's minute [documentId]. */
    fun attachMinute(
        declaration: InterestDeclaration,
        documentId: UUID,
        actorId: UUID,
    ): InterestDeclaration

    /** Moves the declaration on to [to]; a payment starts with [tax]. */
    fun advance(
        declaration: InterestDeclaration,
        to: DeclarationStatus,
        actorId: UUID,
        tax: InterestTax? = declaration.tax,
    ): InterestDeclaration

    /** Records that [actorId] took it back on [on] for [reason]. */
    fun reverse(
        declaration: InterestDeclaration,
        on: LocalDate,
        reason: String,
        actorId: UUID,
    ): InterestDeclaration
}

/** Which declarations a list holds; what is null is not asked. */
data class DeclarationFilter(
    val productId: UUID?,
    val kind: DeclarationKind?,
    val status: DeclarationStatus?,
)

/** What the declarations of a tenant come to, for the module's own rules and for people. */
interface InterestDeclarationReader {
    /** A page of the declarations [filter] asks for, newest first. */
    fun page(
        scope: FamilyScope,
        filter: DeclarationFilter,
        page: Int,
        size: Int,
    ): DepositPage<InterestDeclaration>

    /** A page of what accounts get, by account number. [owedOnly] leaves out who was paid. */
    fun allocations(
        declaration: InterestDeclaration,
        owedOnly: Boolean,
        page: Int,
        size: Int,
    ): DepositPage<InterestAllocation>

    /** What the declaration came to. */
    fun totals(declaration: InterestDeclaration): DeclarationTotals

    /**
     * The tax of the whole declaration: what each share was taxed, or would be at [taxPercent] when
     * it is not paid yet, each rounded alone.
     */
    fun taxAt(
        declaration: InterestDeclaration,
        taxPercent: BigDecimal,
    ): BigDecimal

    /** What the approved declarations that draw on [appropriationId] come to together. */
    fun committed(
        organisationId: UUID,
        appropriationId: UUID,
    ): BigDecimal

    /**
     * Whether interest that a fiscal year bears, and that ends from [from] to [to], is declared
     * and not posted yet.
     */
    fun unposted(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): Boolean
}

/** One account's share, as a person reads it. */
data class InterestAllocation(
    val id: UUID,
    val depositAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    /** The balance, or the average of the balances, it is worked out on. */
    val basisAmount: BigDecimal,
    val gross: BigDecimal,
    val split: InterestSplit?,
    val postingJournalId: UUID?,
    val paidOn: LocalDate?,
    val paidRoute: InterestRoute?,
    val paymentJournalId: UUID?,
) {
    override fun toString(): String = "InterestAllocation(id=$id)"
}

/** What a gross amount became when it was taxed. */
data class InterestSplit(
    val withholdingTax: BigDecimal,
    val net: BigDecimal,
) {
    override fun toString(): String = "InterestSplit(redacted)"
}

/** What a year's interest came to: [owed] is posted, and neither paid nor withheld. */
data class DeclarationTotals(
    val accounts: Int,
    val gross: BigDecimal,
    val withholdingTax: BigDecimal,
    val paid: BigDecimal,
    val owed: BigDecimal,
) {
    override fun toString(): String = "DeclarationTotals(accounts=$accounts)"
}

/** What an account held on the days a basis asks for, added up. */
data class HeldDeposits(
    val accountId: UUID,
    val sum: BigDecimal,
) {
    override fun toString(): String = "HeldDeposits(accountId=$accountId)"
}

/** A share to record: [gross] on [basisAmount]. */
data class NewInterestAllocation(
    val accountId: UUID,
    val basisAmount: BigDecimal,
    val gross: BigDecimal,
) {
    override fun toString(): String = "NewInterestAllocation(accountId=$accountId)"
}

/** Shares of accounts in one branch, posted as one amount; [key] is the first of them. */
data class PostingBatch(
    val branchId: UUID,
    val allocationIds: List<UUID>,
    val gross: BigDecimal,
) {
    /** What names the batch for good: a posted share is in no later batch. */
    val key: UUID
        get() = allocationIds.first()

    override fun toString(): String = "PostingBatch(key=$key)"
}

/** A journal in the branch it is of. */
data class BranchJournal(
    val branchId: UUID,
    val journalEntryId: UUID,
)

/** The persistence port of `rebate_allocation` (`V131`) up to its posting. */
interface InterestAllocationStore {
    /**
     * What the next [limit] accounts of the declaration's product by id after [after] held on
     * [dates]. A movement that was undone, and its undoing, count for nothing; an account that is
     * closed was paid when it closed.
     */
    fun held(
        declaration: InterestDeclaration,
        dates: List<LocalDate>,
        after: UUID?,
        limit: Int,
    ): List<HeldDeposits>

    /** Whether an account of [productId] came in with an opening balance after [date]. */
    fun openedAfter(
        organisationId: UUID,
        productId: UUID,
        date: LocalDate,
    ): Boolean

    /** Records [shares]. */
    fun insert(
        declaration: InterestDeclaration,
        shares: List<NewInterestAllocation>,
    )

    /** The next shares to post, at most [limit] and all of one branch, or null. */
    fun nextToPost(
        declaration: InterestDeclaration,
        limit: Int,
    ): PostingBatch?

    /** Marks [batch] posted by [journalEntryId] on [on]. */
    fun posted(
        declaration: InterestDeclaration,
        batch: PostingBatch,
        journalEntryId: UUID,
        on: LocalDate,
    )

    /** Whether a share was paid or taxed already, as a member who left had theirs. */
    fun anyPaid(declaration: InterestDeclaration): Boolean

    /** The journals that posted the declaration. */
    fun journals(declaration: InterestDeclaration): List<BranchJournal>
}

/** A share of a year's interest the account is still owed; [untaxed] until the tax is withheld. */
data class DeclaredShare(
    val declarationId: UUID,
    val allocationId: UUID,
    val untaxed: Boolean,
)

/**
 * A share that is posted and not paid. [split] is known when a payment of it came back; [route] is
 * what the member chose, if they did.
 */
data class OwedInterest(
    val allocationId: UUID,
    val accountId: UUID,
    val memberId: UUID,
    val branchId: UUID,
    val gross: BigDecimal,
    val split: InterestSplit?,
    val attempt: Int,
    val route: InterestRoute?,
) {
    override fun toString(): String = "OwedInterest(allocationId=$allocationId)"
}

/**
 * The persistence port of the payment of `rebate_allocation` (`V131`). **Only the payment of
 * interest and what takes its payouts back may use it** (`DepositLedgerRuleTests`), because a
 * payment into the deposits themselves moves balances.
 */
interface InterestPaymentStore {
    /** Where the accounts that are still owed want it; [default] for those that did not say. */
    fun routes(
        declaration: InterestDeclaration,
        default: InterestRoute,
    ): Set<InterestRoute>

    /** The next [limit] shares by id after [after] that go by [route]; no lock is taken. */
    fun owed(
        declaration: InterestDeclaration,
        route: InterestRoute,
        default: InterestRoute,
        after: UUID?,
        limit: Int,
    ): List<OwedInterest>

    /**
     * Those of [allocationIds] that are still owed, by account and locked with their accounts, so
     * the way a member chose stays what it is here until they are paid. Of those that go into the
     * deposits themselves ([intoDeposits]) the balances are locked too, and closed ones are left
     * out.
     */
    fun lockOwed(
        declaration: InterestDeclaration,
        allocationIds: Set<UUID>,
        intoDeposits: Boolean,
    ): List<OwedInterest>

    /** Records how shares were split, by id; [withheld] posted the tax, where there was any. */
    fun taxed(
        declaration: InterestDeclaration,
        splits: Map<UUID, InterestSplit>,
        withheld: PaidWith?,
    )

    /** Marks [allocationIds] paid by [route] with [payment]. */
    fun paid(
        declaration: InterestDeclaration,
        allocationIds: Set<UUID>,
        route: InterestRoute,
        payment: PaidWith,
    )

    /** Adds the net of [allocationIds], paid with [payment], to their own accounts. */
    fun credit(
        declaration: InterestDeclaration,
        allocationIds: Set<UUID>,
        payment: PaidWith,
    )

    /** Which declaration the share [allocationId] is of. */
    fun declarationOf(
        organisationId: UUID,
        allocationId: UUID,
    ): UUID

    /**
     * Owes the share [allocationId] again; what was withheld stays withheld. That it was paid
     * until [reversal] took the payment back is kept.
     */
    fun returned(
        declaration: InterestDeclaration,
        allocationId: UUID,
        reversal: PaidWith,
    )
}

/** The journal of a payment, its date and who asked for it. */
data class PaidWith(
    val journalEntryId: UUID,
    val on: LocalDate,
    val actorId: UUID,
)
