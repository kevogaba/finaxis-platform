package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.JournalReversalOwner
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.util.UUID

/** Refuses a reversal of a journal whose module reverses its own (see [JournalReversalOwner]). */
@Component
class JournalReversalOwnership(
    owners: List<JournalReversalOwner>,
    private val journals: JournalReadStore,
) {
    private val modules = owners.map { it.sourceModule }.toSet()

    /** Requires that [askedBy] is the module that owns [journalEntryId], if one does. */
    fun requireAskedByOwner(
        organisationId: UUID,
        journalEntryId: UUID,
        askedBy: String?,
    ) {
        val lines = journals.findJournalLinesForEntries(organisationId, listOf(journalEntryId))
        val owner =
            lines[journalEntryId].orEmpty().map { it.sourceModule }.firstOrNull { it in modules }
        if (owner != null && owner != askedBy) {
            throw InvalidOperationException(
                code = PostingErrorCodes.MODULE_JOURNAL_NOT_REVERSIBLE,
                safeDetail =
                    "This journal is not reversed on its own; reverse the transaction in the " +
                        "part of the system that made it, which corrects both together.",
            )
        }
    }
}
