package com.finaxis.platform.accounting

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The subsidiary-ledger classes a general-ledger control account can represent.
 *
 * Matches `chk_gl_account_control_kind` exactly. Each is the aggregate financial position of one
 * product-owned ledger; the product module that owns that ledger is the one that answers for it
 * through [SubledgerProofProvider].
 */
enum class ControlSubledgerKind {
    /** Withdrawable savings and term deposits (FOSA) - a liability control. */
    SAVINGS_DEPOSITS,

    /** Non-withdrawable member deposits (BOSA) - a liability control (ADR 0068 N2). */
    MEMBER_DEPOSITS,

    /** Member share capital - an equity control. */
    SHARE_CAPITAL,

    /** Outstanding loan principal - an asset control. */
    LOAN_PRINCIPAL,

    /** Interest earned but not yet received. */
    ACCRUED_INTEREST_RECEIVABLE,

    /** Interest owed but not yet paid. */
    ACCRUED_INTEREST_PAYABLE,

    /** Cash held by tellers. */
    TELLER_CASH,

    /** Unallocated or in-transit amounts awaiting classification. */
    SUSPENSE,

    /** What is set aside for loans that may not come back - a contra-asset control (ADR 0070). */
    LOAN_LOSS_PROVISION,

    /** Interest that borrowers owe and that is no income until they pay it (ADR 0070 N6). */
    INTEREST_IN_SUSPENSE,
}

/**
 * The scope of a proof: one control class, one tenant, optionally one branch, as of a date.
 *
 * **A null [branchId] means every branch of the tenant, head office and unassigned positions
 * included - not head office.** That is the meaning it has on the general-ledger side of the proof
 * (`LedgerBalanceQuery`), and the opposite of what a null `branch_id` means on a journal line or a
 * projection row, where it identifies a head-office or tenant-level posting. A provider that reads
 * null as head office reports a fraction of its ledger, and every default, tenant-wide
 * reconciliation becomes a permanent `BREAK`. A named branch is only that branch.
 * `SubledgerProofContract` fails a provider that gets this wrong.
 *
 * **[currencyCode] is the currency the aggregate is denominated in** (ADR 0056): the control
 * account's own currency, the functional currency for a functional account. A provider answers for
 * the positions it holds **in that currency and no others**, and echoes it back in
 * [SubledgerAggregate.currencyCode]. One that holds no position in it answers a zero balance and a
 * zero count in that currency; one that ignores the currency and answers a functional total is
 * refused (`accounting.currency_not_supported`) or, worse, produces a permanent `BREAK`.
 * `SubledgerProofContract` fails a provider that gets this wrong.
 *
 * There is deliberately no account here. A tenant has at most one control account per class and
 * currency - `uq_gl_account_control_kind` - so the pair identifies the position being proven, and a
 * provider that had to be told which account to answer for would be choosing general-ledger
 * accounts, which `INV-11` reserves to accounting. Widening this with an account or partition key
 * is the change to make when a product module genuinely partitions one class and currency across
 * accounts; narrowing it later would not be.
 */
data class SubledgerProofQuery(
    val organisationId: UUID,
    val branchId: UUID?,
    val kind: ControlSubledgerKind,
    val asOfDate: LocalDate,
    val currencyCode: String,
    val snapshotId: String,
)

/**
 * What the owning module says its subsidiary ledger totalled in the scope asked for.
 *
 * [balance] is **signed in the general ledger's convention** - debits positive, credits negative -
 * so a savings module reports member deposits of 1,000 as `-1000`, and equality with the control
 * account is a subtraction rather than a rule about account classes.
 *
 * [detail] is drill-down for an investigator, and it is **checked before it is stored** (#366):
 * references, counts, flags and dates only, never a name, an address, a document text or any other
 * personal data. It lands on an evidence row nobody can edit and is returned to every
 * `reconciliation.view` holder. The contract, enforced by
 * [com.finaxis.platform.accounting.application.reconciliation.SubledgerDetailPolicy]:
 *
 * - at most 16 entries;
 * - every key an identifier, `[A-Za-z][A-Za-z0-9_]{0,63}`;
 * - every value `null`, a boolean, an integer or decimal number, a UUID, a date, or a token of at
 *   most 64 characters from `[A-Za-z0-9_.:/+-]` (so `SAV-000042` and `2026-01-01` pass, a sentence
 *   with a space does not). Nested objects, lists and binary floating point are refused.
 *
 * A violation fails the proof with `accounting.subledger_detail_invalid` and writes no run row: it
 * is refused, not trimmed, so a provider learns its contract is wrong. The check is on shape and
 * size, not a personal-data detector, so keeping a person's data out of a token field is the
 * provider's own responsibility. Accounting writes its own keys after the provider's
 * (`positionCount`, `snapshotId`, `toleranceSource`, `glCheckpointDate` and
 * `glProjectionWatermark`) and drops a provider's entry under any of them.
 */
