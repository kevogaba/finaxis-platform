package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.ledger.PostingLegResolver
import com.finaxis.platform.accounting.application.ledger.PostingLegsPolicy
import com.finaxis.platform.accounting.application.ledger.ResolvedLegs
import com.finaxis.platform.accounting.application.mapping.AccountMappingResolver
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.RuleSelection
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import java.time.LocalDate
import java.util.UUID

/**
 * The deterministic resolver issue #45 delivers behind the engine's [PostingLegResolver] port.
 *
 * Same inputs, same answer, always: the candidates are the rules for the event **that have an
 * approved version covering the posting date** - a rule with none in force resolves nothing, so it
 * cannot shadow one that does (#365) - the winner is the most specific selector match, two winners
 * fail fast as a configuration defect, and the version is the one approved version whose window
 * covers the **posting date**, which `ex_posting_rule_version_no_overlap` guarantees is at most
 * one. Then
 * [PostingRulePolicy.allocate] turns the facts into legs. Nothing here writes, so the same
 * resolver serves the administrator's dry run.
 *
 * The currency dimension of the selector is the facts' currency (ADR 0050 decision 7): the currency
 * every fact shares, or the tenant's functional currency when they are mixed or there are none -
 * the same value the engine records as `posting_request.currency_code`. A rule pinned to `USD`
 * therefore governs an intent whose facts are all in `USD`. A fact outside the functional currency
 * declares its rate, and [PostingRulePolicy.allocate] converts the legs with it.
 *
 * Only an **approved** version is reachable from here, which is deliberate and is why testing a
 * draft is a different operation: [PostingRuleService.previewVersion] allocates the legs of a
 * version a caller names, without selecting anything.
 */
class RuleBackedPostingLegResolver(
    private val rules: PostingRuleStore,
    private val tenants: AccountingTenantLookup,
    private val mappings: AccountMappingResolver,
) : PostingLegResolver {
    override fun resolve(
        context: AccountingContext,
        intent: PostingIntent.Facts,
        postingDate: LocalDate,
    ): ResolvedLegs {
        val functionalCurrency = functionalCurrencyOf(context)
        val currency = PostingLegsPolicy.factsCurrency(intent.facts, functionalCurrency)
        val rule = selectRule(context, intent, currency, postingDate)
        val version = governingVersion(context, rule, postingDate)
        val legs = rules.findLegs(context.organisationId, version.id)
        val mapped = mappings.resolve(context.organisationId, intent.mappingSetId, legs)
        return ResolvedLegs(
            legs =
                PostingRulePolicy.allocate(mapped, factsByCode(intent.facts), functionalCurrency),
            postingRuleVersionId = version.id,
        )
    }

    override fun governingVersionId(
        context: AccountingContext,
        intent: PostingIntent.Facts,
        postingDate: LocalDate,
    ): UUID {
        val currency =
            PostingLegsPolicy.factsCurrency(intent.facts, functionalCurrencyOf(context))
        val rule = selectRule(context, intent, currency, postingDate)
        return governingVersion(context, rule, postingDate).id
    }

    private fun functionalCurrencyOf(context: AccountingContext): String =
        tenants.functionalCurrencyOf(context.organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    private fun selectRule(
        context: AccountingContext,
        intent: PostingIntent.Facts,
        currency: String,
        postingDate: LocalDate,
    ): PostingRule {
        val candidates =
            rules.findRulesGoverning(context.organisationId, intent.eventCode, postingDate)
        return when (
            val selection =
                PostingRulePolicy.select(
                    candidates,
                    intent.eventCode,
                    intent.productClass,
                    currency,
                )
        ) {
            is RuleSelection.Selected -> {
                selection.rule
            }

            is RuleSelection.Ambiguous -> {
                throw ConflictException(
                    code = PostingErrorCodes.POSTING_RULE_AMBIGUOUS,
                    safeDetail =
                        "Rules ${selection.ruleIds} match event '${intent.eventCode}' at the " +
                            "same specificity; the configuration must be corrected.",
                )
            }

            RuleSelection.None -> {
                throw InvalidOperationException(
                    code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
                    safeDetail =
                        "No posting rule with an approved version in force on $postingDate " +
                            "resolves event '${intent.eventCode}'.",
                )
            }
        }
    }

    private fun governingVersion(
        context: AccountingContext,
        rule: PostingRule,
        postingDate: LocalDate,
    ): PostingRuleVersion {
        val governing =
            rules
                .findVersions(context.organisationId, rule.id)
                .filter { it.governs(postingDate) }
        check(governing.size <= 1) {
            "rule ${rule.id} has ${governing.size} approved versions governing $postingDate; " +
                "ex_posting_rule_version_no_overlap forbids this"
        }
        return governing.firstOrNull()
            ?: throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
                safeDetail =
                    "Rule '${rule.code}' has no approved version in force on $postingDate.",
            )
    }
}
