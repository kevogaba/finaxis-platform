package com.finaxis.platform.member.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** An import was approved and waits to be applied (#549). Identifiers only. */
data class MemberImportApproved(
    val organisationId: UUID,
    val batchId: UUID,
) : OutboxEvent
