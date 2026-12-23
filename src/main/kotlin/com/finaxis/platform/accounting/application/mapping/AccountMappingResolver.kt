package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.roles
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Turns a posting rule's role legs into fixed legs through a named account mapping set (#518, ADR
 * 0061 A6, rulings R3 and R7).
 *
 * A named set must exist and be `APPROVED` even when the resolved rule has no role leg (R3): one
 * rule, no silent acceptance of a dead set. A null id is accepted only when the rule has no role
 * leg, because a role leg has no account without one. The mapped legs are then shape-checked as
 * any fixed legs are, so a set that maps a role to an account the rule cannot post through is
 * refused at posting rather than becoming a wrong journal.
 */
@Component
class AccountMappingResolver(
    private val sets: AccountMappingSetStore,
    private val compatibility: AccountMappingCompatibility,
) {
    /**
     * Refuses a named set the tenant does not hold, before any rule is resolved (R7). A dry run
     * calls it so it refuses what a posting refuses, in the same order.
     */
    fun requireExists(
        organisationId: UUID,
        mappingSetId: UUID?,
    ) {
        if (mappingSetId != null && !sets.exists(organisationId, mappingSetId)) {
            throw mappingSetNotFound()
        }
    }

    /** The legs of a posting once every role is mapped through [mappingSetId]. */
    fun resolve(
        organisationId: UUID,
        mappingSetId: UUID?,
        legs: List<PostingRuleLeg>,
    ): List<PostingRuleLeg> {
        val roles = legs.roles()
        if (mappingSetId == null) {
            if (roles.isNotEmpty()) {
                throw InvalidOperationException(
                    code = PostingErrorCodes.MAPPING_SET_REQUIRED,
                    safeDetail = "The posting rule maps accounts by role and names no mapping set.",
                )
            }
            return legs
        }
        requireApprovedSet(sets, organisationId, mappingSetId)
        val mappings =
            sets.findMappings(organisationId, mappingSetId).associate { it.role to it.glAccountId }
        val resolved = AccountMappingPolicy.resolve(legs, mappings)
        if (roles.isNotEmpty()) {
            compatibility.requireShape(organisationId, resolved)
        }
        return resolved
    }
}

/**
 * The set [setId] of the tenant, which must exist and be `APPROVED` (R3, R7): the one refusal every
 * act that resolves a set through its roles makes, so a set is judged the same way everywhere.
 */
internal fun requireApprovedSet(
    sets: AccountMappingSetStore,
    organisationId: UUID,
    setId: UUID,
) {
    val set = sets.findById(organisationId, setId) ?: throw mappingSetNotFound()
    if (set.status != AccountMappingSetStatus.APPROVED) {
        throw ConflictException(
            code = PostingErrorCodes.MAPPING_SET_NOT_APPROVED,
            safeDetail = "The account mapping set is not approved.",
        )
    }
}

/** The refusal of a set id the tenant does not hold, the same for every act that names one. */
private fun mappingSetNotFound(): ResourceNotFoundException =
    ResourceNotFoundException(
        code = PostingErrorCodes.MAPPING_SET_NOT_FOUND,
        safeDetail = "The account mapping set does not exist.",
    )
