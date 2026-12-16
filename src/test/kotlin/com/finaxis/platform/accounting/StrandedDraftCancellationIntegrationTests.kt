package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.ListGlAccountsCommand
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_TRANSITION_LOG
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * An administrator's recovery of a draft whose author can no longer act (#390).
 *
 * A `DRAFT` GL account or manual journal is its author's alone (#364), so these prove the one way
 * past that rule and that it is narrow: `accounting_draft.cancel`, held only by the administrator
 * roles, checked through the break-glass path, refused to the system actor and without a reason,
 * every refusal audited `DENIED` with codes only; the cancellation writes the aggregate's own
 * transition-log row and one `HIGH` audit row in one transaction; and a cancelled GL account frees
 * its code, its control class and its parent (and counts neither as a used child nor as a level of
 * its parent's height, #405). The author's own rules are unchanged: no other actor,
 * the administrator included, may amend or submit the draft, and the maker's own manual-journal
 * cancel stays the maker's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class StrandedDraftCancellationIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    private val manual: ManualJournalService,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val journals = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))
    private val transactions = TransactionTemplate(transactionManager)

    // ---- GL account -----------------------------------------------------------------------------

    @Test
    fun `an administrator cancels a stranded account draft, and its code can be created again`() {
        val tenant = chartTenant("frees-code")
        val stranded = draft(tenant, tenant.author, "1500")

        val cancelled =
            asRequest(tenant.organisationId, tenant.admin) {
                lifecycle.cancelStranded(glCommand(tenant, stranded.id, tenant.admin, REASON))
            }

        assertEquals(GlAccountStatus.CANCELLED, cancelled.status)
        val stored = requireNotNull(accounts.findById(tenant.organisationId, stranded.id))
        assertEquals(GlAccountStatus.CANCELLED, stored.status)
        assertEquals(REASON, stored.statusReason)
        val log =
            dsl
                .selectFrom(GL_ACCOUNT_TRANSITION_LOG)
                .where(GL_ACCOUNT_TRANSITION_LOG.ORGANISATION_ID.eq(tenant.organisationId))
                .and(GL_ACCOUNT_TRANSITION_LOG.ENTITY_ID.eq(stranded.id))
                .fetch()
        assertEquals(listOf("CANCEL"), log.map { it.transitionName })
        assertEquals(listOf("DRAFT" to "CANCELLED"), log.map { it.statusFrom to it.statusTo })
        assertEquals(listOf(tenant.admin), log.map { it.createdBy })
        assertEquals(listOf(REASON), log.map { it.reason })
        val audit = successRows(tenant.organisationId, stranded.id, GL_CANCEL)
        assertEquals(listOf("HIGH"), audit.map { it.severity })
        val facts = audit.single().metadataJsonb!!.data()
        assertTrue("\"accountCode\": \"1500\"" in facts, facts)
        assertTrue("\"status\": \"CANCELLED\"" in facts, facts)
        assertTrue("\"reasonLength\": ${REASON.length}" in facts, facts)
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, REASON)

        // The code is free: created again, and the chart lists the new account alone.
        val again = draft(tenant, tenant.author, "1500")
        val listed =
            asRequest(tenant.organisationId, tenant.author) {
                chart.list(
                    ListGlAccountsCommand(
                        organisationId = tenant.organisationId,
                        actorId = tenant.author,
                        afterCode = null,
                        pageSize = PAGE,
                    ),
                )
            }.accounts.filter { it.code.value == "1500" }
        assertEquals(listOf(again.id), listed.map { it.id })
        assertEquals(
            again.id,
            accounts.findByCode(tenant.organisationId, AccountCode("1500"))?.id,
            "a code names the account that holds it, never the cancelled draft that freed it",
        )
    }

    @Test
    fun `a cancelled account accepts no change, and the refusal says so accurately`() {
        val tenant = chartTenant("closed-for-good")
        val stranded = draft(tenant, tenant.author, "1500")
        asRequest(tenant.organisationId, tenant.admin) {
            lifecycle.cancelStranded(glCommand(tenant, stranded.id, tenant.admin, REASON))
        }

        val refused =
            assertFailsWith<ConflictException> {
                asRequest(tenant.organisationId, tenant.admin) {
                    chart.update(
                        UpdateGlAccountCommand(
                            organisationId = tenant.organisationId,
                            actorId = tenant.admin,
                            accountId = stranded.id,
                            name = "Revived",
                        ),
                    )
                }
            }

        assertEquals("accounting.gl_account_not_amendable", refused.code)
        assertEquals(
            "A cancelled general-ledger account accepts no change; its code is free, so " +
                "create a new account instead.",
            refused.safeDetail,
        )
        val stored = requireNotNull(accounts.findById(tenant.organisationId, stranded.id))
        assertEquals(GlAccountStatus.CANCELLED, stored.status)
        assertEquals(stranded.name, stored.name)
    }

    @Test
    fun `a cancelled draft gives up its control class and no longer blocks its parent`() {
        val tenant = chartTenant("frees-parent")
        val header = draft(tenant, tenant.author, "1000", usage = AccountUsage.HEADER)
        asRequest(tenant.organisationId, tenant.author) {
            lifecycle.submit(glCommand(tenant, header.id, tenant.author, null))
        }
        asRequest(tenant.organisationId, tenant.approver) {
            lifecycle.approve(glCommand(tenant, header.id, tenant.approver, null))
        }
        val child =
            draft(tenant, tenant.author, "1100", parent = header.id, control = true)
        val blocked =
            assertFailsWith<ConflictException> {
                asRequest(tenant.organisationId, tenant.admin) {
                    lifecycle.deactivate(glCommand(tenant, header.id, tenant.admin, "Retired"))
                }
            }
        assertEquals(HAS_CHILDREN, blocked.code, "the stranded child is what blocks the parent")
        val duplicate =
            assertFailsWith<ConflictException> {
                draft(
                    tenant,
                    tenant.author,
                    "1200",
                    control = true,
                )
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_DUPLICATE, duplicate.code)

        asRequest(tenant.organisationId, tenant.admin) {
            lifecycle.cancelStranded(glCommand(tenant, child.id, tenant.admin, REASON))
        }

        val released = requireNotNull(accounts.findById(tenant.organisationId, child.id))
        assertEquals(false, released.isControlAccount)
        assertEquals(null, released.controlSubledgerKind)
        val replacement = draft(tenant, tenant.author, "1200", control = true)
        assertEquals(
            replacement.id,
            accounts
                .findControlAccountFor(
                    tenant.organisationId,
                    CONTROL_KIND,
                    replacement.currencyCode,
                )?.id,
        )
        val withdrawn =
            asRequest(tenant.organisationId, tenant.admin) {
                lifecycle.deactivate(glCommand(tenant, header.id, tenant.admin, "Retired"))
            }
        assertEquals(GlAccountStatus.INACTIVE, withdrawn.status)
    }

    /**
     * #405: `hasChildren` (the identity freeze's "has been used") and `subtreeHeightOf` (the depth
     * a move must fit) skip a `CANCELLED` child, as `hasLiveChildren` (deactivation's question)
     * already did. A cancelled draft holds no line and accepts no change, so it records nothing
     * against its parent and adds no level beneath it.
     */
    @Test
    fun `a cancelled child neither freezes its parent's identity nor adds to its height`() {
        val tenant = chartTenant("cancelled-child-not-counted")
        val root = approvedHeader(tenant, "1000", parent = null)
        val middle = approvedHeader(tenant, "1100", parent = root.id)
        val leaf = draft(tenant, tenant.author, "1110", parent = middle.id)
        assertTrue(accounts.hasChildren(tenant.organisationId, middle.id))
        assertEquals(3, accounts.subtreeHeightOf(tenant.organisationId, root.id))

        asRequest(tenant.organisationId, tenant.admin) {
            lifecycle.cancelStranded(glCommand(tenant, leaf.id, tenant.admin, REASON))
        }

        assertEquals(false, accounts.hasChildren(tenant.organisationId, middle.id))
        assertEquals(true, accounts.hasChildren(tenant.organisationId, root.id))
        assertEquals(
            2,
            accounts.subtreeHeightOf(tenant.organisationId, root.id),
            "the cancelled leaf is not a level of the root's subtree",
        )
        assertEquals(1, accounts.subtreeHeightOf(tenant.organisationId, middle.id))
        // Observable through the service: the identity change of an approved header whose only
        // child is cancelled is refused by its state (not amendable), not by the child (immutable).
        val refused =
            assertFailsWith<ApplicationException> {
                asRequest(tenant.organisationId, tenant.admin) {
                    chart.update(
                        UpdateGlAccountCommand(
                            organisationId = tenant.organisationId,
                            actorId = tenant.admin,
                            accountId = middle.id,
                            code = AccountCode("1190"),
                        ),
                    )
                }
            }
        assertEquals("accounting.gl_account_not_amendable", refused.code)
    }

    /**
     * The upward walk is the defence in depth for a chart written outside the service, so it does
     * not skip `CANCELLED` rows (#405): a chain through one, which the service never builds and
     * which is written here directly, is still returned whole.
     */
    @Test
    fun `the ancestor walk returns a chain through a cancelled account whole`() {
        val tenant = chartTenant("ancestors-through-cancelled")
        val root = approvedHeader(tenant, "1000", parent = null)
        val middle = approvedHeader(tenant, "1100", parent = root.id)
        val leaf = draft(tenant, tenant.author, "1110", parent = middle.id)
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, GlAccountStatus.CANCELLED.name)
            .where(GL_ACCOUNT.ID.eq(middle.id))
            .execute()

        assertEquals(
            listOf(middle.id, root.id),
            accounts.ancestorsOf(tenant.organisationId, leaf.id).map { it.id },
        )
    }

    @Test
    fun `neither the ordinary checker nor the author may cancel, and each refusal is DENIED`() {
        val tenant = chartTenant("refused")
        val stranded = draft(tenant, tenant.author, "1500")

        listOf(tenant.approver, tenant.author).forEach { actor ->
            val failure =
                assertFailsWith<MissingPermissionException> {
                    asRequest(tenant.organisationId, actor) {
                        lifecycle.cancelStranded(glCommand(tenant, stranded.id, actor, REASON))
                    }
                }
            assertEquals(PERMISSION, failure.permissionCode)
        }

        assertEquals(GlAccountStatus.DRAFT, statusOf(tenant, stranded.id))
        assertEquals(2, denied(tenant.organisationId, stranded.id, GL_CANCEL, "forbidden"))
        assertTrue(
            deniedMetadata(tenant.organisationId, stranded.id).all {
                "\"permissionCode\": \"$PERMISSION\"" in it
            },
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, REASON)
    }

    @Test
    fun `a cancellation needs a reason, a person and a draft`() {
        val tenant = chartTenant("controls")
        val stranded = draft(tenant, tenant.author, "1500")

        listOf(null, "   ").forEach { reason ->
            val failure =
                assertFailsWith<ApplicationException> {
                    cancelAsAdmin(tenant, stranded.id, reason)
                }
            assertEquals(PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED, failure.code)
        }
        assertEquals(
            2,
            denied(
                tenant.organisationId,
                stranded.id,
                GL_CANCEL,
                PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED,
            ),
        )
        val tooLong =
            assertFailsWith<ApplicationException> {
                cancelAsAdmin(tenant, stranded.id, "x".repeat(REASON_LIMIT + 1))
            }
        assertEquals(PostingErrorCodes.DRAFT_CANCEL_REASON_TOO_LONG, tooLong.code)
        assertEquals(
            1,
            denied(
                tenant.organisationId,
                stranded.id,
                GL_CANCEL,
                PostingErrorCodes.DRAFT_CANCEL_REASON_TOO_LONG,
            ),
        )

        // The system actor: no ambient request, so the command's identity stands, as for a job.
        val sentinel =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.cancelStranded(
                        glCommand(tenant, stranded.id, SystemActor.ID, "Batch clean-up"),
                    )
                }
            }
        assertTrue(sentinel is MissingPermissionException, "no system-actor exemption")
        val systemRows =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ENTITY_ID.eq(stranded.id))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                .and(AUDIT_EVENT.ACTOR_TYPE.eq("SYSTEM"))
                .fetch()
        assertEquals(1, systemRows.size)
        assertEquals(GlAccountStatus.DRAFT, statusOf(tenant, stranded.id))
    }

    @Test
    fun `only a draft is cancelled, so a submitted account is first rejected by a checker`() {
        val tenant = chartTenant("pending")
        val stranded = draft(tenant, tenant.author, "1500")

        asRequest(tenant.organisationId, tenant.author) {
            lifecycle.submit(glCommand(tenant, stranded.id, tenant.author, null))
        }
        val pending =
            assertFailsWith<ConflictException> {
                asRequest(tenant.organisationId, tenant.admin) {
                    lifecycle.cancelStranded(glCommand(tenant, stranded.id, tenant.admin, REASON))
                }
            }
        assertEquals(GL_TRANSITION_NOT_ALLOWED, pending.code)
        assertEquals(GlAccountStatus.PENDING_APPROVAL, statusOf(tenant, stranded.id))
    }

    @Test
    fun `the author's rules are unchanged, so the administrator still cannot amend or submit`() {
        val tenant = chartTenant("author-rules")
        val stranded = draft(tenant, tenant.author, "1500")

        val amend =
            assertFailsWith<ForbiddenOperationException> {
                asRequest(tenant.organisationId, tenant.admin) {
                    chart.update(
                        UpdateGlAccountCommand(
                            organisationId = tenant.organisationId,
                            actorId = tenant.admin,
                            accountId = stranded.id,
                            name = "Rewritten",
                        ),
                    )
                }
            }
        val submit =
            assertFailsWith<ForbiddenOperationException> {
                asRequest(tenant.organisationId, tenant.admin) {
                    lifecycle.submit(glCommand(tenant, stranded.id, tenant.admin, null))
                }
            }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_NOT_THE_MAKER, amend.code)
        assertEquals(PostingErrorCodes.GL_ACCOUNT_NOT_THE_MAKER, submit.code)
        assertEquals(GlAccountStatus.DRAFT, statusOf(tenant, stranded.id))
    }

    @Test
    fun `the cancellation, its log row and its audit row commit or roll back together`() {
        val tenant = chartTenant("atomic")
        val stranded = draft(tenant, tenant.author, "1500")

        asRequest(tenant.organisationId, tenant.admin) {
            transactions.executeWithoutResult { status ->
                lifecycle.cancelStranded(glCommand(tenant, stranded.id, tenant.admin, REASON))
                status.setRollbackOnly()
            }
        }

        assertEquals(GlAccountStatus.DRAFT, statusOf(tenant, stranded.id))
        assertEquals(
            0,
            dsl.fetchCount(
                GL_ACCOUNT_TRANSITION_LOG,
                GL_ACCOUNT_TRANSITION_LOG.ENTITY_ID.eq(stranded.id),
            ),
        )
        assertEquals(0, successRows(tenant.organisationId, stranded.id, GL_CANCEL).size)
    }

    // ---- Manual journal -------------------------------------------------------------------------

    @Test
    fun `an administrator cancels a stranded manual journal draft`() {
        val tenant = journals.provisionTenant("stranded-mj")
        val admin = journals.newAdministrator(tenant, "stranded-mj-admin")
        val stranded = journals.create(tenant, ManualJournalFixture.MAKER, "250.00")

        val cancelled =
            journals.inContext(tenant, admin) {
                manual.cancelStranded(
                    ManualJournalTransitionCommand(
                        journals.context(tenant, admin),
                        stranded.id,
                        REASON,
                    ),
                )
            }

        assertEquals(ManualJournalStatus.CANCELLED, cancelled.status)
        val log =
            dsl
                .selectFrom(MANUAL_JOURNAL_TRANSITION_LOG)
                .where(MANUAL_JOURNAL_TRANSITION_LOG.ORGANISATION_ID.eq(tenant.organisationId))
                .and(MANUAL_JOURNAL_TRANSITION_LOG.ENTITY_ID.eq(stranded.id))
                .fetch()
        assertEquals(listOf("CANCEL"), log.map { it.transitionName })
        assertEquals(listOf(admin), log.map { it.createdBy })
        assertEquals(listOf(REASON), log.map { it.reason })
        val audit = successRows(tenant.organisationId, stranded.id, MJ_CANCEL)
        assertEquals(listOf("HIGH"), audit.map { it.severity })
        assertTrue("\"reasonLength\": ${REASON.length}" in audit.single().metadataJsonb!!.data())
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, REASON)
    }

    @Test
    fun `no one else cancels a stranded journal, and the maker keeps their own cancel`() {
        val tenant = journals.provisionTenant("stranded-mj-refused")
        val admin = journals.newAdministrator(tenant, "stranded-mj-refused-admin")
        val approver = journals.newChecker("stranded-mj-approver-${uuidV7()}")
        tenants.grantSeededTenantRole(tenant.organisationId, approver, "ACCOUNTING_APPROVER")
        val stranded = journals.create(tenant, ManualJournalFixture.MAKER, "250.00")

        val refused =
            assertFailsWith<MissingPermissionException> {
                cancelJournal(tenant, approver, stranded.id, REASON)
            }
        assertEquals(PERMISSION, refused.permissionCode)
        assertEquals(1, denied(tenant.organisationId, stranded.id, MJ_CANCEL, "forbidden"))
        val noReason =
            assertFailsWith<ApplicationException> {
                cancelJournal(tenant, admin, stranded.id, null)
            }
        assertEquals(PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED, noReason.code)
        assertEquals(
            1,
            denied(
                tenant.organisationId,
                stranded.id,
                MJ_CANCEL,
                PostingErrorCodes.DRAFT_CANCEL_REASON_REQUIRED,
            ),
        )
        val sentinel =
            assertFailsWith<MissingPermissionException> {
                withRequestContext {
                    manual.cancelStranded(
                        ManualJournalTransitionCommand(
                            journals.context(tenant, SystemActor.ID),
                            stranded.id,
                            "Batch clean-up",
                        ),
                    )
                }
            }
        assertEquals(PERMISSION, sentinel.permissionCode)
        // The ordinary cancel is unchanged: the maker's alone, the administrator included.
        val notMaker =
            assertFailsWith<ForbiddenOperationException> {
                journals.inContext(tenant, admin) {
                    manual.cancel(
                        ManualJournalTransitionCommand(
                            journals.context(tenant, admin),
                            stranded.id,
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_NOT_THE_MAKER, notMaker.code)
        assertEquals(ManualJournalStatus.DRAFT, journalStatus(tenant, stranded.id))
    }

    @Test
    fun `only a journal draft is cancelled, so a submitted one is first rejected by a checker`() {
        val tenant = journals.provisionTenant("stranded-mj-pending")
        val admin = journals.newAdministrator(tenant, "stranded-mj-pending-admin")
        val stranded = journals.create(tenant, ManualJournalFixture.MAKER, "250.00")
        journals.submit(tenant, ManualJournalFixture.MAKER, stranded.id)

        val pending =
            assertFailsWith<ConflictException> {
                cancelJournal(tenant, admin, stranded.id, REASON)
            }

        assertEquals(PostingErrorCodes.MANUAL_JOURNAL_TRANSITION_NOT_ALLOWED, pending.code)
        assertEquals(ManualJournalStatus.PENDING_APPROVAL, journalStatus(tenant, stranded.id))
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun cancelJournal(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        journalId: UUID,
        reason: String?,
    ) = journals.inContext(tenant, actor) {
        manual.cancelStranded(
            ManualJournalTransitionCommand(journals.context(tenant, actor), journalId, reason),
        )
    }

    private data class ChartTenant(
        val organisationId: UUID,
        val author: UUID,
        val approver: UUID,
        val admin: UUID,
    )

    /** A tenant with a non-admin author and checker and a third actor holding `TENANT_ADMIN`. */
    private fun chartTenant(label: String): ChartTenant {
        val organisationId =
            tenants.createActiveOrganisation("stranded-$label", BOOTSTRAP)
        val author = journals.newChecker("stranded-author-${uuidV7()}")
        val approver = journals.newChecker("stranded-approver-${uuidV7()}")
        val admin = journals.newChecker("stranded-admin-${uuidV7()}")
        tenants.grantSeededTenantRole(organisationId, author, "ACCOUNTING_OPERATOR")
        tenants.grantSeededTenantRole(organisationId, approver, "ACCOUNTING_APPROVER")
        tenants.grantTenantAdmin(organisationId, admin)
        return ChartTenant(organisationId, author, approver, admin)
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun draft(
        tenant: ChartTenant,
        actor: UUID,
        code: String,
        usage: AccountUsage = AccountUsage.POSTABLE,
        parent: UUID? = null,
        control: Boolean = false,
    ): GlAccount =
        asRequest(tenant.organisationId, actor) {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = tenant.organisationId,
                    actorId = actor,
                    code = AccountCode(code),
                    name = "Account $code",
                    accountClass = AccountClass.ASSET,
                    usage = usage,
                    parentAccountId = parent,
                    isControlAccount = control,
                    controlSubledgerKind = if (control) CONTROL_KIND else null,
                ),
            )
        }

    private fun approvedHeader(
        tenant: ChartTenant,
        code: String,
        parent: UUID?,
    ): GlAccount {
        val header =
            draft(tenant, tenant.author, code, usage = AccountUsage.HEADER, parent = parent)
        asRequest(tenant.organisationId, tenant.author) {
            lifecycle.submit(glCommand(tenant, header.id, tenant.author, null))
        }
        return asRequest(tenant.organisationId, tenant.approver) {
            lifecycle.approve(glCommand(tenant, header.id, tenant.approver, null))
        }
    }

    private fun cancelAsAdmin(
        tenant: ChartTenant,
        accountId: UUID,
        reason: String?,
    ) = asRequest(tenant.organisationId, tenant.admin) {
        lifecycle.cancelStranded(glCommand(tenant, accountId, tenant.admin, reason))
    }

    private fun glCommand(
        tenant: ChartTenant,
        accountId: UUID,
        actor: UUID,
        reason: String?,
    ) = GlAccountTransitionCommand(tenant.organisationId, accountId, actor, reason)

    private fun statusOf(
        tenant: ChartTenant,
        accountId: UUID,
    ) = accounts.findById(tenant.organisationId, accountId)?.status

    private fun journalStatus(
        tenant: ManualJournalFixture.Tenant,
        journalId: UUID,
    ) = dsl
        .select(MANUAL_JOURNAL.STATUS)
        .from(MANUAL_JOURNAL)
        .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(tenant.organisationId))
        .and(MANUAL_JOURNAL.ID.eq(journalId))
        .fetchOne(MANUAL_JOURNAL.STATUS)
        ?.let(ManualJournalStatus::valueOf)

    private fun <T> asRequest(
        organisationId: UUID,
        actorId: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(organisationId),
                actor = ActorContext(actorId, null, null, null),
            ),
        ) { withRequestContext(block) }

    private fun successRows(
        organisationId: UUID,
        entityId: UUID,
        action: String,
    ) = dsl
        .selectFrom(AUDIT_EVENT)
        .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
        .and(AUDIT_EVENT.ENTITY_ID.eq(entityId))
        .and(AUDIT_EVENT.ACTION.eq(action))
        .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
        .fetch()

    private fun deniedMetadata(
        organisationId: UUID,
        entityId: UUID,
    ): List<String> =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ENTITY_ID.eq(entityId))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .mapNotNull { it?.data() }

    private fun denied(
        organisationId: UUID,
        entityId: UUID,
        action: String,
        refusalCode: String,
    ): Int =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ENTITY_ID.eq(entityId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .count { it?.data()?.contains("\"refusalCode\": \"$refusalCode\"") == true }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val BOOTSTRAP: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        val CONTROL_KIND = ControlSubledgerKind.LOAN_PRINCIPAL

        const val PERMISSION = "accounting_draft.cancel"
        const val GL_CANCEL = "gl_account.cancel_stranded"
        const val MJ_CANCEL = "journal.cancel_stranded"
        const val REASON = "The author has left the organisation"
        const val REASON_LIMIT = 500
        const val PAGE = 100
        const val HAS_CHILDREN = "accounting.gl_account_has_children"
        const val GL_TRANSITION_NOT_ALLOWED = "accounting.gl_account_transition_not_allowed"
    }
}
