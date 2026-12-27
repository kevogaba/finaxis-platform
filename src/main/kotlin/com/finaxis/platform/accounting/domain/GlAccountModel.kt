package com.finaxis.platform.accounting.domain

import com.finaxis.platform.accounting.ControlSubledgerKind
import java.util.UUID

/**
 * The five account classes, and the side each one's balance normally sits on.
 *
 * The mapping is accounting's, not this platform's: an asset or an expense increases on the debit
 * side, everything else on the credit side. `gl_account.normal_balance` is a generated column over
 * exactly this pairing and the contra flag, so this enum and the column cannot drift.
 */
enum class AccountClass(
    val impliedNormalBalance: NormalBalance,
) {
    /** Resources the tenant controls. */
    ASSET(NormalBalance.DEBIT),

    /** Obligations the tenant owes. */
    LIABILITY(NormalBalance.CREDIT),

    /** Residual interest in the assets after liabilities. */
    EQUITY(NormalBalance.CREDIT),

    /** Inflows that increase equity other than contributions. */
    INCOME(NormalBalance.CREDIT),

    /** Outflows that decrease equity other than distributions. */
    EXPENSE(NormalBalance.DEBIT),
}

/** The side of a GL account that increases its balance. */
enum class NormalBalance {
    /** Increased by debits. */
    DEBIT,

    /** Increased by credits. */
    CREDIT,
}

/**
 * Whether an account groups other accounts or can receive journal lines.
 *
 * Only a `HEADER` account may be a parent, and `fk_gl_account_parent_same_organisation` enforces
 * that at the database over a generated column — so this distinction is a schema guarantee rather
 * than an application convention.
 */
enum class AccountUsage {
    /** Groups other accounts. Never receives a journal line and never takes a manual entry. */
    HEADER,

    /** Can receive journal lines. Never has children. */
    POSTABLE,
}

/**
 * The GL-account lifecycle.
 *
 * There is deliberately no `REJECTED`: `uq_gl_account_organisation_code` makes an account code
 * unique per tenant, so a terminal rejected row would hold its code forever and the second attempt
 * at the same account could not reuse it. Rejection returns the account to [DRAFT] with a reason.
 * Issue #38 declares the transitions between these states; this enum is only the state set, and it
 * matches `chk_gl_account_status` exactly.
 */
enum class GlAccountStatus {
    /** Being prepared. Editable, and where a rejected account returns to. */
    DRAFT,

    /** Submitted and awaiting a checker who is not the maker. */
    PENDING_APPROVAL,

    /** Approved and in use. The only status a posting may target. */
    ACTIVE,

    /** Withdrawn from use without being deleted. History that references it stays valid. */
    INACTIVE,

    /**
     * A draft an administrator cancelled because its author could no longer act (#390). Terminal,
     * never posted to, and it frees its code: `uq_gl_account_organisation_code` does not count it.
     */
    CANCELLED,
}

/**
 * A role in the tenant's chart that exactly one live account holds (`gl_account.designation`,
 * `V48`).
 *
 * A closed set, as `chk_gl_account_designation` is: a designation is set on a `DRAFT`, approved
 * with the account and fixed once it is `ACTIVE`, at most one account per tenant holds each value
 * (`uq_gl_account_designation`, which a `CANCELLED` draft does not count), and the designated
 * account cannot be deactivated. #370 adds `RETAINED_EARNINGS` to the same column.
 */
enum class GlAccountDesignation {
    /**
     * The account a caller posts a cross-currency rounding residue to (ADR 0050 decision 6): an
     * `INCOME` or `EXPENSE`, `POSTABLE`, non-control account that allows manual posting, in the
     * tenant's functional currency.
     */
    FX_ROUNDING,

    /**
     * The one account a period-end revaluation books its net gain or loss to (`V54`, ADR 0055
     * decision 4): an `INCOME` or `EXPENSE`, `POSTABLE`, non-control account that does **not**
     * allow manual posting, in the tenant's functional currency. Only a `REVALUATION` journal, its
     * reversal and a year-end close may post to it (`GlAccountPostingPolicy`).
     */
    FX_REVALUATION,

    /**
     * The one net account the engine books a settlement's realised gain or loss to (`V57`, ADR
     * 0058 decision 7): an `INCOME` or `EXPENSE`, `POSTABLE`, non-control account that does **not**
     * allow manual posting, in the tenant's functional currency. Only the engine's derived
     * realised line, the reversal of one and a year-end close may post to it
     * (`GlAccountPostingPolicy`).
     */
    FX_REALISED,

    /**
     * The one equity account the statutory share of a surplus is transferred to (`V74`, #524,
     * ADR 0061 D11): an `EQUITY`, `POSTABLE`, non-contra, non-control account in the functional
     * currency that does **not** allow manual posting. Only an appropriation, an opening and a
     * reversal post to it (`GlAccountPostingPolicy`).
     */
    STATUTORY_RESERVE,

