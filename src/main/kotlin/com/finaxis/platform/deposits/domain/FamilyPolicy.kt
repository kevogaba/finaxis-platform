package com.finaxis.platform.deposits.domain

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountRole
import java.time.LocalDate

/**
 * Everything that differs between the two families (ADR 0068 D3). It is the only place that asks
 * which family a deposit is of: a service is given a policy and follows it, and
 * `DepositFamilyRuleTests` refuses any other use of a family's name. A route hands its own family's
 * policy to the service, so no route reaches the other family's rows.
 */
sealed interface FamilyPolicy {
    /** The family this policy speaks for. */
    val family: DepositFamily

    /** The types a product of the family may have. */
    val productTypes: Set<DepositProductType>

    /** The role the family's balances are posted through. */
    val controlRole: AccountRole

    /** The control account that role must be mapped to. */
    val controlKind: ControlSubledgerKind

    /** The control accounts other roles of the family must be mapped to. */
    val otherControls: Map<AccountRole, ControlSubledgerKind>

    /** The code that lets a person read the family's products. */
    val productView: String

    /** The code that lets a person create a product and propose its terms. */
    val productPropose: String

    /** The code that lets a person decide on terms. */
    val productApprove: String

    /** The code that lets a person read the family's accounts, at their branch. */
    val accountView: String

    /** The code that lets a person open an account, change it and ask for an act on it. */
    val accountMaintain: String

    /** The code that lets a person decide on an act on an account. */
    val accountApprove: String

    /** What the number of an account of the family starts with. */
    val numberPrefix: String

    /** Whether a member has at most one account of each product. */
    val oneAccountEach: Boolean

    /** What posts money received for an account. */
    val creditEvent: DepositPostingEvent

    /** What posts money paid out to a member who stays, or null when none is. */
    val withdrawalEvent: DepositPostingEvent?

    /** What posts money that pays what the member owes, or null when none may. */
    val obligationEvent: DepositPostingEvent?

    /** What posts the balance that goes back to a member who leaves. */
    val refundEvent: DepositPostingEvent

    /** What posts each part of a loan that money of the family pays (ADR 0068 N11). */
    val offsetEvents: Map<OffsetPart, DepositPostingEvent>

    /** The code that lets a person ask for, and decide on, paying a loan from an account. */
    val offsetManage: String

    /** Whether members are asked to pay into an account each month (ADR 0068 N4). */
    val askedMonthly: Boolean

    /** What posts money that moves to an account of [other], or null when none may. */
    fun transferTo(other: FamilyPolicy): DepositPostingEvent?

    /**
     * Whether money may leave an account of [type] with [terms] on [date]. That a term deposit
     * keeps it while its term runs is the account's to say (#596).
     */
    fun paysOut(
        type: DepositProductType,
        terms: DepositTerms,
        date: LocalDate,
    ): Boolean

    /** The types whose accounts earn interest day by day (ADR 0068 N5). */
    val accruingTypes: Set<DepositProductType>

    /** Whether the family's interest is declared for a whole year (ADR 0068 N6). */
    val declaresInterest: Boolean

    /** Whether an account nobody uses turns dormant, and its money unclaimed (ADR 0068 N10). */
    val goesUnclaimed: Boolean

    /** The columns of a file of the family's opening balances, in order (ADR 0068 N14). */
    val openingColumns: List<OpeningColumn>

    /** What the accounts are called where all that a member holds is listed. */
    val holdingKind: String

    /** The first thing wrong with [details] of an account of a [type] product, or null. */
    fun problemWithDetails(
        type: DepositProductType,
        details: DepositAccountDetails,
        currencyCode: String,
        today: LocalDate,
    ): String?

    /** The events a product of [type] with [terms] can post. */
    fun events(
        type: DepositProductType,
        terms: DepositTerms,
    ): Set<DepositPostingEvent>

    /** The first thing wrong with [terms] for a product of [type], or null. */
    fun problemWith(
        type: DepositProductType,
        terms: DepositTerms,
        currencyCode: String,
    ): String?

    /** Finds the policy of a family. */
    companion object {
        /** Every policy. */
        val all: List<FamilyPolicy>
            get() = DepositFamily.entries.map(::of)

        /** The one family whose money can go unclaimed. */
        val unclaimed: FamilyPolicy
            get() = all.single { it.goesUnclaimed }

        /** The policy of [family]. */
        fun of(family: DepositFamily): FamilyPolicy =
            when (family) {
                DepositFamily.BOSA -> BosaPolicy
                DepositFamily.FOSA -> SavingsPolicy
            }
    }
}

