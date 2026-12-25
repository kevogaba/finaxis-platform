package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * The control-account lines of an opening batch must agree with the owning module's detail
 * (#520, ADR 0061 B5). Run at submission and again at approval, under the batch's lock, so a
 * change in the owner's totals between the two refuses the approval (R6, Task 5).
 *
 * The rules, each a refusal with a 422 and no amount in its detail:
 *
 * 1. A control-account line whose class no provider answers for is
 *    [PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_UNAVAILABLE]: the batch cannot open that class
 *    until its product exists.
 * 2. Every provider's totals are indexed by its class, branch (null is head office) and currency,
 *    which name one control account (`uq_gl_account_control_kind`). A key that repeats is a
 *    mismatch.
 * 3. Each control line equals its total on the signed account-currency amount and the signed
 *    functional amount, and on the item count when the line states one. A missing total counts as
 *    zero, so a line of a non-zero amount with no total is a mismatch.
 * 4. A total that matches no control line is a mismatch unless both its amounts are zero. The item
 *    count of a zero total is not compared.
 *
 * Lines are compared debit-positive, the convention [OpeningDetailTotal] states.
 */
@Component
class OpeningDetailCheck(
    private val registry: OpeningDetailRegistry,
) {
    /** Every owner's detail still fits the date [batch] opens on. */
    fun requireDated(batch: OpeningBatch) =
        registry.providers.forEach {
            it.requireDatedBy(batch.organisationId, batch.id, batch.openingDate)
        }

    /**
     * Refuses the first disagreement, or passes. [accountsById] holds the account of every line,
     * so a refusal names its code.
     */
    fun require(
        organisationId: UUID,
        batchId: UUID,
        lines: List<OpeningLine>,
        accountsById: Map<UUID, GlAccount>,
    ) {
        val controlLines =
            lines.filter { line ->
                accountsById[line.accountId]?.controlSubledgerKind != null
            }
        controlLines
            .mapNotNull { line -> accountsById[line.accountId]?.controlSubledgerKind }
            .distinct()
            .forEach { kind ->
                if (registry.providerFor(kind) == null) {
                    throw InvalidOperationException(
                        code = PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_UNAVAILABLE,
                        safeDetail =
                            "No module answers for the $kind subsidiary ledger yet, so an " +
                                "opening batch cannot open that control account.",
                    )
                }
            }
        val totals = indexTotals(organisationId, batchId)
        val matched = HashSet<TotalKey>()
        controlLines.forEach { line ->
            val kind =
                checkNotNull(accountsById.getValue(line.accountId).controlSubledgerKind) {
                    "a control line has its class"
                }
            val key = TotalKey(kind, line.branchId, line.currencyCode)
            val total = totals[key]
            val code = codeOf(accountsById, line.accountId)
            if (total == null) {
                // A missing total is zero, and a line's amount is never zero.
                mismatch(code)
            }
            matched += key
            if (!agrees(line, total)) {
                mismatch(code)
            }
        }
        totals
            .filterKeys { it !in matched }
            .forEach { (key, total) ->
                if (total.signedAmount.signum() != 0 ||
                    total.signedFunctionalAmount.signum() != 0
                ) {
                    mismatch(key.kind.name)
                }
            }
    }

    /** The owners' totals keyed by class, branch and currency, each provider of any kind. */
    private fun indexTotals(
        organisationId: UUID,
        batchId: UUID,
    ): Map<TotalKey, OpeningDetailTotal> {
        val indexed = HashMap<TotalKey, OpeningDetailTotal>()
        registry.providers.forEach { provider ->
            provider.totals(organisationId, batchId).forEach { total ->
                val key = TotalKey(provider.kind, total.branchId, total.currencyCode)
                if (indexed.put(key, total) != null) {
                    mismatch(provider.kind.name)
                }
            }
        }
        return indexed
    }

    /** The line's signed amounts agree with [total], and its item count when it states one. */
    private fun agrees(
        line: OpeningLine,
        total: OpeningDetailTotal?,
    ): Boolean {
        val signed = signed(line.side, line.amount)
        val signedFunctional = signed(line.side, line.functionalAmount)
        val expectedAmount = total?.signedAmount ?: BigDecimal.ZERO
        val expectedFunctional = total?.signedFunctionalAmount ?: BigDecimal.ZERO
        if (signed.compareTo(expectedAmount) != 0 ||
            signedFunctional.compareTo(expectedFunctional) != 0
        ) {
            return false
        }
        val stated = line.subledgerItemCount ?: return true
        return total != null && total.itemCount == stated.toLong()
    }

    private fun signed(
        side: PostingSide,
        amount: BigDecimal,
    ): BigDecimal = if (side == PostingSide.DEBIT) amount else amount.negate()

    private fun codeOf(
        accountsById: Map<UUID, GlAccount>,
        accountId: UUID,
    ): String = accountsById[accountId]?.code?.value ?: "an account the batch does not hold"

    private fun mismatch(control: String): Nothing =
        throw InvalidOperationException(
            code = PostingErrorCodes.OPENING_SUBLEDGER_DETAIL_MISMATCH,
            safeDetail =
                "The $control control account does not agree with its subsidiary ledger " +
                    "detail for this opening batch.",
        )

    /** The key a total and a line agree on: class, branch (null is head office) and currency. */
    private data class TotalKey(
        val kind: ControlSubledgerKind,
        val branchId: UUID?,
        val currencyCode: String,
    )
}
