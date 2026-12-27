package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The chart's currency and designation rules that no `CHECK` can state (`V48`, #122, ADR 0050
 * decisions 1, 6 and 10), for [ChartOfAccountsService]'s create and amend.
 *
 * An account holds one currency: an omitted one is the tenant's functional currency, an explicit
 * one must be a settlement currency. An income or expense account and the `FX_ROUNDING` account are
 * in the functional currency, which only the organisation row knows, and at most one live account
 * of a tenant holds a designation. A control account may be in any settlement currency (ADR 0056):
 * its sub-ledger proof compares in its own currency, and `uq_gl_account_control_kind` holds one per
 * class and currency. The service keeps the lock
 * protocol and decides when to ask; this holds no state and writes nothing.
 */
@Component
class GlAccountCurrencyPolicy(
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
) {
    /**
     * The currency a new account is created in: [requested], refused unless an amount can be
     * settled in it (`XXX`, the metals), or the functional currency when the caller named none.
     */
    fun currencyFor(
        organisationId: UUID,
        requested: String?,
    ): String = requested?.let(::requireSettlementCurrency) ?: functionalCurrencyOf(organisationId)

    /** [code] as an ISO 4217 settlement currency, or [MoneyPolicy.CURRENCY_INVALID]. */
    fun requireSettlementCurrency(code: String): String =
        MoneyPolicy.requireSettlementCurrency(code).currencyCode

    /**
     * The monetary flag a new account takes when the caller names none (`V54`, ADR 0055 decision
     * 2): `true` for an `ASSET` or a `LIABILITY`, as the migration's backfill, `false` otherwise.
     * The `INTER_BRANCH` account is never monetary (`V70`, ADR 0061 A1), so it defaults to `false`
     * whatever its class; an explicit `true` on it is refused by the shape rule.
     */
    fun monetaryDefault(
        accountClass: AccountClass,
        designation: GlAccountDesignation? = null,
    ): Boolean =
        designation != GlAccountDesignation.INTER_BRANCH && accountClass in MONETARY_CLASSES

    /**
     * Refuses [candidate] when its `FX_ROUNDING` or `FX_REVALUATION` shape is one
     * `chk_gl_account_designation_fx_rounding` would refuse as an untranslated `23514` or is not
     * functional, when it is an income or expense account not in the functional currency, or when
     * another live account of the tenant (any but [currentAccountId]) already holds its
     * designation. The functional currency is read only when one of the first two rules can apply.
     *
     * An income or expense account is functional because a year-end close must clear it with
     * one line (ADR 0050 decision 10): at different rates its transaction and functional balances
     * can differ in sign, or one be zero, and no line on a foreign account represents that.
     * Revaluation lifts the rule.
     */
    fun requireAdmissible(
        candidate: GlAccount,
        currentAccountId: UUID?,
    ) {
        requireMonetaryClass(candidate)
        requireBalanceWatchShape(candidate)
        if (candidate.designation != null || candidate.accountClass in PROFIT_AND_LOSS) {
            requireFunctionalWhereRequired(
                candidate,
                functionalCurrencyOf(candidate.organisationId),
            )
        }
        requireDesignationUnclaimed(candidate, currentAccountId)
    }

    private fun requireFunctionalWhereRequired(
        candidate: GlAccount,
        functionalCurrency: String,
    ) {
        requireDesignationShape(candidate, functionalCurrency)
        requireProfitAndLossFunctional(candidate, functionalCurrency)
    }

    /**
     * An approved account's monetary flag is a correction, not a re-approval (ADR 0055 decision
     * 2): the backfill can only default a foreign fixed asset to monetary, so the holder of
     * `gl_account.update` may set it right, through this audited path, **until** the account's
     * first revaluation line exists. After that it is fixed, because changing it would rewrite
     * what a closed period was revalued on. Read under the account lock the chart service holds, so
     * a run in flight either commits its line first (and this refuses) or waits for this write.
     */
    fun requireMonetaryFlagCorrectable(
        current: GlAccount,
        proposed: GlAccount,
    ) {
        if (proposed.isMonetary != current.isMonetary &&
            accounts.hasRevaluationLines(current.organisationId, current.id)
        ) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_MONETARY_FLAG_FIXED,
                safeDetail =
                    "The monetary flag is fixed once the account has been revalued: changing it " +
                        "would rewrite what a closed period was revalued on.",
            )
        }
    }

    /**
     * Only an `ASSET` or a `LIABILITY` is monetary (`V54`): `chk_gl_account_monetary_class` would
     * refuse it as an untranslated `23514`, and equity, income and expense are never retranslated.
     */
    private fun requireMonetaryClass(candidate: GlAccount) {
        if (candidate.isMonetary && candidate.accountClass !in MONETARY_CLASSES) {
            throw InvalidOperationException(
                code = PostingErrorCodes.GL_ACCOUNT_MONETARY_CLASS_INVALID,
                safeDetail =
                    "Only an asset or a liability account can be monetary: equity stays at its " +
                        "historical rate and income and expense accounts are functional only.",
            )
        }
    }

    /**
     * Only a postable, non-control asset or liability account is watched (`V56`):
     * `chk_gl_account_balance_watch_shape` would refuse it as an untranslated `23514`.
     */
    private fun requireBalanceWatchShape(candidate: GlAccount) {
        val watchable =
            candidate.accountClass in MONETARY_CLASSES &&
                candidate.usage == AccountUsage.POSTABLE &&
                !candidate.isControlAccount
        if (candidate.balanceWatch != null && !watchable) {
            throw InvalidOperationException(
                code = PostingErrorCodes.GL_ACCOUNT_BALANCE_WATCH_INVALID,
                safeDetail =
                    "Only a postable asset or liability account that is not a control account " +
                        "can be tagged for balance watch.",
            )
        }
    }

    /** Asked before the income-and-expense rule, so a foreign designated account is named. */
    private fun requireDesignationShape(
        candidate: GlAccount,
        functionalCurrency: String,
    ) {
        val designation = candidate.designation ?: return
        if (!canHold(designation, candidate, functionalCurrency)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID,
                safeDetail = shapeDetail(designation, functionalCurrency),
            )
        }
    }

    /** Whether [candidate] has the shape its [designation] asks for; `V48` onward check it too. */
    private fun canHold(
        designation: GlAccountDesignation,
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        when (designation) {
            GlAccountDesignation.FX_ROUNDING -> {
                canCarryRounding(candidate, functionalCurrency)
            }

            GlAccountDesignation.FX_REVALUATION,
            GlAccountDesignation.FX_REALISED,
            -> {
                canCarryRevaluation(candidate, functionalCurrency)
            }

            GlAccountDesignation.RETAINED_EARNINGS -> {
                canCarryRetainedEarnings(candidate, functionalCurrency)
            }

            GlAccountDesignation.STATUTORY_RESERVE -> {
                canCarryStatutoryReserve(candidate, functionalCurrency)
            }

            GlAccountDesignation.INTER_BRANCH -> {
                canCarryInterBranch(candidate, functionalCurrency)
            }

            GlAccountDesignation.RECEIPTS_CLEARING,
            GlAccountDesignation.PAYOUTS_CLEARING,
            -> {
                canCarryClearing(candidate, functionalCurrency)
            }

            GlAccountDesignation.CASH_OVER_SHORT -> {
                !candidate.isContraAccount && canCarryRevaluation(candidate, functionalCurrency)
            }
        }

    private fun shapeDetail(
        designation: GlAccountDesignation,
        functionalCurrency: String,
    ): String =
        when (designation) {
            GlAccountDesignation.FX_ROUNDING -> {
                "The FX-rounding account must be a postable income or expense account in the " +
                    "functional currency ($functionalCurrency) that allows manual posting and " +
                    "is not a control account."
            }

            GlAccountDesignation.FX_REVALUATION -> {
                "The FX-revaluation account must be a postable income or expense account in " +
                    "the functional currency ($functionalCurrency) that does not allow manual " +
                    "posting and is not a control account."
            }

            GlAccountDesignation.FX_REALISED -> {
                "The FX-realised account must be a postable income or expense account in " +
                    "the functional currency ($functionalCurrency) that does not allow manual " +
                    "posting and is not a control account."
            }

            GlAccountDesignation.RETAINED_EARNINGS -> {
                "The retained-earnings account must be a postable equity account in the " +
                    "functional currency ($functionalCurrency) that is not a contra or " +
                    "control account."
            }

            GlAccountDesignation.STATUTORY_RESERVE -> {
                "The statutory-reserve account must be a postable equity account in the " +
                    "functional currency ($functionalCurrency) that is not a contra or " +
                    "control account and does not allow manual posting."
            }

            GlAccountDesignation.INTER_BRANCH -> {
                "The inter-branch account must be a postable, unwatched asset or liability " +
                    "account in the functional currency ($functionalCurrency) that is not a " +
                    "contra, control, manual-posting or monetary account."
            }

            GlAccountDesignation.RECEIPTS_CLEARING,
            GlAccountDesignation.PAYOUTS_CLEARING,
            -> {
                "A receipts or payouts clearing account must be a postable asset or liability " +
                    "account in the functional currency ($functionalCurrency), under the " +
                    "clearing balance watch, that is not a contra, control or manual-posting " +
                    "account."
            }

            GlAccountDesignation.CASH_OVER_SHORT -> {
                "The cash over and short account must be a postable income or expense account " +
                    "in the functional currency ($functionalCurrency) that is not a contra, " +
                    "control or manual-posting account."
            }
        }

    private fun requireProfitAndLossFunctional(
        candidate: GlAccount,
        functionalCurrency: String,
    ) {
        if (candidate.accountClass in PROFIT_AND_LOSS &&
            candidate.currencyCode != functionalCurrency
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.PROFIT_AND_LOSS_ACCOUNT_CURRENCY_NOT_FUNCTIONAL,
                safeDetail =
                    "An income or expense account must be in the organisation's functional " +
                        "currency ($functionalCurrency): a year-end close could not clear a " +
                        "foreign balance. Record the transaction on a balance-sheet account.",
            )
        }
    }

    private fun canCarryRounding(
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        candidate.accountClass in PROFIT_AND_LOSS &&
            candidate.usage == AccountUsage.POSTABLE &&
            !candidate.isControlAccount &&
            candidate.manualPostingAllowed &&
            candidate.currencyCode == functionalCurrency

    /** The shape `chk_gl_account_designation_retained_earnings` holds, and functional. */
    private fun canCarryRetainedEarnings(
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        candidate.accountClass == AccountClass.EQUITY &&
            candidate.usage == AccountUsage.POSTABLE &&
            !candidate.isContraAccount &&
            !candidate.isControlAccount &&
            candidate.currencyCode == functionalCurrency

    /** The shape `chk_gl_account_designation_statutory_reserve` holds, and functional. */
    private fun canCarryStatutoryReserve(
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        canCarryRetainedEarnings(candidate, functionalCurrency) && !candidate.manualPostingAllowed

    /**
     * The shape `chk_gl_account_designation_inter_branch` holds, and functional. The monetary flag
     * and the watch are in the CHECK, so an explicit `true` on the account is refused here too.
     */
    private fun canCarryInterBranch(
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        candidate.accountClass in MONETARY_CLASSES &&
            candidate.usage == AccountUsage.POSTABLE &&
            !candidate.isContraAccount &&
            !candidate.isControlAccount &&
            !candidate.manualPostingAllowed &&
            !candidate.isMonetary &&
            candidate.balanceWatch == null &&
            candidate.currencyCode == functionalCurrency

    /** The shape `chk_gl_account_designation_payments_clearing` holds, and functional. */
    private fun canCarryClearing(
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        candidate.accountClass in MONETARY_CLASSES &&
            candidate.usage == AccountUsage.POSTABLE &&
            !candidate.isContraAccount &&
            !candidate.isControlAccount &&
            !candidate.manualPostingAllowed &&
            candidate.balanceWatch == BalanceWatchKind.CLEARING &&
            candidate.currencyCode == functionalCurrency

    /** The shape `chk_gl_account_designation_fx_revaluation` holds, and functional. */
    private fun canCarryRevaluation(
        candidate: GlAccount,
        functionalCurrency: String,
    ): Boolean =
        candidate.accountClass in PROFIT_AND_LOSS &&
            candidate.usage == AccountUsage.POSTABLE &&
            !candidate.isControlAccount &&
            !candidate.manualPostingAllowed &&
            candidate.currencyCode == functionalCurrency

    /**
     * Refuses a designation another live account of the tenant already holds, naming that account.
     * `uq_gl_account_designation` enforces it; this states it first, as the service does for a
     * sub-ledger class, and the service translates the index's own refusal to the same code.
     */
    private fun requireDesignationUnclaimed(
        candidate: GlAccount,
        currentAccountId: UUID?,
    ) {
        val designation = candidate.designation ?: return
        val holder = accounts.findDesignated(candidate.organisationId, designation)
        if (holder != null && holder.id != currentAccountId) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN,
                safeDetail =
                    "Account ${holder.code.value} is already this organisation's $designation " +
                        "account.",
            )
        }
    }

    /** The tenant's functional currency, or the refusal every accounting service gives. */
    private fun functionalCurrencyOf(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    private companion object {
        /**
         * The profit-and-loss classes: the only ones an FX-rounding account may have (`V48`'s
         * shape `CHECK`), and the ones that must be functional (ADR 0050 decision 10).
         */
        val PROFIT_AND_LOSS = setOf(AccountClass.INCOME, AccountClass.EXPENSE)

        /** The classes `chk_gl_account_monetary_class` admits as monetary (`V54`). */
        val MONETARY_CLASSES = setOf(AccountClass.ASSET, AccountClass.LIABILITY)
    }
}