    /**
     * The one equity account a year-end close moves the year's earnings into (`V58`, ADR 0059
     * decision 3): an `EQUITY`, `POSTABLE`, non-contra, non-control account in the tenant's
     * functional currency. Only a close, an appropriation, an opening and a reversal post to it
     * (#524, ADR 0061 A7); `manual_posting_allowed` is not constrained by the schema.
     */
    RETAINED_EARNINGS,

    /**
     * The tenant's clearing account for a posting that spans branches (`V70`, ADR 0061 A1): an
     * `ASSET` or `LIABILITY`, `POSTABLE`, non-contra, non-control, not manually postable, not
     * monetary and not watched, in the tenant's functional currency. Its balance nets to zero
     * across the tenant (ADR 0061 B2), so it is no monetary position. Only the engine's balancing
     * line and a reversal may post to it (`GlAccountPostingPolicy`).
     */
    INTER_BRANCH,

    /**
     * Where money received waits until it is allocated (`V113`, ADR 0067 M2): an `ASSET` or
     * `LIABILITY`, `POSTABLE`, non-contra, non-control account under the `CLEARING` balance watch
     * that does **not** allow manual posting, in the tenant's functional currency.
     */
    RECEIPTS_CLEARING,

    /** Where money a product released waits until it is paid out; [RECEIPTS_CLEARING]'s shape. */
    PAYOUTS_CLEARING,

    /**
     * The one account a till's excess or shortage goes to (`V113`, ADR 0067 M2): an `INCOME` or
     * `EXPENSE`, `POSTABLE`, non-contra, non-control account that does **not** allow manual
     * posting, in the tenant's functional currency.
     */
    CASH_OVER_SHORT,
}

/**
 * A tenant-unique chart-of-accounts code.
 *
 * Validated as a value object rather than as a bare `String` because it is the identifier an
 * accountant recognises, it is immutable once the account has financial use, and a stray space or
 * an empty string would otherwise reach `uq_gl_account_organisation_code` and occupy a code nobody
 * can type. Comparison is exact: `1010` and `1010 ` are the same code only because the value is
 * trimmed on the way in.
 */
@JvmInline
value class AccountCode(
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "An account code cannot be blank." }
        require(value.length <= MAX_LENGTH) {
            "An account code cannot exceed $MAX_LENGTH characters."
        }
        require(PATTERN.matches(value)) {
            "An account code may contain letters, digits, dots, dashes and underscores only."
        }
    }

    override fun toString(): String = value

    /** Bounds and the trimming constructor an [AccountCode] is built through. */
    companion object {
        /** Long enough for a deep numeric chart with separators, short enough to stay typeable. */
        const val MAX_LENGTH = 32

        private val PATTERN = Regex("^[A-Za-z0-9._-]+$")

        /** Trims surrounding whitespace before validating, so a pasted code is still usable. */
        fun of(raw: String): AccountCode = AccountCode(raw.trim())
    }
}

/**
 * A chart-of-accounts entry as the domain sees it.
 *
 * Deliberately not the jOOQ record: nothing outside
 * `com.finaxis.platform.accounting.adapter.outbound.persistence` may depend on a generated
 * accounting table, and an ArchUnit rule enforces it.
 *
 * `hasFinancialUse` is absent on purpose. Whether an account has ever received a journal line is a
 * read of `journal_line`, which issue #40 creates; the mutation rules that depend on it are stated
 * in [ChartHierarchyPolicy] and enforced where they are knowable today.
 *
 * [rowVersion] is the value the row was read at, and every update matches on it. It is not a
 * cosmetic counter: an edit and an approval touch the same row, and without the predicate the
 * edit's stale snapshot would write the pre-approval status back — leaving the row and
 * `gl_account_transition_log` disagreeing about whether the account was ever approved.
 *
 * [currencyCode] is the one ISO 4217 currency the account holds (`V48`, ADR 0050 decision 1): a
 * journal line on the account is in it, and it is frozen once one exists. It has no default on
 * purpose, as the column has none: every construction site states the currency it means.
 *
 * [isMonetary] (`V54`, ADR 0055 decision 2) says the account is retranslated at the closing rate
 * each period: only an `ASSET` or a `LIABILITY` may be, and only a foreign one is ever revalued.
 * The column has no default either; [com.finaxis.platform.accounting.application
 * .ChartOfAccountsService] fills it for a new account (`true` for those two classes, `false`
 * otherwise), and the constructor's `false` is for the fixtures that never revalue.
 *
 * [balanceWatch] (`V56`, #449) tags a postable, non-control asset or liability account whose
 * balance should stay near zero; null is not watched.
 */
