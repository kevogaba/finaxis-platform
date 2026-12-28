package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.ledger.JournalEntryView
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.common.application.GatedRead
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * What a record points at by id, under the view permission of the record itself: the accounts of
 * its lines and the journals it posted. The ids are the record's own, never the caller's input.
 */
@Service
class RecordReferenceQueryService(
    private val permissions: AccountingPermissionGuard,
    private val accountNames: GlAccountNameLookup,
    private val journals: JournalReadStore,
) {
    /** The code and present name of each of [accountIds]. */
    @Transactional(readOnly = true)
    @GatedRead
    fun accounts(
        organisationId: UUID,
        actorId: UUID,
        viewPermission: String,
        accountIds: Collection<UUID>,
    ): Map<UUID, GlAccountName> {
        permissions.requireTenantPermission(actorId, organisationId, viewPermission)
        return accountNames.find(organisationId, accountIds.distinct())
    }

    /** The journals [postingRequestId] wrote, the primary first; none before it posted. */
    @Transactional(readOnly = true)
    @GatedRead
    fun journals(
        organisationId: UUID,
        actorId: UUID,
        viewPermission: String,
        postingRequestId: UUID?,
    ): List<JournalEntryView> {
        permissions.requireTenantPermission(actorId, organisationId, viewPermission)
        return postingRequestId
            ?.let { journals.findJournalEntriesForRequest(organisationId, it) }
            .orEmpty()
    }
}
