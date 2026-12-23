package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberNumberFormat
import com.finaxis.platform.member.MemberNumberFormatLookup
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Gives a member their number (ADR 0062 D2, D3, P7), inside the caller's transaction, so a
 * rollback hands the number back and the numbers stay gapless.
 *
 * Both methods hold the tenant's counter row lock until commit, so callers of one tenant queue;
 * `uq_member_number` is the backstop. A caller takes its locks in this order: the member row, then
 * the `SACCO_MEMBER` counter (here), then the `JOURNAL` counter (the entrance fee, #544).
 */
@Service
class MemberNumberAllocator(
    private val store: MemberNumberStore,
    private val formats: MemberNumberFormatLookup,
) {
    /**
     * The next free number; a number already held (a legacy import) is skipped, at most
     * [MAX_SKIPS] times, after which the call is refused and the transaction rolls back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun allocate(
        organisationId: UUID,
        homeBranchId: UUID,
    ): String {
        val format = formats.formatFor(organisationId, homeBranchId)
        repeat(MAX_SKIPS + 1) {
            val number = format.render(store.takeNext(organisationId))
            if (!store.isTaken(organisationId, number)) return number
        }
        throw InvalidOperationException(
            safeDetail =
                "More than $MAX_SKIPS member numbers ahead of the counter are already held. " +
                    "Change the member number format before admitting members.",
        )
    }

    /**
     * Reserves a legacy number before the caller inserts it, and returns the counter value it
     * reads as under the tenant's current format, or null. A value read moves the counter past
     * it, however large it is (a legacy number that is a 12-digit phone number moves it past
     * that number), so the returned value lets an import show the jump. Any other text moves
     * nothing and only takes the lock.
     *
     * A value of [MemberNumberFormat.MAX_NUMBER] is refused: moving past it would leave the
     * tenant no number to admit with.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun reserveLegacy(
        organisationId: UUID,
        homeBranchId: UUID,
        legacyNumber: String,
    ): Long? {
        val parsed = formats.formatFor(organisationId, homeBranchId).parse(legacyNumber)
        if (parsed != null && parsed >= MemberNumberFormat.MAX_NUMBER) {
            throw InvalidOperationException(
                safeDetail = "The legacy member number would use up the member number counter.",
            )
        }
        store.advanceTo(organisationId, (parsed ?: 0) + 1)
        return parsed
    }

    /** The bounds of the taken-number search. */
    companion object {
        /** The most held numbers one admission skips. */
        const val MAX_SKIPS = 1000
    }
}
