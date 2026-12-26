package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.shares.domain.DividendSplit
import com.finaxis.platform.shares.domain.ShareClass
import java.math.BigDecimal
import java.util.UUID

/** What one member's account earns and is still to be posted. */
data class DividendToPost(
    val allocationId: UUID,
    val memberId: UUID,
    val gross: BigDecimal,
)

/** Some of one product's allocations, which one posting covers. */
data class DividendBatch(
    val shareProductId: UUID,
    val shareClass: ShareClass,
    val currencyCode: String,
    /** In allocation id order, never empty. */
    val allocations: List<DividendToPost>,
) {
    /** Names the batch for good: once it is posted, no later batch starts with this allocation. */
    val key: UUID = allocations.first().allocationId

    /** What the batch comes to before tax. */
    val gross: BigDecimal = allocations.sumOf { it.gross }
}

/** The journals of one batch; [taxJournalId] is null when the batch owed no tax. */
data class DividendJournals(
    val journalId: UUID,
    val taxJournalId: UUID?,
)

/** Persistence port of the posting of `dividend_allocation`; only the counting run is touched. */
interface DividendPostingStore {
    /** The next batch of [declaration] to post, of at most [limit], or null when none is left. */
    fun next(
        declaration: DividendDeclaration,
        limit: Int,
    ): DividendBatch?

    /** What [declaration] already takes for shares from each of [memberIds] that gives any. */
    fun takenForShares(
        declaration: DividendDeclaration,
        memberIds: Set<UUID>,
    ): Map<UUID, BigDecimal>

    /** Marks each allocation of [splits] posted by [journals], and divided as stated. */
    fun posted(
        declaration: DividendDeclaration,
        splits: Map<UUID, DividendSplit>,
        journals: DividendJournals,
        actorId: UUID,
    )

    /** The journals [declaration] wrote, each once, in the order they were written. */
    fun journals(declaration: DividendDeclaration): List<UUID>

    /** Whether some member was already paid out of [declaration]. */
    fun paidOut(declaration: DividendDeclaration): Boolean

    /** Marks every posted allocation of [declaration] reversed. */
    fun reverse(
        declaration: DividendDeclaration,
        actorId: UUID,
    )
}
