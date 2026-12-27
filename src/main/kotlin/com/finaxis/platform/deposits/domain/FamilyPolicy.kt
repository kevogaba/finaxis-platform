package com.finaxis.platform.deposits.domain

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountRole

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

    /** The code that lets a person read the family's products. */
    val productView: String

    /** The code that lets a person create a product and propose its terms. */
    val productPropose: String

    /** The code that lets a person decide on terms. */
    val productApprove: String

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
    override val productView = DepositPermissions.BOSA_PRODUCT_VIEW
    override val productPropose = DepositPermissions.BOSA_PRODUCT_PROPOSE
    override val productApprove = DepositPermissions.BOSA_PRODUCT_APPROVE

    override fun events(
        type: DepositProductType,
        terms: DepositTerms,
    ): Set<DepositPostingEvent> =
        setOf(
            DepositPostingEvent.BOSA_CONTRIBUTION,
            DepositPostingEvent.BOSA_REFUND,
            DepositPostingEvent.REFUND_RETURNED,
            DepositPostingEvent.BOSA_OFFSET_PRINCIPAL,
            DepositPostingEvent.BOSA_OFFSET_INTEREST,
            DepositPostingEvent.BOSA_OFFSET_FEES,
        )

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
    private val OFFSETS =
        setOf(
            DepositPostingEvent.SAVINGS_OFFSET_PRINCIPAL,
            DepositPostingEvent.SAVINGS_OFFSET_INTEREST,
            DepositPostingEvent.SAVINGS_OFFSET_FEES,
        )

    override val family = DepositFamily.FOSA
    override val productTypes = DepositProductType.entries.toSet() - BosaPolicy.productTypes
    override val controlRole = AccountRole.SAVINGS_DEPOSITS
    override val controlKind = ControlSubledgerKind.SAVINGS_DEPOSITS
    override val productView = DepositPermissions.SAVINGS_PRODUCT_VIEW
    override val productPropose = DepositPermissions.SAVINGS_PRODUCT_PROPOSE
    override val productApprove = DepositPermissions.SAVINGS_PRODUCT_APPROVE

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
            addAll(OFFSETS)
            if (terms.interestPayment != InterestPayment.NONE) {
                add(DepositPostingEvent.SAVINGS_INTEREST_ACCRUED)
                add(DepositPostingEvent.SAVINGS_INTEREST_PAID)
            }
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
