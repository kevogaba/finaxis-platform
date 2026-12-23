package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.application.classification.ClassifyGlAccountCommand
import com.finaxis.platform.accounting.application.classification.GlAccountClassificationService
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A GL account records its creation, amendments and lifecycle transitions in
 * `configuration_change` (#504, ADR 0060 D9), in the writer's own transaction. The `audit_event`
 * rows the accounting writers already wrote are unchanged, and no name reaches `audit_event`
 * through the change log (ERD "Writing a change row", decision B, and the accounting free-text
 * rule).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class GlAccountConfigurationChangeIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val chart: ChartOfAccountsService,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
    private val context: ApplicationContext,
) {
    private fun boundPackOf(organisationId: UUID): UUID =
        checkNotNull(
            dsl
                .select(ORGANISATION_REGULATORY_BINDING.PACK_ID)
                .from(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
                .fetchOne(ORGANISATION_REGULATORY_BINDING.PACK_ID),
        )

    private val tx = TransactionTemplate(transactionManager)
    private val rows = ConfigurationChangeRows(dsl)
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `creating an account records an ADD row per stored column and none for an absent one`() {
        val organisationId = organisation("create")
        val account = create(organisationId)

        val recorded = rows.forEntity(organisationId, account.id)

        assertEquals(
            setOf(
                "account_code",
                "account_name",
                "account_class",
                "account_usage",
                "is_contra_account",
                "manual_posting_allowed",
                "is_control_account",
                "currency_code",
                "is_monetary",
                "status",
            ),
            recorded.map { it.columnAffected }.toSet(),
        )
        assertTrue(recorded.all { it.changeKind == "ADD" && it.tableAffected == "gl_account" })
        assertEquals(
            "Cash at bank",
            recorded.single { it.columnAffected == "account_name" }.newText,
        )
        assertEquals("DRAFT", recorded.single { it.columnAffected == "status" }.newText)
    }

    @Test
    fun `approval records the status change with the checker as approver`() {
        val organisationId = organisation("approve")
        val account = create(organisationId)
        val approver = checker()
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }
        withRequestContext { lifecycle.approve(command(organisationId, account.id, approver)) }

        val statuses =
            rows.forEntity(organisationId, account.id).filter {
                it.columnAffected == "status" && it.changeKind == "MODIFY"
            }

        assertEquals(
            listOf("DRAFT" to "PENDING_APPROVAL", "PENDING_APPROVAL" to "ACTIVE"),
            statuses.map { it.oldText to it.newText },
        )
        assertEquals(listOf(null, approver), statuses.map { it.approvedBy })
        assertEquals(approver, statuses.last().actorUserId)
    }

    @Test
    fun `deactivation records the status change, no approver and no reason`() {
        val organisationId = organisation("deactivate")
        val account = activeAccount(organisationId)
        withRequestContext {
            lifecycle.deactivate(command(organisationId, account.id, MAKER, "Branch closed"))
        }

        val last = rows.forEntity(organisationId, account.id).last()

        assertEquals(
            Triple("status", "ACTIVE", "INACTIVE"),
            Triple(last.columnAffected, last.oldText, last.newText),
        )
        assertNull(last.approvedBy)
        assertTrue(
            rows
                .forEntity(organisationId, account.id)
                .none { it.columnAffected == "status_reason" },
            "a transition's reason is never recorded in the change log",
        )
    }

    @Test
    fun `renaming an approved account records one row and puts neither name in audit_event`() {
        val organisationId = organisation("rename")
        val account = activeAccount(organisationId)
        val before = rows.forEntity(organisationId, account.id).size

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    accountId = account.id,
                    name = "Cash at bank renamed",
                ),
            )
        }

        val added = rows.forEntity(organisationId, account.id).drop(before)
        assertEquals(
            listOf(Triple("account_name", "Cash at bank", "Cash at bank renamed")),
            added.map { Triple(it.columnAffected, it.oldText, it.newText) },
        )
        assertEquals(0, auditMentions(organisationId, "Cash at bank"))
    }

    @Test
    fun `classifying an account records one row per scheme and form on the account`() {
        val organisationId = organisation("classify")
        val account = create(organisationId)
        val line =
            ReportingLineFixture(
                context.getBean(IsolatedPostgresDatabase::class.java).ownerDsl,
            ).line(
                LineRow(
                    packId = boundPackOf(organisationId),
                    scheme = "RETURN_LINE",
                    statementCode = "CHANGE_LOG_FORM",
                ),
            )

        withRequestContext {
            context.getBean(GlAccountClassificationService::class.java).classify(
                ClassifyGlAccountCommand(
                    organisationId,
                    MAKER,
                    account.id,
                    listOf(
                        AccountClassification(
                            ClassificationScheme.RETURN_LINE,
                            "CHANGE_LOG_FORM",
                            line,
                        ),
                    ),
                ),
            )
        }

        val row =
            rows.forEntity(organisationId, account.id).single {
                it.tableAffected == "gl_account_classification"
            }
        assertEquals("ADD" to "RETURN_LINE.CHANGE_LOG_FORM", row.changeKind to row.columnAffected)
        assertEquals(line.toString(), row.newText)
        assertEquals(MAKER, row.actorUserId)
    }

    @Test
    fun `an amendment that changes nothing records nothing`() {
        val organisationId = organisation("noop")
        val account = create(organisationId)
        val before = rows.forEntity(organisationId, account.id).size

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    accountId = account.id,
                    name = "Cash at bank",
                ),
            )
        }

        assertEquals(before, rows.forEntity(organisationId, account.id).size)
    }

    @Test
    fun `a rolled-back amendment leaves no change row`() {
        val organisationId = organisation("rollback")
        val account = create(organisationId)
        val before = rows.forEntity(organisationId, account.id).size

        tx.execute {
            withRequestContext {
                chart.update(
                    UpdateGlAccountCommand(
                        organisationId = organisationId,
                        actorId = MAKER,
                        accountId = account.id,
                        name = "Renamed",
                    ),
                )
            }
            it.setRollbackOnly()
        }

        assertEquals(before, rows.forEntity(organisationId, account.id).size)
    }

    @Test
    fun `a rejection records the status change back to DRAFT with no approver`() {
        val organisationId = organisation("reject")
        val account = create(organisationId)
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }
        val before = rows.forEntity(organisationId, account.id).size

        withRequestContext {
            lifecycle.reject(command(organisationId, account.id, checker(), "Needs work"))
        }

        val added = rows.forEntity(organisationId, account.id).drop(before)
        assertEquals(
            listOf(Triple("status", "PENDING_APPROVAL", "DRAFT")),
            added.map { Triple(it.columnAffected, it.oldText, it.newText) },
        )
        assertNull(added.single().approvedBy)
        assertEquals(checker(), added.single().actorUserId)
    }

    @Test
    fun `cancelling a stranded control draft records its control class being released`() {
        val organisationId = organisation("cancel-control")
        val account = createControl(organisationId)
        val before = rows.forEntity(organisationId, account.id).size

        withRequestContext {
            lifecycle.cancelStranded(command(organisationId, account.id, checker(), "Orphaned"))
        }

        val added = rows.forEntity(organisationId, account.id).drop(before)
        assertEquals(
            setOf(
                Triple("is_control_account", "true", "false"),
                Triple("control_subledger_kind", "LOAN_PRINCIPAL", null),
                Triple("status", "DRAFT", "CANCELLED"),
            ),
            added.map { Triple(it.columnAffected, it.oldText, it.newText) }.toSet(),
        )
        assertTrue(added.all { it.approvedBy == null })
    }

    @Test
    fun `a non-text amendment records one row for the flag it changed`() {
        val organisationId = organisation("flag")
        val account = create(organisationId)
        val before = rows.forEntity(organisationId, account.id).size

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    accountId = account.id,
                    manualPostingAllowed = true,
                ),
            )
        }

        val added = rows.forEntity(organisationId, account.id).drop(before)
        assertEquals(
            listOf(Triple("manual_posting_allowed", "false", "true")),
            added.map { Triple(it.columnAffected, it.oldText, it.newText) },
        )
    }

    private fun organisation(label: String): UUID {
        val organisationId = tenants.createActiveOrganisation("gl-change-$label", MAKER)
        tenants.grantTenantAdmin(organisationId, checker())
        return organisationId
    }

    /** A postable `DRAFT` that is a control account of the loan-principal class. */
    private fun createControl(organisationId: UUID): GlAccount =
        withRequestContext {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    code = AccountCode("1020"),
                    name = "Loan principal control",
                    accountClass = AccountClass.ASSET,
                    usage = AccountUsage.POSTABLE,
                    isControlAccount = true,
                    controlSubledgerKind = ControlSubledgerKind.LOAN_PRINCIPAL,
                ),
            )
        }

    private fun create(organisationId: UUID): GlAccount =
        withRequestContext {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    code = AccountCode("1010"),
                    name = "Cash at bank",
                    accountClass = AccountClass.ASSET,
                    usage = AccountUsage.POSTABLE,
                ),
            )
        }

    /** A `DRAFT` submitted by [MAKER] and approved by the checker: `ACTIVE`. */
    private fun activeAccount(organisationId: UUID): GlAccount {
        val account = create(organisationId)
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }
        withRequestContext { lifecycle.approve(command(organisationId, account.id, checker())) }
        return account
    }

    private fun command(
        organisationId: UUID,
        accountId: UUID,
        actorId: UUID,
        reason: String? = "Because",
    ) = GlAccountTransitionCommand(
        organisationId = organisationId,
        accountId = accountId,
        actorId = actorId,
        reason = reason,
    )

    /** Audit rows of [organisationId] whose before, after, metadata or reason hold [text]. */
    private fun auditMentions(
        organisationId: UUID,
        text: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID.eq(organisationId).and(
                DSL.condition(
                    "concat_ws(' ', {0}::text, {1}::text, {2}::text, {3}) like {4}",
                    AUDIT_EVENT.BEFORE_JSONB,
                    AUDIT_EVENT.AFTER_JSONB,
                    AUDIT_EVENT.METADATA_JSONB,
                    AUDIT_EVENT.REASON,
                    DSL.inline("%$text%"),
                ),
            ),
        )

    private fun checker(): UUID {
        val existing =
            dsl
                .select(USER_ACCOUNT.ID)
                .from(USER_ACCOUNT)
                .where(USER_ACCOUNT.USERNAME.eq(CHECKER_USERNAME))
                .fetchOne(USER_ACCOUNT.ID)
        if (existing != null) {
            return existing
        }
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, CHECKER_USERNAME)
            .set(USER_ACCOUNT.EMAIL, "$CHECKER_USERNAME@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "GL Change Checker")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        const val CHECKER_USERNAME = "gl.change.checker"
    }
}
