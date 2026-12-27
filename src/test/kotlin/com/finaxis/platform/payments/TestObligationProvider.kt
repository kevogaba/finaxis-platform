package com.finaxis.platform.payments

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A product for the tests of payments, which keeps what it is owed in memory (#569). It behaves as
 * the port asks: a repeat answers as the first did, and what it declines it does not write.
 */
internal class TestObligationProvider(
    override val type: ObligationType,
    private val obligations: List<Obligation> = emptyList(),
    private val excessTarget: Obligation? = null,
    /** The references it declines, each with its refusal code. */
    private val declined: Map<String, String> = emptyMap(),
) : ObligationProvider {
    /** What it took and has not given back, by payment reference. */
    val taken = linkedMapOf<String, BigDecimal>()
    private val journals = mutableMapOf<String, UUID>()

    override fun obligationsOf(query: ObligationQuery): List<Obligation> = obligations

    override fun excessTargetOf(query: ObligationQuery): Obligation? = excessTarget

    override fun apply(payment: ObligationPayment): ObligationOutcome {
        declined[payment.reference]?.let { return ObligationOutcome.Declined(it) }
        val journal =
            journals.getOrPut(payment.paymentReference) {
                taken[payment.paymentReference] = payment.amount
                uuidV7()
            }
        return ObligationOutcome.Applied(journal)
    }

    override fun reverse(reversal: ObligationReversal): UUID {
        check(journals[reversal.paymentReference] == reversal.journalEntryId) {
            "The payment was never applied."
        }
        checkNotNull(taken.remove(reversal.paymentReference)) { "It is already reversed." }
        return uuidV7()
    }
}

/** An obligation for the tests; [due] and [accepts] are decimal strings. */
internal fun obligation(
    reference: String,
    due: String = "0",
    dueSince: LocalDate? = null,
    accepts: String? = null,
): Obligation =
    Obligation(
        reference = reference,
        branchId = UUID(0, 1),
        due = BigDecimal(due),
        expected = BigDecimal(due),
        dueSince = dueSince,
        accepts = accepts?.let(::BigDecimal),
    )
