package com.finaxis.platform.accounting.support

import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import org.jooq.DSLContext
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A stand-in for a product module's subsidiary ledger, for the suites that prove the posting
 * contract from the product's side before any product module exists.
 *
 * Its "position" is one `reference_sequence` row the product increments in the same transaction as
 * its posting. A counter rather than a table of its own because the schema has no product tables
 * and a test may not invent one (`CLAUDE.md`: no accounting tables outside the ERD); a counter is
 * also exactly the shape that shows a double effect, since a second increment is visible as a
 * number rather than as a duplicate row someone has to think to count.
 *
 * [probe] registers the position with [FinancialTransactionAtomicityFixture], so every scenario
 * that moves it is held to the same all-or-nothing gate as the ledger rows.
 */
internal class FakeProductSubledger(
    private val dsl: DSLContext,
) {
    /** Creates the position at 1 for [organisationId]. Call once per tenant. */
    fun seed(organisationId: UUID) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(REFERENCE_SEQUENCE)
            .set(REFERENCE_SEQUENCE.ORGANISATION_ID, organisationId)
            .set(REFERENCE_SEQUENCE.SEQUENCE_CODE, CODE)
            .set(REFERENCE_SEQUENCE.NEXT_VALUE, 1L)
            .set(REFERENCE_SEQUENCE.CREATED_AT, now)
            .set(REFERENCE_SEQUENCE.UPDATED_AT, now)
            .execute()
    }

    /** The product moving its position, in whatever transaction is open on this thread. */
    fun move(organisationId: UUID) {
        dsl
            .update(REFERENCE_SEQUENCE)
            .set(REFERENCE_SEQUENCE.NEXT_VALUE, REFERENCE_SEQUENCE.NEXT_VALUE.plus(1))
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
            .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq(CODE))
            .execute()
    }

    /** The position as an atomicity probe, named `reference_sequence[TEST_SUBLEDGER]`. */
    fun probe(organisationId: UUID) =
        AtomicityProbe(PROBE_NAME) { dsl ->
            dsl
                .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                .from(REFERENCE_SEQUENCE)
                .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(organisationId))
                .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq(CODE))
                .fetchOne(REFERENCE_SEQUENCE.NEXT_VALUE) ?: 0L
        }

    companion object {
        const val CODE = "TEST_SUBLEDGER"
        const val PROBE_NAME = "reference_sequence[$CODE]"
    }
}
