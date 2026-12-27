package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import java.util.UUID

/**
 * The rules a mapping set and its posting use (ADR 0061 D2, A6, #518).
 *
 * [requireMappable] judges one role's account when a mapping is written; [resolve] replaces each
 * role leg of a rule by the fixed leg its mapping names, so the allocation and conversion code
 * (which reads fixed legs only) runs unchanged on a resolved rule.
 */
object AccountMappingPolicy {
    /** A mapped account is not one its role may be mapped to. */
    const val MAPPING_ACCOUNT_INVALID = "accounting.mapping_account_invalid"

    /** A rule's role has no mapping in the set it names. */
    const val MAPPING_ROLE_MISSING = "accounting.mapping_role_missing"

    /**
     * Refuses an account a role may not be mapped to. The account must be postable and `ACTIVE`,
     * of a class the role admits, of the designation the role asks for (none for most: a designated
     * account is the engine's own), and not a control account unless the role admits one. A missing
     * account is refused too, so a mapping to a deleted or foreign account fails here rather than
     * at posting.
     *
     * The refusal names the role and never the account, so a detail carries no identifier.
     */
    fun requireMappable(
        role: AccountRole,
        account: GlAccount?,
    ) {
        val admitted =
            account != null &&
                account.isPostable &&
                account.accountClass in role.allowedClasses &&
                role.admitsDesignation(account.designation) &&
                (!account.isControlAccount || role.admitsControlAccount)
        if (!admitted) {
            throw InvalidOperationException(
                code = MAPPING_ACCOUNT_INVALID,
                safeDetail =
                    "The account mapped to ${role.name} must be an active, postable account of " +
                        "a class that role admits, " +
                        (
                            role.designation?.let { "designated ${it.name}." }
                                ?: "and not a designated one."
                        ),
            )
        }
    }

    /**
     * Replaces each role leg of [legs] by a fixed leg on the account [mappings] names for its
     * role; fixed legs pass through unchanged. Refuses, naming every missing role in order, when
     * the set maps no account to a role the rule names.
     */
    fun resolve(
        legs: List<PostingRuleLeg>,
        mappings: Map<AccountRole, UUID>,
    ): List<PostingRuleLeg> {
        val missing = legs.roles().filterNot { it in mappings }.sortedBy { it.name }
        if (missing.isNotEmpty()) {
            throw InvalidOperationException(
                code = MAPPING_ROLE_MISSING,
                safeDetail =
                    "The mapping set maps no account to: " +
                        "[${missing.joinToString(", ") { it.name }}].",
            )
        }
        return legs.map { leg ->
            val role = leg.role ?: return@map leg
            leg.copy(account = LegAccount.Fixed(mappings.getValue(role)))
        }
    }
}
