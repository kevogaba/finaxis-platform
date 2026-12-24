package com.finaxis.platform.member.application

import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.application.privacy.MemberDataEraser
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Erases a member's documents (ADR 0062 P15): destroys the key of every file the member ever held,
 * so `document-purge` deletes the objects, marks the rows `REMOVED` and nulls their references and
 * dates. It asks no permission: the erasure's own service authorises it, holds the member row lock
 * and runs inside the tenant's data scope. Running it twice changes nothing more.
 */
@Component
class MemberDocumentErasure(
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
) : MemberDataEraser {
    /** Erases what the member holds, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        documents
            .storedObjectIds(organisationId, memberId)
            .forEach { files.requestPurge(organisationId, it, actorId) }
        documents.erase(organisationId, memberId, actorId)
    }
}
