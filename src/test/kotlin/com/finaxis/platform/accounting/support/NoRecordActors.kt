package com.finaxis.platform.accounting.support

import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.RecordActorLookup
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.common.application.ActorRef
import java.util.UUID

/** Knows nobody, for a test that is not about who is behind a record. */
internal object NoRecordActors : RecordActorLookup {
    override fun named(
        organisationId: UUID,
        userIds: Collection<UUID>,
    ): Map<UUID, ActorRef> = emptyMap()

    override fun closersOf(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, ActorRef> = emptyMap()

    override fun ofGlAccounts(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> = emptyMap()

    override fun ofManualJournals(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, RecordActors> = emptyMap()

    override fun ofJournals(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, JournalActors> = emptyMap()
}
