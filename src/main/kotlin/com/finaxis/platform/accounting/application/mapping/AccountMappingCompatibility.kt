package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleStore
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.ExchangeRulePolicy
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.fixedLegs
import com.finaxis.platform.accounting.domain.roles
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Whether a posting-rule version and an account mapping set can be used together (#518, ADR 0061
 * A6, rulings R2 and R6): the exchange and settlement shape a posting would be refused for, judged
 * for a rule's fixed legs and for the legs a set resolves them to.
 *
 * Two directions, both refused as `409 accounting.mapping_set_shape_conflict` so the act that
 * would make the pair unpostable is the one that fails:
 * - [requireRuleFitsSets]: a rule version being approved is checked against every approved set
 *   that maps all its roles (the set is the one the posting would name).
 * - [requireSetFitsRules]: a set being submitted or approved is checked against every approved
 *   rule version that still governs today or later and whose roles it maps (ruling R2: a
 *   long-retired version does not block a new set for ever).
 *
 * [requireShape] is the shape check the posting rule service has always run over its fixed legs;
 * it moved here so a set's resolved legs can be judged by the same code.
 */
@Component
class AccountMappingCompatibility(
    private val sets: AccountMappingSetStore,
    private val rules: PostingRuleStore,
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
) {
    /**
     * The exchange and settlement shape of [legs], which must be fixed: the rules
     * [com.finaxis.platform.accounting.domain.ExchangeRulePolicy] enforces at submission and
     * approval, read against the chart.
     */
    fun requireShape(
        organisationId: UUID,
        legs: List<PostingRuleLeg>,
    ) {
        val byId =
            legs
                .mapNotNull { it.fixedAccountId }
                .distinct()
                .associateWith { accounts.findById(organisationId, it) }
        ExchangeRulePolicy.requireExchangeShape(legs, byId::get)
        ExchangeRulePolicy.requireSettlementShape(
            legs,
            functionalCurrency(organisationId),
            hasRealisedAccount =
                legs.none { it.settlesAtCarrying } ||
                    accounts.findDesignated(organisationId, GlAccountDesignation.FX_REALISED) !=
                    null,
            accountOf = byId::get,
        )
    }

    /**
     * Checks a rule version's [legs] against every approved mapping set that maps all of their
     * roles. A rule with no role leg has nothing to check here and passes.
     */
    fun requireRuleFitsSets(
        organisationId: UUID,
        legs: List<PostingRuleLeg>,
    ) {
        val roles = legs.roles()
        if (roles.isEmpty()) {
            return
        }
        sets.findApprovedSets(organisationId).forEach { set ->
            val mappings = mappingsOf(organisationId, set.id)
            if (mappings.keys.containsAll(roles)) {
                requireFits(organisationId, legs, mappings) { inner ->
                    ConflictException(
                        code = PostingErrorCodes.MAPPING_SET_SHAPE_CONFLICT,
                        safeDetail =
                            "Mapping set '${set.code}' maps this version's roles to accounts " +
                                "it cannot post through: ${inner.safeDetail}",
                        cause = inner,
                    )
                }
            }
        }
    }

    /**
     * Checks a set's [mappings] against every approved rule version that still governs the
     * business date or a later one and holds a role the set maps. A version whose roles the set
     * does not all map is not this set's concern.
     */
    fun requireSetFitsRules(
        organisationId: UUID,
        mappings: Map<AccountRole, UUID>,
    ) {
        val today = businessDates.currentBusinessDate(organisationId)?.businessDate
        rules
            .findApprovedVersionsWithRoleLegs(organisationId)
            .filter { today == null || it.governsAnyDateFrom(today) }
            .forEach { version ->
                val legs = rules.findLegs(organisationId, version.id)
                if (mappings.keys.containsAll(legs.roles())) {
                    val ruleCode = rules.findRule(organisationId, version.ruleId)?.code
                    requireFits(organisationId, legs, mappings) { inner ->
                        ConflictException(
                            code = PostingErrorCodes.MAPPING_SET_SHAPE_CONFLICT,
                            safeDetail =
                                "Posting rule '$ruleCode' version ${version.versionNumber} " +
                                    "names roles this mapping set maps to accounts it cannot " +
                                    "post through: ${inner.safeDetail}",
                            cause = inner,
                        )
                    }
                }
            }
    }

    /** The account each role of a set maps to, read as the set holds it. */
    private fun mappingsOf(
        organisationId: UUID,
        setId: UUID,
    ): Map<AccountRole, UUID> =
        sets.findMappings(organisationId, setId).associate { it.role to it.glAccountId }

    /**
     * Resolves [legs] through [mappings] and runs the shape check over the result, translating an
     * application refusal into the conflict [conflict] builds around it.
     */
    private fun requireFits(
        organisationId: UUID,
        legs: List<PostingRuleLeg>,
        mappings: Map<AccountRole, UUID>,
        conflict: (ApplicationException) -> ConflictException,
    ) {
        val resolved = AccountMappingPolicy.resolve(legs, mappings)
        try {
            requireShape(organisationId, resolved.fixedLegs())
        } catch (inner: ApplicationException) {
            throw conflict(inner)
        }
    }

    private fun functionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )
}
