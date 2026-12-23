package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.PostingRuleFixture.Tenant
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.lifecycle.withRequestContext
import java.math.BigDecimal
import java.util.UUID

/** The cash role on the tenant's cash account and the member-deposits role on its liability. */
internal fun cashAndDepositsMappings(tenant: Tenant): Map<AccountRole, UUID> =
    mapOf(
        AccountRole.CASH to tenant.cashAccountId,
        AccountRole.MEMBER_DEPOSITS to tenant.liabilityAccountId,
    )

/** A set the tenant's maker creates and submits, left `PENDING_APPROVAL` for its checker. */
internal fun proposedMappingSet(
    sets: AccountMappingSetService,
    tenant: Tenant,
    mappings: Map<AccountRole, UUID>,
): AccountMappingSet =
    withRequestContext {
        val set = sets.create(createCommand(tenant, mappings))
        sets.submit(AccountMappingSetDecisionCommand(tenant.organisationId, tenant.maker, set.id))
    }

/** A set the tenant's maker creates and submits and its checker approves (#518). */
internal fun approvedMappingSet(
    sets: AccountMappingSetService,
    tenant: Tenant,
    mappings: Map<AccountRole, UUID>,
): AccountMappingSet =
    withRequestContext {
        val set = proposedMappingSet(sets, tenant, mappings)
        sets.approve(
            AccountMappingSetDecisionCommand(tenant.organisationId, tenant.checker, set.id),
        )
    }

/** A set the tenant's maker creates and leaves as a draft (#518). */
internal fun draftMappingSet(
    sets: AccountMappingSetService,
    tenant: Tenant,
    mappings: Map<AccountRole, UUID>,
): AccountMappingSet = withRequestContext { sets.create(createCommand(tenant, mappings)) }

private fun createCommand(
    tenant: Tenant,
    mappings: Map<AccountRole, UUID>,
) = CreateAccountMappingSetCommand(
    organisationId = tenant.organisationId,
    actorId = tenant.maker,
    code = "SUP-${UUID.randomUUID().toString().take(8).uppercase()}",
    name = "Support",
    description = null,
    mappings = mappings.map { AccountMapping(it.key, it.value) },
)

/** One leg of a role rule, on a principal fact of 100, for a test that needs a role leg. */
internal fun roleLeg(
    number: Int,
    side: PostingSide,
    role: AccountRole,
): PostingRuleLeg =
    PostingRuleLeg(
        number,
        side,
        LegAccount.Role(role),
        "PRINCIPAL",
        BigDecimal("100"),
        isResidual = false,
        narrative = null,
    )

/** A debit on the cash role and a credit on the member-deposits role, balanced on a principal. */
internal fun cashAndDepositsLegs(): List<PostingRuleLeg> =
    listOf(
        roleLeg(1, PostingSide.DEBIT, AccountRole.CASH),
        roleLeg(2, PostingSide.CREDIT, AccountRole.MEMBER_DEPOSITS),
    )
