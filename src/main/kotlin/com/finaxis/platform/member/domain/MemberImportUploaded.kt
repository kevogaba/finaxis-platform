package com.finaxis.platform.member.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** An import file was stored and waits for its dry run (#549). Identifiers only. */
data class MemberImportUploaded(
    val organisationId: UUID,
    val batchId: UUID,
) : OutboxEvent