data class GlAccount(
    val id: UUID,
    val organisationId: UUID,
    val code: AccountCode,
    val name: String,
    val accountClass: AccountClass,
    val usage: AccountUsage,
    val status: GlAccountStatus,
    val currencyCode: String,
    val parentAccountId: UUID? = null,
    val description: String? = null,
    val isContraAccount: Boolean = false,
    val manualPostingAllowed: Boolean = false,
    val statusReason: String? = null,
    val rowVersion: Long = 0,
    val isControlAccount: Boolean = false,
    val controlSubledgerKind: ControlSubledgerKind? = null,
    val designation: GlAccountDesignation? = null,
    val isMonetary: Boolean = false,
    val balanceWatch: BalanceWatchKind? = null,
) {
    /** True when the account may receive a journal line: `ACTIVE` and `POSTABLE`, both required. */
    val isPostable: Boolean
        get() = status == GlAccountStatus.ACTIVE && usage == AccountUsage.POSTABLE

    /**
     * The side that increases this account: the class-implied side, **inverted** when contra.
     *
     * Derived rather than stored, mirroring `gl_account.normal_balance`, which is a generated
     * column. Two reasons it is not a constructor field. It is a total function of two fields
     * already here, so an independent one would be a second source of truth that could disagree
     * with the row. And the earlier stored form was in fact wrong for every contra account: it
     * defaulted to `accountClass.impliedNormalBalance` whether or not the contra flag was set, so
     * a contra asset was created with a debit balance, and the schema check of the day - written
     * `is_contra_account OR normal_balance = ...` - was a disjunction that let the row through.
     */
    val normalBalance: NormalBalance
        get() =
            when {
                !isContraAccount -> accountClass.impliedNormalBalance
                accountClass.impliedNormalBalance == NormalBalance.DEBIT -> NormalBalance.CREDIT
                else -> NormalBalance.DEBIT
            }
}

/**
 * The editable fields of a [GlAccount], as the audit row names them.
 *
 * A closed vocabulary of constants and never data, which is what lets an audit row say *which*
 * fields an amendment changed without carrying a value: `audit_event` holds identifiers,
 * enumerations, dates, counts and lengths only (#366), and an account's name and description are
 * typed text.
 */
enum class GlAccountField {
    /** The tenant-unique account code. */
    CODE,

    /** The display name. Typed text, so an audit row carries its length and never the name. */
    NAME,

    /** The free-text description. */
    DESCRIPTION,

    /** `HEADER` or `POSTABLE`. */
    USAGE,

    /** The place in the chart: the parent account. */
    PARENT,

    /** Whether a manual journal may name the account. */
    MANUAL_POSTING,

    /** The control-account flag and its sub-ledger kind. */
    CONTROL_CLASSIFICATION,

    /** The one currency the account holds (`V48`). */
    CURRENCY,

    /** The account's [GlAccountDesignation], or its removal. */
    DESIGNATION,

    /** Whether the account is retranslated at the closing rate (`V54`). */
    MONETARY,

    /** The balance-watch tag, or its removal (`V56`, #449). */
    BALANCE_WATCH,
}

/**
 * The fields [other] changes relative to this account, in [GlAccountField]'s order.
 *
 * Only what an amendment can touch: the status and the row version are never an amendment's, and
 * the class and the contra flag have no mutation API, so none of them is a field here.
 */
fun GlAccount.changedFieldsTo(other: GlAccount): List<GlAccountField> =
    chartFieldsChangedTo(other) + denominationFieldsChangedTo(other)

/** What an amendment changes of the account's place and behaviour in the chart. */
private fun GlAccount.chartFieldsChangedTo(other: GlAccount): List<GlAccountField> =
    buildList {
        if (code != other.code) add(GlAccountField.CODE)
        if (name != other.name) add(GlAccountField.NAME)
        if (description != other.description) add(GlAccountField.DESCRIPTION)
        if (usage != other.usage) add(GlAccountField.USAGE)
        if (parentAccountId != other.parentAccountId) add(GlAccountField.PARENT)
        if (manualPostingAllowed != other.manualPostingAllowed) add(GlAccountField.MANUAL_POSTING)
        if (isControlAccount != other.isControlAccount ||
            controlSubledgerKind != other.controlSubledgerKind
        ) {
            add(GlAccountField.CONTROL_CLASSIFICATION)
        }
    }

/**
 * What an amendment changes of the account's currency, designation (`V48`) and monetary flag
 * (`V54`), in that order.
 */
private fun GlAccount.denominationFieldsChangedTo(other: GlAccount): List<GlAccountField> =
    buildList {
        if (currencyCode != other.currencyCode) add(GlAccountField.CURRENCY)
        if (designation != other.designation) add(GlAccountField.DESIGNATION)
        if (isMonetary != other.isMonetary) add(GlAccountField.MONETARY)
        if (balanceWatch != other.balanceWatch) add(GlAccountField.BALANCE_WATCH)
    }
