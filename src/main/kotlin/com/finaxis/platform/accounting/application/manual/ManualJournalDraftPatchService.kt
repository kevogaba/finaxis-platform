package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.orKeep
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.common.application.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Amends a draft the way a `PATCH` names it: only the fields the caller changed, the rest read
 * from the draft **under its header lock** and carried over, then amended by
 * [ManualJournalService.amend] with every check it makes (maker only, `DRAFT`, the stale-view
 * comparison, narrative and line validity, the revision record).
 *
 * It sits in front of [ManualJournalService.amend], and not in a web adapter, so that a caller
 * without `journal.create_manual` is refused before anything is read, and so that the carried-over
 * values are the ones the amendment replaces: read under the same lock, they cannot change between
 * the read and the write. It joins the caller's transaction. A patch that names only the title
 * still re-validates and rewrites the carried-over lines, so it is refused if a line's account has
 * since become unusable.
 */
@Service
class ManualJournalDraftPatchService(
    private val journals: ManualJournalStore,
    private val amendments: ManualJournalService,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
) {
    /** Amends the draft [PatchManualJournalCommand.journalId] names. */
    @Transactional
    fun patch(command: PatchManualJournalCommand): ManualJournal {
        controls.reconcile(command.context.actorId, command.context.organisationId)
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.JOURNAL_CREATE_MANUAL,
        )
        val current =
            journals.lockForStateChange(command.context.organisationId, command.journalId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.MANUAL_JOURNAL_NOT_FOUND,
                    safeDetail = "The manual journal does not exist.",
                )
        return amendments.amend(
            AmendManualJournalCommand(
                context = command.context,
                journalId = current.id,
                expectedRowVersion = command.expectedRowVersion,
                content =
                    ManualJournalDraftContent(
                        title = command.title ?: current.title,
                        externalReference =
                            command.externalReference.orKeep(
                                current.externalReference,
                            ),
                        narrative = command.narrative ?: current.narrative,
                        branchId = command.branchId.orKeep(current.branchId),
                        transactionDate = command.transactionDate.orKeep(current.transactionDate),
                        valueDate = command.valueDate.orKeep(current.valueDate),
                        postingDate = command.postingDate.orKeep(current.postingDate),
                        lines =
                            command.lines
                                ?: journals.findLines(command.context.organisationId, current.id),
                    ),
            ),
        )
    }
}

/**
 * Amends a draft, naming only what changes: a null [title], [narrative] or [lines] and an
 * [Patch.Unchanged] patch field keep the stored value. [expectedRowVersion] is required, as it is
 * for [AmendManualJournalCommand].
 */
@Suppress("LongParameterList")
data class PatchManualJournalCommand(
    val context: AccountingContext,
    val journalId: UUID,
    val expectedRowVersion: Long,
    val title: String? = null,
    val narrative: String? = null,
    val lines: List<ManualJournalLine>? = null,
    val externalReference: Patch<String?> = Patch.Unchanged,
    val branchId: Patch<UUID?> = Patch.Unchanged,
    val transactionDate: Patch<LocalDate?> = Patch.Unchanged,
    val valueDate: Patch<LocalDate?> = Patch.Unchanged,
    val postingDate: Patch<LocalDate?> = Patch.Unchanged,
)
