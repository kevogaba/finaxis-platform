package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.domain.IdentifierType
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A member's identifiers are live from `SUBMITTED` until return, rejection, withdrawal or exit
 * (ADR 0062 P4); while live, a value other than an email is unique in the tenant. Both calls join
 * the transition's own transaction, under the member row's lock. The first caller is #543.
 */
@Component
class MemberIdentifierLiveness(
    private val identifiers: MemberIdentifierStore,
) {
    /**
     * Makes the current identifiers live.
     *
     * @throws ConflictException `member.identifier_duplicate` when another member holds one; the
     *   transaction is then aborted and must roll back
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun markLive(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        try {
            identifiers.setLive(organisationId, memberId, true, actorId)
        } catch (ex: DuplicateKeyException) {
            val message = ex.mostSpecificCause.message.orEmpty()
            if (LIVE_INDEX !in message) throw ex
            // PostgreSQL names the taken key, its type among it; only the type leaves here.
            val type = IdentifierType.entries.firstOrNull { ", ${it.name}, " in message }
            throw ConflictException(
                code = MemberErrors.IDENTIFIER_DUPLICATE,
                safeDetail =
                    type?.let { "Another member already holds this identifier: ${it.name}." }
                        ?: "Another member already holds one of these identifiers.",
                cause = ex,
                field = type?.name,
            )
        }
    }

    /** Releases the current identifiers, so another application may state them. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun clearLive(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        identifiers.setLive(organisationId, memberId, false, actorId)
    }

    private companion object {
        const val LIVE_INDEX = "uq_member_identifier_live"
    }
}
