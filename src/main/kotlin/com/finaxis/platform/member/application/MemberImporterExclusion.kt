package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.member.application.imports.MemberImportStore
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Keeps whoever uploaded or approved a legacy import from marking a number it brought in as
 * verified (#549, #550), by a check or by approving a change, unless the tenant's switch is off.
 */
@Component
class MemberImporterExclusion(
    private val batches: MemberImportStore,
    private val secondPerson: MemberImportVerificationSecondPerson,
) {
    /**
     * Whether [actorId] verifies what their own import brought in, which only a switched-off
     * tenant allows. A refusal runs [deny], which records it, then throws. Never true for a
     * member no import brought in. Call inside the act's write transaction.
     */
    fun requireNotImporter(
        actorId: UUID,
        member: MemberRecord,
        deny: () -> Unit,
    ): Boolean {
        val batchId = member.importBatchId ?: return false
        val batch = checkNotNull(batches.find(member.organisationId, batchId))
        if (actorId != batch.proposedBy && actorId != batch.decidedBy) return false
        if (!secondPerson.requiredBy(member.organisationId)) return true
        deny()
        throw ForbiddenOperationException(
            code = MemberErrors.VERIFIER_IS_MAKER,
            safeDetail = "Whoever uploaded or approved the import cannot verify its members.",
        )
    }
}
