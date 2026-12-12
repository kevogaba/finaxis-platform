package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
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
 * one must be a settlement currency. A control account, an income or expense account and the
 * `FX_ROUNDING` account are in the functional currency, which only the organisation row knows,
 * and at most one live account of a tenant holds a designation. The service keeps the lock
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
     * Refuses [candidate] when it is a control account not in the functional currency, when its
     * `FX_ROUNDING` shape is one `chk_gl_account_designation_fx_rounding` would refuse as an
     * untranslated `23514` or is not functional, when it is an income or expense account not in
     * the functional currency, or when another live account of the tenant (any but
     * [currentAccountId]) already holds its designation. The functional currency is read only
     * when one of the first three rules can apply.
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
        if (candidate.isControlAccount ||
            candidate.designation != null ||
            candidate.accountClass in PROFIT_AND_LOSS
        ) {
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
        requireControlFunctional(candidate, functionalCurrency)
        requireRoundingShape(candidate, functionalCurrency)
        requireProfitAndLossFunctional(candidate, functionalCurrency)
    }

    private fun requireControlFunctional(
        candidate: GlAccount,
        functionalCurrency: String,
    ) {
        if (candidate.isControlAccount && candidate.currencyCode != functionalCurrency) {
            throw InvalidOperationException(
                code = PostingErrorCodes.CONTROL_ACCOUNT_CURRENCY_NOT_FUNCTIONAL,
                safeDetail =
                    "A control account must be in the organisation's functional currency " +
                        "($functionalCurrency): its sub-ledger proof compares functional balances.",
            )
        }
    }

    /** Asked before the income-and-expense rule, so a foreign rounding account names its shape. */
    private fun requireRoundingShape(
        candidate: GlAccount,
        functionalCurrency: String,
    ) {
        if (candidate.designation == GlAccountDesignation.FX_ROUNDING &&
            !canCarryRounding(candidate, functionalCurrency)
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.GL_ACCOUNT_DESIGNATION_INVALID,
                safeDetail =
                    "The FX-rounding account must be a postable income or expense account in " +
                        "the functional currency ($functionalCurrency) that allows manual " +
                        "posting and is not a control account.",
            )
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
    }
}
