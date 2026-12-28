package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.ProductPosting
import com.finaxis.platform.accounting.application.rules.PostingRuleStore
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.domain.RuleSelection
import com.finaxis.platform.accounting.domain.roles
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * The default [AccountMappingSets] (#518, R6): for each event, the rules governing [date] are
 * selected as a posting would select them, once per currency the rules pin plus one currency no
 * rule pins, and the role legs of every selected version must all be mapped by the set.
 *
 * Runs inside the caller's transaction, so it reads the set and the rules as that transaction sees
 * them; it never locks, because the set's own approval already serialises against the rules.
 */
@Service
class DefaultAccountMappingSets(
    private val sets: AccountMappingSetStore,
    private val rules: PostingRuleStore,
    private val accounts: GlAccountStore,
) : AccountMappingSets {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun requireCovers(
        organisationId: UUID,
        mappingSetId: UUID,
        eventCodes: Set<String>,
        productClass: String?,
        date: LocalDate,
    ) {
        requireApprovedSet(sets, organisationId, mappingSetId)
        val mapped = sets.findMappings(organisationId, mappingSetId).map { it.role }.toSet()
        val missing =
            eventCodes.sorted().flatMap { eventCode ->
                selectedLegs(organisationId, eventCode, productClass, date)
                    .flatMap { it.roles() }
                    .filterNot { it in mapped }
            }
        if (missing.isNotEmpty()) {
            throw InvalidOperationException(
                code = AccountMappingPolicy.MAPPING_ROLE_MISSING,
                safeDetail =
                    "The mapping set maps no account to: " +
                        "[${missing.distinct().sortedBy { it.name }.joinToString { it.name }}].",
            )
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun accountOf(
        organisationId: UUID,
        mappingSetId: UUID,
        role: AccountRole,
    ): UUID? {
        requireApprovedSet(sets, organisationId, mappingSetId)
        return sets
            .findMappings(organisationId, mappingSetId)
            .firstOrNull { it.role == role }
            ?.glAccountId
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun mapsDesignated(
        organisationId: UUID,
        mappingSetId: UUID,
        role: AccountRole,
        designation: GlAccountDesignation,
    ): Boolean {
        val mapped = accountOf(organisationId, mappingSetId, role)
        return mapped != null &&
            mapped == accounts.findDesignated(organisationId, designation)?.id
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun mapsControl(
        organisationId: UUID,
        mappingSetId: UUID,
        role: AccountRole,
        kind: ControlSubledgerKind,
    ): Boolean =
        accountOf(organisationId, mappingSetId, role)
            ?.let { accounts.findById(organisationId, it) }
            ?.controlSubledgerKind == kind

    @Transactional(propagation = Propagation.MANDATORY)
    override fun postsOnly(
        organisationId: UUID,
        posting: ProductPosting,
        date: LocalDate,
        designation: GlAccountDesignation,
    ): Boolean {
        val account = accounts.findDesignated(organisationId, designation)?.id ?: return false
        return postsOnly(organisationId, posting, date, account)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun postsOnly(
        organisationId: UUID,
        posting: ProductPosting,
        date: LocalDate,
        glAccountId: UUID,
    ): Boolean {
        val mapped = approvedMappings(organisationId, posting.mappingSetId)
        val legs =
            legsOrNone(organisationId, posting, date)
                .filter { it.side == posting.side }
        return legs.isNotEmpty() &&
            legs.all { (it.fixedAccountId ?: it.role?.let(mapped::get)) == glAccountId }
    }

    private fun approvedMappings(
        organisationId: UUID,
        mappingSetId: UUID?,
    ): Map<AccountRole, UUID> =
        mappingSetId
            ?.takeIf {
                sets.findById(organisationId, it)?.status == AccountMappingSetStatus.APPROVED
            }?.let { id ->
                sets.findMappings(organisationId, id).associate { it.role to it.glAccountId }
            }.orEmpty()

    /**
     * The legs a posting of [posting] would use, none when it would be refused for want of a rule.
     */
    private fun legsOrNone(
        organisationId: UUID,
        posting: ProductPosting,
        date: LocalDate,
    ): List<PostingRuleLeg> =
        try {
            selectedLegs(organisationId, posting.eventCode, posting.productClass, date).flatten()
        } catch (_: InvalidOperationException) {
            emptyList()
        } catch (_: ConflictException) {
            emptyList()
        }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun accountPosted(
        organisationId: UUID,
        journalEntryId: UUID,
        role: AccountRole,
    ): UUID? =
        sets
            .findIdByJournal(organisationId, journalEntryId)
            ?.let { sets.findMappings(organisationId, it) }
            ?.firstOrNull { it.role == role }
            ?.glAccountId

    /** The legs of the version each currency's selection picks for [eventCode] on [date]. */
    private fun selectedLegs(
        organisationId: UUID,
        eventCode: String,
        productClass: String?,
        date: LocalDate,
    ): List<List<PostingRuleLeg>> {
        val candidates = rules.findRulesGoverning(organisationId, eventCode, date)
        val currencies = candidates.mapNotNull { it.selector.currencyCode }.toSet() + ANY_OTHER
        val selected =
            currencies.mapNotNull { currency ->
                val selection =
                    PostingRulePolicy.select(candidates, eventCode, productClass, currency)
                when (selection) {
                    is RuleSelection.Selected -> selection.rule
                    is RuleSelection.Ambiguous -> ambiguous(eventCode, selection.ruleIds)
                    RuleSelection.None -> null
                }
            }
        if (selected.isEmpty()) {
            notFound(eventCode)
        }
        return selected.distinctBy(PostingRule::id).map { legsOf(organisationId, it, date) }
    }

    private fun legsOf(
        organisationId: UUID,
        rule: PostingRule,
        date: LocalDate,
    ): List<PostingRuleLeg> {
        val version =
            rules.findVersions(organisationId, rule.id).firstOrNull { it.governs(date) }
                ?: notFound(rule.selector.eventCode)
        return rules.findLegs(organisationId, version.id)
    }

    private fun notFound(eventCode: String): Nothing =
        throw InvalidOperationException(
            code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
            safeDetail = "No posting rule with an approved version in force resolves '$eventCode'.",
        )

    private fun ambiguous(
        eventCode: String,
        ruleIds: List<UUID>,
    ): Nothing =
        throw ConflictException(
            code = PostingErrorCodes.POSTING_RULE_AMBIGUOUS,
            safeDetail =
                "Rules $ruleIds match event '$eventCode' at the same specificity; the " +
                    "configuration must be corrected.",
        )

    private companion object {
        /** A currency no rule pins: it matches only the rules that pin none. */
        const val ANY_OTHER = "XXX"
    }
}
