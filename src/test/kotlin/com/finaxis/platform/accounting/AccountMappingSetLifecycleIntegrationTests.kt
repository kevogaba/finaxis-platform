package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.AmendAccountMappingSetCommand
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET_TRANSITION_LOG
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Account mapping sets through the real service, guard, audit writer and PostgreSQL (#518, ADR
 * 0061): the codes that hold them, the maker and checker split, the account each role may take,
 * and an audit row per act that names no account, role list or reason text.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountMappingSetLifecycleIntegrationTests(
    private val sets: AccountMappingSetService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)

    @Test
    fun `operators propose and approvers approve, and a set goes through maker and checker`() {
        val tenant = tenant("lifecycle")
        assertFailsWith<MissingPermissionException> {
            withRequestContext { sets.create(tenant.create(tenant.approver)) }
        }

        val draft = withRequestContext { sets.create(tenant.create(tenant.operator)) }
        assertEquals(AccountMappingSetStatus.DRAFT, draft.status)
        withRequestContext { sets.submit(tenant.decision(tenant.operator, draft)) }
        assertFailsWith<MissingPermissionException> {
            withRequestContext { sets.approve(tenant.decision(tenant.operator, draft)) }
        }
        val own = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        withRequestContext { sets.submit(tenant.decision(tenant.admin, own)) }
        assertEquals(
            PostingErrorCodes.MAPPING_SET_SELF_APPROVAL,
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { sets.approve(tenant.decision(tenant.admin, own)) }
            }.code,
        )
        val approved = withRequestContext { sets.approve(tenant.decision(tenant.approver, draft)) }

        assertEquals(AccountMappingSetStatus.APPROVED, approved.status)
        assertEquals(1, tenant.auditCount("account_mapping.approve", "SUCCESS"))
        assertEquals(2, tenant.auditCount("account_mapping.submit", "SUCCESS"))
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
    }

    @Test
    fun `a mapping must name an account of a class its role admits`() {
        val tenant = tenant("mismatch")

        assertEquals(
            AccountMappingPolicy.MAPPING_ACCOUNT_INVALID,
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    sets.create(
                        tenant.create(
                            tenant.admin,
                            listOf(AccountMapping(AccountRole.CASH, tenant.liability)),
                        ),
                    )
                }
            }.code,
        )
    }

    @Test
    fun `an approved set is retired with a reason by someone other than its approver`() {
        val tenant = tenant("retire")
        val set = tenant.approved()

        assertEquals(
            PostingErrorCodes.MAPPING_SET_RETIRER_IS_APPROVER,
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    sets.retire(
                        tenant.decision(tenant.second, set, "Superseded"),
                    )
                }
            }.code,
        )
        val retired =
            withRequestContext {
                sets.retire(tenant.decision(tenant.admin, set, "Superseded by a new set"))
            }

        assertEquals(AccountMappingSetStatus.RETIRED, retired.status)
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Superseded by a new set",
        )
    }

    @Test
    fun `amend is the author's act, refuses a stale row version, and stops at the draft`() {
        val tenant = tenant("amend")
        val draft = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        val remapped = listOf(AccountMapping(AccountRole.CASH, tenant.reserve))

        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_THE_MAKER,
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { sets.amend(amendment(tenant, tenant.second, draft, remapped)) }
            }.code,
        )
        assertEquals(
            PostingErrorCodes.MAPPING_SET_STALE,
            assertFailsWith<ConflictException> {
                withRequestContext {
                    sets.amend(
                        amendment(tenant, tenant.admin, draft, remapped, draft.rowVersion + 1),
                    )
                }
            }.code,
        )

        val amended =
            withRequestContext {
                sets.amend(amendment(tenant, tenant.admin, draft, remapped))
            }
        assertEquals(draft.rowVersion + 1, amended.rowVersion)
        withRequestContext { sets.submit(tenant.decision(tenant.admin, draft)) }
        assertEquals(
            PostingErrorCodes.MAPPING_SET_TRANSITION_NOT_ALLOWED,
            assertFailsWith<ConflictException> {
                withRequestContext {
                    sets.amend(amendment(tenant, tenant.admin, draft, remapped, amended.rowVersion))
                }
            }.code,
        )
    }

    @Test
    fun `an amended draft approves with the mappings it was amended to`() {
        val tenant = tenant("amended-approve")
        val draft = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        withRequestContext {
            sets.amend(
                amendment(
                    tenant,
                    tenant.admin,
                    draft,
                    listOf(AccountMapping(AccountRole.CASH, tenant.reserve)),
                ),
            )
        }
        withRequestContext { sets.submit(tenant.decision(tenant.admin, draft)) }
        withRequestContext { sets.approve(tenant.decision(tenant.second, draft)) }

        val mapped =
            dsl
                .select(GL_ACCOUNT_MAPPING.ACCOUNT_ROLE, GL_ACCOUNT_MAPPING.GL_ACCOUNT_ID)
                .from(GL_ACCOUNT_MAPPING)
                .where(GL_ACCOUNT_MAPPING.MAPPING_SET_ID.eq(draft.id))
                .fetch()
                .map { it.value1() to it.value2() }
        assertEquals(listOf("CASH" to tenant.reserve), mapped)
    }

    @Test
    fun `a pending set is returned to draft with a reason, and resubmitted by its author`() {
        val tenant = tenant("return")
        val set = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        withRequestContext { sets.submit(tenant.decision(tenant.admin, set)) }

        assertEquals(
            PostingErrorCodes.MAPPING_SET_REASON_REQUIRED,
            assertFailsWith<InvalidOperationException> {
                withRequestContext { sets.returnToDraft(tenant.decision(tenant.approver, set)) }
            }.code,
        )
        val returned =
            withRequestContext {
                sets.returnToDraft(tenant.decision(tenant.approver, set, "Wrong till account"))
            }
        assertEquals(AccountMappingSetStatus.DRAFT, returned.status)
        assertNull(returned.submittedBy)
        assertEquals(1, tenant.auditCount("account_mapping.return", "SUCCESS"))

        withRequestContext { sets.submit(tenant.decision(tenant.admin, set)) }
        val approved = withRequestContext { sets.approve(tenant.decision(tenant.second, set)) }
        assertEquals(AccountMappingSetStatus.APPROVED, approved.status)
    }

    @Test
    fun `a draft is cancelled by its author or by an approver with a reason, not by an operator`() {
        val tenant = tenant("cancel")
        val draft = withRequestContext { sets.create(tenant.create(tenant.admin)) }

        assertEquals(
            PostingErrorCodes.MAPPING_SET_REASON_REQUIRED,
            assertFailsWith<InvalidOperationException> {
                withRequestContext { sets.cancel(tenant.decision(tenant.admin, draft)) }
            }.code,
        )
        assertFailsWith<MissingPermissionException> {
            withRequestContext {
                sets.cancel(tenant.decision(tenant.operator, draft, "Not my draft"))
            }
        }
        val cancelled =
            withRequestContext {
                sets.cancel(tenant.decision(tenant.approver, draft, "Superseded by a new set"))
            }
        assertEquals(AccountMappingSetStatus.CANCELLED, cancelled.status)

        val own = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        val withdrawn =
            withRequestContext { sets.cancel(tenant.decision(tenant.admin, own, "Withdrawn")) }
        assertEquals(AccountMappingSetStatus.CANCELLED, withdrawn.status)
    }

    @Test
    fun `approval is refused for an account deactivated since submission, and the set waits`() {
        val tenant = tenant("deactivated-since")
        val set = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        withRequestContext { sets.submit(tenant.decision(tenant.admin, set)) }
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, "INACTIVE")
            .where(GL_ACCOUNT.ID.eq(tenant.cash))
            .execute()

        assertEquals(
            AccountMappingPolicy.MAPPING_ACCOUNT_INVALID,
            assertFailsWith<InvalidOperationException> {
                withRequestContext { sets.approve(tenant.decision(tenant.second, set)) }
            }.code,
        )
        assertEquals("PENDING_APPROVAL", statusOf(set.id))
        assertEquals(0, tenant.auditCount("account_mapping.approve", "SUCCESS"))
    }

    @Test
    fun `only the author submits a draft, and a draft cannot be approved`() {
        val tenant = tenant("state")
        val draft = withRequestContext { sets.create(tenant.create(tenant.admin)) }

        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_THE_MAKER,
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { sets.submit(tenant.decision(tenant.second, draft)) }
            }.code,
        )
        assertEquals(
            PostingErrorCodes.MAPPING_SET_TRANSITION_NOT_ALLOWED,
            assertFailsWith<ConflictException> {
                withRequestContext { sets.approve(tenant.decision(tenant.second, draft)) }
            }.code,
        )
        assertEquals("DRAFT", statusOf(draft.id))
    }

    @Test
    fun `a code another live set holds is a duplicate, and a role mapped twice is invalid`() {
        val tenant = tenant("duplicate")
        val first = tenant.create(tenant.admin)
        withRequestContext { sets.create(first) }

        assertEquals(
            PostingErrorCodes.MAPPING_SET_DUPLICATE,
            assertFailsWith<ConflictException> { withRequestContext { sets.create(first) } }.code,
        )
        val twice =
            tenant.create(
                tenant.admin,
                listOf(
                    AccountMapping(AccountRole.CASH, tenant.cash),
                    AccountMapping(AccountRole.CASH, tenant.reserve),
                ),
            )
        assertEquals(
            PostingErrorCodes.MAPPING_SET_INVALID,
            assertFailsWith<InvalidOperationException> {
                withRequestContext { sets.create(twice) }
            }.code,
        )
    }

    @Test
    fun `a self-approval is recorded DENIED, and each act writes its log and configuration rows`() {
        val tenant = tenant("trail")
        val set = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        withRequestContext { sets.submit(tenant.decision(tenant.admin, set)) }
        val configurationBefore = configurationRows(set.id)

        assertEquals(
            PostingErrorCodes.MAPPING_SET_SELF_APPROVAL,
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { sets.approve(tenant.decision(tenant.admin, set)) }
            }.code,
        )
        assertEquals(1, tenant.auditCount("account_mapping.approve", "DENIED"))
        assertEquals(configurationBefore, configurationRows(set.id), "a refusal changes nothing")

        withRequestContext { sets.approve(tenant.decision(tenant.second, set)) }
        assertTrue(configurationRows(set.id) > configurationBefore)
        assertEquals(
            listOf("PENDING_APPROVAL", "APPROVED"),
            transitionStates(set.id),
        )
    }

    @Test
    fun `an account of another tenant is refused as an unknown one, and nothing is written`() {
        val tenant = tenant("foreign-account")
        val other = tenant("foreign-account-other")
        val draft = withRequestContext { sets.create(tenant.create(tenant.admin)) }
        val before = writtenState(tenant.organisationId, draft.id)
        val foreign = listOf(AccountMapping(AccountRole.CASH, other.cash))
        val unknown = listOf(AccountMapping(AccountRole.CASH, UUID.randomUUID()))

        val foreignCreate =
            refusalOf { sets.create(tenant.create(tenant.admin, foreign)) }
        val unknownCreate =
            refusalOf { sets.create(tenant.create(tenant.admin, unknown)) }
        val foreignAmend =
            refusalOf { sets.amend(amendment(tenant, tenant.admin, draft, foreign)) }
        val unknownAmend =
            refusalOf { sets.amend(amendment(tenant, tenant.admin, draft, unknown)) }

        assertEquals(AccountMappingPolicy.MAPPING_ACCOUNT_INVALID, foreignCreate.code)
        assertEquals(unknownCreate.code, foreignCreate.code)
        assertEquals(unknownCreate.safeDetail, foreignCreate.safeDetail)
        assertEquals(unknownAmend.code, foreignAmend.code)
        assertEquals(unknownAmend.safeDetail, foreignAmend.safeDetail)
        assertEquals(before, writtenState(tenant.organisationId, draft.id))
    }

    private fun refusalOf(act: () -> Any?): ApplicationException =
        assertFailsWith<ApplicationException> { withRequestContext { act() } }

    /** The rows a refused act must leave as they were: the tenant's sets, and one set's row. */
    private fun writtenState(
        organisationId: UUID,
        setId: UUID,
    ): List<Any?> =
        listOf(
            dsl.fetchCount(
                GL_ACCOUNT_MAPPING_SET,
                GL_ACCOUNT_MAPPING_SET.ORGANISATION_ID.eq(organisationId),
            ),
            dsl
                .select(GL_ACCOUNT_MAPPING_SET.ROW_VERSION)
                .from(GL_ACCOUNT_MAPPING_SET)
                .where(GL_ACCOUNT_MAPPING_SET.ID.eq(setId))
                .fetchOne(GL_ACCOUNT_MAPPING_SET.ROW_VERSION),
            dsl
                .select(GL_ACCOUNT_MAPPING.GL_ACCOUNT_ID)
                .from(GL_ACCOUNT_MAPPING)
                .where(GL_ACCOUNT_MAPPING.MAPPING_SET_ID.eq(setId))
                .fetch(GL_ACCOUNT_MAPPING.GL_ACCOUNT_ID),
        )

    private fun amendment(
        tenant: Tenant,
        actor: UUID,
        set: AccountMappingSet,
        mappings: List<AccountMapping>?,
        expectedRowVersion: Long = set.rowVersion,
    ) = AmendAccountMappingSetCommand(
        organisationId = tenant.organisationId,
        actorId = actor,
        setId = set.id,
        expectedRowVersion = expectedRowVersion,
        mappings = mappings,
    )

    private fun statusOf(setId: UUID): String? =
        dsl
            .select(GL_ACCOUNT_MAPPING_SET.STATUS)
            .from(GL_ACCOUNT_MAPPING_SET)
            .where(GL_ACCOUNT_MAPPING_SET.ID.eq(setId))
            .fetchOne(GL_ACCOUNT_MAPPING_SET.STATUS)

    private fun configurationRows(setId: UUID): Int =
        dsl.fetchCount(
            CONFIGURATION_CHANGE,
            CONFIGURATION_CHANGE.ENTITY_TYPE
                .eq("ACCOUNT_MAPPING_SET")
                .and(CONFIGURATION_CHANGE.ENTITY_ID.eq(setId)),
        )

    /** The transitions a set took, in order, with the status each one reached. */
    private fun transitionStates(setId: UUID): List<String?> =
        dsl
            .select(GL_ACCOUNT_MAPPING_SET_TRANSITION_LOG.STATUS_TO)
            .from(GL_ACCOUNT_MAPPING_SET_TRANSITION_LOG)
            .where(GL_ACCOUNT_MAPPING_SET_TRANSITION_LOG.ENTITY_ID.eq(setId))
            .orderBy(GL_ACCOUNT_MAPPING_SET_TRANSITION_LOG.CREATED_AT)
            .fetch(GL_ACCOUNT_MAPPING_SET_TRANSITION_LOG.STATUS_TO)

    private fun tenant(label: String) = Tenant(ExchangeRateTenantFixture(tenants, dsl, label))

    /** One tenant's mapping acts, through the service in a request context. */
    private inner class Tenant(
        private val fixture: ExchangeRateTenantFixture,
    ) {
        val organisationId: UUID get() = fixture.organisationId
        val operator: UUID get() = fixture.operator
        val admin: UUID get() = fixture.admin
        val approver: UUID get() = fixture.approver
        val second: UUID get() = fixture.secondAdmin
        val cash: UUID = schema.insertAccount(organisationId, "1000", "ASSET")
        val liability: UUID = schema.insertAccount(organisationId, "2000", "LIABILITY")
        val reserve: UUID = schema.insertAccount(organisationId, "1001", "ASSET")

        fun auditCount(
            action: String,
            outcome: String,
        ) = fixture.auditCount(action, outcome)

        fun create(
            actor: UUID,
            mappings: List<AccountMapping> = listOf(AccountMapping(AccountRole.CASH, cash)),
        ) = CreateAccountMappingSetCommand(
            organisationId = organisationId,
            actorId = actor,
            code = "MAP-${UUID.randomUUID().toString().take(8).uppercase()}",
            name = "Mapping",
            description = null,
            mappings = mappings,
        )

        fun approved(): AccountMappingSet {
            val set = withRequestContext { sets.create(create(admin)) }
            withRequestContext { sets.submit(decision(admin, set)) }
            return withRequestContext { sets.approve(decision(second, set)) }
        }

        fun decision(
            actor: UUID,
            set: AccountMappingSet,
            reason: String? = null,
        ) = AccountMappingSetDecisionCommand(organisationId, actor, set.id, reason)
    }
}
