package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.transitions.OutboxEvent
import java.util.UUID

/** A statement file was stored and waits to be read (#571). Identifiers only. */
data class StatementUploaded(
    val organisationId: UUID,
    val statementImportId: UUID,
) : OutboxEvent