data class SubledgerAggregate(
    val balance: BigDecimal,
    val currencyCode: String,
    val positionCount: Long,
    val detail: Map<String, Any?> = emptyMap(),
)

/**
 * Accounting-owned port a product module implements to prove its subsidiary ledger against the
 * general ledger (`INV-14`).
 *
 * The contract is deliberately narrow and read-only. Accounting asks *"what did your ledger total,
 * in this scope, as of this date"*, receives one aggregate, and never reaches into the module's
 * persistence. The module never reaches into accounting's. `shares` implements it for
 * `SHARE_CAPITAL` (#557) and `payments` for `TELLER_CASH` (#574).
 * `SubledgerProofProviderRegistry` resolves providers by [supports] and
 * validates every registration once at startup, and a control class with no provider is reported
 * per run rather than silently matched.
 */
interface SubledgerProofProvider {
    /**
     * A stable name recorded on every run this provider answers, e.g. `savings`.
     *
     * Must match [PROVIDER_NAME_PATTERN], which is
     * `chk_control_account_reconciliation_run_provider` verbatim. The registry checks every
     * provider at startup, so a name the evidence row would reject fails the context rather than
     * every insertion at the end of a proof that has already done both of its reads.
     */
    val providerName: String

    /**
     * Whether this provider owns the subsidiary ledger for [kind].
     *
     * Must be a pure, cheap, constant answer - no database, no configuration read, no ambient
     * context. The registry asks it once per control class while the application context is still
     * building, so a `supports` that reached for a `DataSource` or a tenant would either deadlock
     * startup or answer differently later, and ownership of a subsidiary ledger would stop being
     * a fixed fact about the module.
     */
    fun supports(kind: ControlSubledgerKind): Boolean

    /**
     * The ledger's aggregate in the scope asked for, or null when the scope has no positions.
     *
     * **The implementation must read [SubledgerProofQuery.snapshotId]'s snapshot, not the newest
     * committed state.** Accounting reads the general-ledger side of the proof from that snapshot,
     * and a provider observing a later one turns a posting that lands mid-proof into a false
     * `BREAK`, or hides a real one behind a `MATCHED`. A provider that reads on the transaction
     * accounting called it in already satisfies this and need do nothing. One that reads on another
     * connection of the same database adopts the snapshot explicitly:
     *
     * ```sql
     * BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ;
     * SET TRANSACTION SNAPSHOT '<snapshotId>';
     * ```
     *
     * before its first statement, while accounting's transaction is still open - which it is for
     * the whole of this call. A provider that cannot honour the snapshot must throw rather than
     * answer from a different one: no evidence is better than evidence that quietly means nothing.
     *
     * `SubledgerProofContract` runs exactly this scenario: a posting committed after the snapshot
     * was exported must not be in the answer.
     */
    fun aggregate(query: SubledgerProofQuery): SubledgerAggregate?

    /**
     * How many of the tenant's stored positions disagree with the movements behind them, for a
     * module that stores positions as well as movements (#557). [aggregate] sums movements, so a
     * stored balance that drifted from them would match the general ledger and still be wrong. The
     * scheduled sweep asks; a module that derives its positions keeps the default, none.
     */
    fun positionViolations(organisationId: UUID): Int = 0

    /** The format `provider` is stored in, and the startup check the registry applies. */
    companion object {
        /**
         * `chk_control_account_reconciliation_run_provider` as a Kotlin regex.
         *
         * Stated here because the port is the contract a product module implements against, and a
         * name only the database rejects is one nobody learns about until a proof has run.
         */
        val PROVIDER_NAME_PATTERN = Regex("^[A-Za-z0-9._-]{1,128}$")
    }
}
