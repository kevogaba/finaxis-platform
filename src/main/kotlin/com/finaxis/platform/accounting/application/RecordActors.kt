package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.GatedRead
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Who created a record, who submitted it last and who approved it. Each is null when nobody has,
 * and when the person is not a member of the tenant: the system, or platform staff.
 */
data class RecordActors(
    val createdBy: ActorRef?,
    val submittedBy: ActorRef?,
    val approvedBy: ActorRef?,
)

/**
 * Who posted a journal and, when it came from a manual journal, who prepared and submitted that.
 * Null as in [RecordActors].
 */
data class JournalActors(
    val postedBy: ActorRef?,
    val preparedBy: ActorRef?,
    val submittedBy: ActorRef?,
)

/**
 * Names the people behind a page of records in a fixed number of reads, whatever its size, and in
 * none for an empty one. Each answer holds only the tenant's own records and only people a tenant
 * caller may be shown. It checks no permission: the caller has authorised the read of the records.
 */
interface RecordActorLookup {
    /** The people behind each of the GL accounts [ids]. */
    fun ofGlAccounts(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors>

    /** The people behind each of the manual journals [ids]. */
    fun ofManualJournals(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors>

    /** The people behind each of the posted journals [ids]. */
    fun ofJournals(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, JournalActors>
}

/**
 * The people behind GL accounts and manual journals, under the view permission of the record
 * itself. A posted journal's come with the journal, because who may see one depends on its branch
 * ([com.finaxis.platform.accounting.application.ledger.JournalQueryService]).
 */
@Service
class RecordActorQueryService(
    private val permissions: AccountingPermissionGuard,
    private val actors: RecordActorLookup,
) {
    /** Who created, submitted and approved each GL account; needs `gl_account.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun ofGlAccounts(
        organisationId: UUID,
        actorId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.GL_ACCOUNT_VIEW,
        )
        return actors.ofGlAccounts(organisationId, ids)
    }

    /** Who created, submitted and approved each manual journal; needs `journal.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun ofManualJournals(
        organisationId: UUID,
        actorId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.JOURNAL_VIEW,
        )
        return actors.ofManualJournals(organisationId, ids)
    }
}