/**
 * Non-withdrawable member deposits: one product type, interest declared once a year at a rate set
 * then, and nothing that only a withdrawable account has.
 */
data object BosaPolicy : FamilyPolicy {
    override val family = DepositFamily.BOSA
    override val productTypes = setOf(DepositProductType.MEMBER_DEPOSIT)
    override val controlRole = AccountRole.MEMBER_DEPOSITS
    override val controlKind = ControlSubledgerKind.MEMBER_DEPOSITS
    override val otherControls = emptyMap<AccountRole, ControlSubledgerKind>()
    override val productView = DepositPermissions.BOSA_PRODUCT_VIEW
    override val productPropose = DepositPermissions.BOSA_PRODUCT_PROPOSE
    override val productApprove = DepositPermissions.BOSA_PRODUCT_APPROVE
    override val accountView = DepositPermissions.BOSA_DEPOSIT_VIEW
    override val accountMaintain = DepositPermissions.BOSA_DEPOSIT_MAINTAIN
    override val accountApprove = DepositPermissions.BOSA_DEPOSIT_APPROVE
    override val numberPrefix = "D-"
    override val oneAccountEach = true
    override val creditEvent = DepositPostingEvent.BOSA_CONTRIBUTION
    override val withdrawalEvent: DepositPostingEvent? = null
    override val obligationEvent: DepositPostingEvent? = null
    override val refundEvent = DepositPostingEvent.BOSA_REFUND
    override val offsetEvents =
        mapOf(
            OffsetPart.PRINCIPAL to DepositPostingEvent.BOSA_OFFSET_PRINCIPAL,
            OffsetPart.INTEREST to DepositPostingEvent.BOSA_OFFSET_INTEREST,
            OffsetPart.FEES to DepositPostingEvent.BOSA_OFFSET_FEES,
        )
    override val offsetManage = DepositPermissions.BOSA_DEPOSIT_OFFSET
    override val askedMonthly = true
    override val accruingTypes = emptySet<DepositProductType>()
    override val declaresInterest = true
    override val goesUnclaimed = false
    override val openingColumns =
        listOf(
            OpeningColumn.MEMBER_NUMBER,
            OpeningColumn.PRODUCT_CODE,
            OpeningColumn.AMOUNT,
            OpeningColumn.MONTHLY_AMOUNT,
        )
    override val holdingKind = "MEMBER_DEPOSITS"

    override fun transferTo(other: FamilyPolicy): DepositPostingEvent? = null

    override fun paysOut(
        type: DepositProductType,
        terms: DepositTerms,
        date: LocalDate,
    ): Boolean = false

    override fun problemWithDetails(
        type: DepositProductType,
        details: DepositAccountDetails,
        currencyCode: String,
        today: LocalDate,
    ): String? =
        "Member deposits have no name, child or target."
            .takeIf { details != DepositAccountDetails() }

    override fun events(
        type: DepositProductType,
        terms: DepositTerms,
    ): Set<DepositPostingEvent> =
        setOf(
            DepositPostingEvent.BOSA_CONTRIBUTION,
            DepositPostingEvent.BOSA_REFUND,
            DepositPostingEvent.REFUND_RETURNED,
            DepositPostingEvent.REFUND_PAYOUT,
        ) + offsetEvents.values

    override fun problemWith(
        type: DepositProductType,
        terms: DepositTerms,
        currencyCode: String,
    ): String? =
        firstProblem(
            (terms.interestPayment == InterestPayment.YEARLY) to
                "The interest on member deposits is paid once a year.",
            (terms.rateTiers.isEmpty() && terms.tierMethod == null) to
                "The rate on member deposits is declared each year, not stated by the product.",
            (terms.minimumBalance.signum() == 0 && terms.hasNoAccessRules() && terms.hasNoTerm()) to
                "Member deposits are not withdrawn, so they have no withdrawal, charge, " +
                "dormancy or term rules.",
            amountsFit(terms, currencyCode),
        )
}

