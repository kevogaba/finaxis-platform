package com.finaxis.platform.accounting.support

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import java.util.UUID

/** Names every account it is asked for and records each read, so a test can count them. */
internal class RecordingAccountNames : GlAccountNameLookup {
    /** The tenant and the distinct accounts of each read, in order. */
    val asked = mutableListOf<Pair<UUID, Set<UUID>>>()

    override fun find(
        organisationId: UUID,
        accountIds: Collection<UUID>,
    ): Map<UUID, GlAccountName> {
        asked += organisationId to accountIds.toSet()
        return accountIds.associateWith { GlAccountName("1000", "Account $it") }
    }
}