/** Withdrawable savings, and term deposits, which are withdrawn when their term ends. */
data object SavingsPolicy : FamilyPolicy {
    override val family = DepositFamily.FOSA
    override val productTypes = DepositProductType.entries.toSet() - BosaPolicy.productTypes
    override val controlRole = AccountRole.SAVINGS_DEPOSITS
    override val controlKind = ControlSubledgerKind.SAVINGS_DEPOSITS
    override val otherControls =
        mapOf(AccountRole.INTEREST_PAYABLE to ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE)
    override val productView = DepositPermissions.SAVINGS_PRODUCT_VIEW
    override val productPropose = DepositPermissions.SAVINGS_PRODUCT_PROPOSE
    override val productApprove = DepositPermissions.SAVINGS_PRODUCT_APPROVE
    override val accountView = DepositPermissions.SAVINGS_VIEW
    override val accountMaintain = DepositPermissions.SAVINGS_MAINTAIN
    override val accountApprove = DepositPermissions.SAVINGS_APPROVE
    override val numberPrefix = "S-"
    override val oneAccountEach = false
    override val creditEvent = DepositPostingEvent.SAVINGS_DEPOSIT
    override val withdrawalEvent = DepositPostingEvent.SAVINGS_WITHDRAWAL
    override val obligationEvent = DepositPostingEvent.SAVINGS_TO_OBLIGATION
    override val refundEvent = DepositPostingEvent.SAVINGS_REFUND
    override val offsetEvents =
        mapOf(
            OffsetPart.PRINCIPAL to DepositPostingEvent.SAVINGS_OFFSET_PRINCIPAL,
            OffsetPart.INTEREST to DepositPostingEvent.SAVINGS_OFFSET_INTEREST,
            OffsetPart.FEES to DepositPostingEvent.SAVINGS_OFFSET_FEES,
        )
    override val offsetManage = DepositPermissions.SAVINGS_OFFSET
    override val askedMonthly = false
    override val accruingTypes = productTypes
    override val declaresInterest = false
    override val goesUnclaimed = true
    override val openingColumns = OpeningColumn.entries - OpeningColumn.MONTHLY_AMOUNT
    override val holdingKind = "SAVINGS"

    override fun transferTo(other: FamilyPolicy): DepositPostingEvent =
        if (other == BosaPolicy) {
            DepositPostingEvent.SAVINGS_TO_BOSA
        } else {
            DepositPostingEvent.SAVINGS_TRANSFER
        }

    /** Not from a holiday account outside its months. */
    override fun paysOut(
        type: DepositProductType,
        terms: DepositTerms,
        date: LocalDate,
    ): Boolean {
        val from = terms.withdrawalsFrom
        val to = terms.withdrawalsTo
        val month = date.monthValue
        return when {
            from == null || to == null -> true
            from <= to -> month in from..to
            else -> month >= from || month <= to
        }
    }

    override fun problemWithDetails(
        type: DepositProductType,
        details: DepositAccountDetails,
        currencyCode: String,
        today: LocalDate,
    ): String? = savingsDetailsProblem(type, details, currencyCode, today)

    override fun events(
        type: DepositProductType,
        terms: DepositTerms,
    ): Set<DepositPostingEvent> =
        buildSet {
            add(DepositPostingEvent.SAVINGS_DEPOSIT)
            add(DepositPostingEvent.SAVINGS_WITHDRAWAL)
            add(DepositPostingEvent.SAVINGS_TRANSFER)
            add(DepositPostingEvent.SAVINGS_REFUND)
            add(DepositPostingEvent.REFUND_RETURNED)
            add(DepositPostingEvent.REFUND_PAYOUT)
            addAll(offsetEvents.values)
            // Also without interest: an account may still be owed some, from earlier terms or the
            // books it was brought in from.
            add(DepositPostingEvent.SAVINGS_INTEREST_ACCRUED)
            add(DepositPostingEvent.SAVINGS_INTEREST_PAID)
            add(DepositPostingEvent.SAVINGS_INTEREST_TAX)
            if (type in TERM_TYPES) {
                add(DepositPostingEvent.SAVINGS_INTEREST_FORFEITED)
            } else {
                add(DepositPostingEvent.SAVINGS_TO_BOSA)
                add(DepositPostingEvent.SAVINGS_TO_OBLIGATION)
            }
            if (terms.charges != null) add(DepositPostingEvent.SAVINGS_CHARGE)
        }

    override fun problemWith(
        type: DepositProductType,
        terms: DepositTerms,
        currencyCode: String,
    ): String? = savingsTermsProblem(type, terms, currencyCode)
}
