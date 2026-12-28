package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ManualJournalFixture
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The maker's half of an opening-balance batch against PostgreSQL through the production wiring
 * (#520, ADR 0061 D4, W3, B4, R3): one open batch per tenant, every line judged and nothing kept
 * on a refusal, a CSV file refused whole with rows named and no cell echoed, the maker alone
 * changes and submits a draft, a stale version and a non-draft are refused, and an administrator
 * cancels a stranded draft only through break-glass.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class OpeningBatchLifecycleIntegrationTests(
    private val preparation: OpeningBatchPreparationService,
    manual: ManualJournalService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val equityByOrganisation = HashMap<UUID, UUID>()

    @Test
    fun `a draft is created in the maker's name with no journal, and an audit row is written`() {
        val tenant = provision("opening-create")

        val batch = create(tenant, tenant.maker, description = "Migration balances")

        assertEquals(OpeningBatchStatus.DRAFT, batch.status)
        assertEquals(tenant.maker, batch.createdBy)
        assertEquals(tenant.businessDate.minusDays(1), batch.openingDate)
        assertEquals(
            0,
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId)),
        )
        assertEquals(1, auditCount(tenant, "opening_balance.create"))
    }

    @Test
    fun `a second open batch for the same tenant is refused as already existing`() {
        val tenant = provision("opening-one-open")
        create(tenant, tenant.maker)

        val refusal = assertFailsWith<ConflictException> { create(tenant, tenant.maker) }

        assertEquals(PostingErrorCodes.OPENING_BATCH_EXISTS, refusal.code)
    }

    @Test
    fun `an opening date on or after the business date is refused`() {
        val tenant = provision("opening-date")

        val refusal =
            assertFailsWith<InvalidOperationException> {
                create(tenant, tenant.maker, openingDate = tenant.businessDate)
            }

        assertEquals(PostingErrorCodes.OPENING_DATE_NOT_BEFORE_BUSINESS_DATE, refusal.code)
    }

    @Test
    fun `a balanced line set is kept with its functional amounts, and replaces the last one`() {
        val tenant = provision("opening-lines")
        val batch = create(tenant, tenant.maker)

        val replaced =
            fx.inContext(tenant, tenant.maker) {
                preparation.replaceLines(
                    context(tenant),
                    batch.id,
                    balanced(tenant, "150.00"),
                    expectedRowVersion = batch.rowVersion,
                )
            }

        assertEquals(1L, replaced.rowVersion - batch.rowVersion)
        assertEquals(2, lineCount(batch.id))
        assertEquals(1, auditCount(tenant, "opening_balance.replace_lines"))
    }

    @Test
    fun `one bad line refuses the whole line set and keeps none of it`() {
        val tenant = provision("opening-bad-line")
        val batch = create(tenant, tenant.maker)
        val bad = balanced(tenant, "150.00") + line(3, UUID.randomUUID(), PostingSide.DEBIT, "1")

        val refusal =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.maker) {
                    preparation.replaceLines(context(tenant), batch.id, bad, batch.rowVersion)
                }
            }

        assertEquals(PostingErrorCodes.OPENING_LINES_INVALID, refusal.code)
        assertEquals("Row 3: account_unknown.", refusal.safeDetail)
        assertEquals(0, lineCount(batch.id))
    }

    @Test
    fun `a stale row version is refused and no line is written`() {
        val tenant = provision("opening-stale")
        val batch = create(tenant, tenant.maker)

        val refusal =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.maker) {
                    preparation.replaceLines(
                        context(tenant),
                        batch.id,
                        balanced(tenant, "10"),
                        expectedRowVersion = batch.rowVersion + 7,
                    )
                }
            }

        assertEquals(PostingErrorCodes.OPENING_BATCH_STALE, refusal.code)
        assertEquals(0, lineCount(batch.id))
    }

    @Test
    fun `a person other than the maker cannot change the draft`() {
        val tenant = provision("opening-not-maker")
        val batch = create(tenant, tenant.maker)
        val stranger = tenant.checker

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                fx.inContext(tenant, stranger) {
                    preparation.amend(
                        context(tenant, stranger),
                        batch.id,
                        null,
                        "Changed",
                        batch.rowVersion,
                    )
                }
            }

        assertEquals(PostingErrorCodes.OPENING_BATCH_NOT_THE_MAKER, refusal.code)
    }

    @Test
    fun `submitting an unbalanced batch is refused and a balanced one moves to pending approval`() {
        val tenant = provision("opening-submit")
        val batch = create(tenant, tenant.maker)
        val unbalanced =
            listOf(
                line(1, tenant.cashAccountId, PostingSide.DEBIT, "100"),
                line(2, equity(tenant), PostingSide.CREDIT, "90"),
            )
        val withLines = replace(tenant, batch.id, unbalanced, batch.rowVersion)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(
                    tenant,
                    tenant.maker,
                ) { preparation.submit(context(tenant), withLines.id) }
            }
        assertEquals(PostingErrorCodes.OPENING_BATCH_UNBALANCED, refusal.code)

        val balanced = replace(tenant, batch.id, balanced(tenant, "100"), withLines.rowVersion)
        val pending =
            fx.inContext(tenant, tenant.maker) { preparation.submit(context(tenant), balanced.id) }

        assertEquals(OpeningBatchStatus.PENDING_APPROVAL, pending.status)
        assertEquals(tenant.maker, pending.submittedBy)
        assertNotNull(pending.submittedAt)
        assertNull(pending.decidedBy)
    }

    @Test
    fun `the maker withdraws a draft, and the tenant may open a new batch afterwards`() {
        val tenant = provision("opening-withdraw")
        val first = create(tenant, tenant.maker)

        val cancelled =
            fx.inContext(tenant, tenant.maker) {
                preparation.cancel(context(tenant), first.id, reason = "Wrong date")
            }

        assertEquals(OpeningBatchStatus.CANCELLED, cancelled.status)
        assertEquals("Wrong date", cancelled.statusReason)
        val second = create(tenant, tenant.maker)
        assertEquals(OpeningBatchStatus.DRAFT, second.status)
    }

    @Test
    fun `a csv file is kept whole when every row is good, and refused by row when one is not`() {
        val tenant = provision("opening-csv")
        val batch = create(tenant, tenant.maker)
        val good =
            "${OpeningCsvParser.HEADER}\n1010,,KES,DEBIT,100,,\n3010,,KES,CREDIT,100,,\n"
        val bad = "${OpeningCsvParser.HEADER}\n1010,,KES,DEBIT,100,,\n9999,,KES,CREDIT,100,,\n"

        val refusal =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.maker) {
                    preparation.importCsv(context(tenant), batch.id, bad, batch.rowVersion)
                }
            }
        assertEquals(PostingErrorCodes.OPENING_IMPORT_INVALID, refusal.code)
        assertEquals("Row 3: account_unknown.", refusal.safeDetail)
        assertEquals(0, lineCount(batch.id))

        val imported =
            fx.inContext(tenant, tenant.maker) {
                preparation.importCsv(context(tenant), batch.id, good, batch.rowVersion)
            }
        assertEquals(2, lineCount(imported.id))
    }

    @Test
    fun `an administrator cancels a stranded draft only with a reason, and it is recorded`() {
        val tenant = provision("opening-stranded")
        val batch = create(tenant, tenant.maker)
        val administrator = fx.newAdministrator(tenant, "opening-admin")

        val cancelled =
            fx.inContext(tenant, administrator) {
                preparation.cancelStranded(context(tenant, administrator), batch.id, "Maker left")
            }

        assertEquals(OpeningBatchStatus.CANCELLED, cancelled.status)
        assertEquals(1, auditCount(tenant, "opening_balance.cancel_stranded"))
    }

    @Test
    fun `cancelling a stranded draft, which answers with it, also needs its view`() {
        val tenant = provision("opening-stranded-view")
        val batch = create(tenant, tenant.maker)
        val administrator = fx.newAdministrator(tenant, "opening-no-view")
        denyView(tenant, administrator)

        assertFailsWith<MissingPermissionException> {
            fx.inContext(tenant, administrator) {
                preparation.cancelStranded(context(tenant, administrator), batch.id, "Maker left")
            }
        }

        val status =
            dsl
                .selectFrom(OPENING_BALANCE_BATCH)
                .where(OPENING_BALANCE_BATCH.ID.eq(batch.id))
                .fetchSingle()
                .status
        assertEquals(OpeningBatchStatus.DRAFT.name, status)
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun denyView(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
    ) {
        dsl.execute(
            "INSERT INTO public.membership_permission (membership_id, permission_id, " +
                "organisation_id, effect, granted_at, created_at, updated_at) " +
                "SELECT m.id, p.id, m.organisation_id, 'DENY', NOW(), NOW(), NOW() " +
                "FROM public.user_organisation_membership m, public.permission p " +
                "WHERE m.organisation_id = ? AND m.user_id = ? " +
                "AND p.permission_code = 'opening_balance.view'",
            tenant.organisationId,
            actor,
        )
    }

    private fun provision(label: String): ManualJournalFixture.Tenant {
        val tenant = fx.provisionTenant(label)
        equityByOrganisation[tenant.organisationId] =
            fx.manualAccount(tenant.organisationId, "3010", "EQUITY")
        fx.grantDirectly(
            tenant.organisationId,
            tenant.maker,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
        )
        fx.grantDirectly(
            tenant.organisationId,
            tenant.checker,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
        )
        return tenant
    }

    private fun create(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID,
        openingDate: LocalDate? = null,
        description: String? = null,
    ) = fx.inContext(tenant, actor) {
        preparation.create(context(tenant, actor), openingDate, description)
    }

    private fun replace(
        tenant: ManualJournalFixture.Tenant,
        batchId: UUID,
        lines: List<OpeningLineInput>,
        rowVersion: Long,
    ) = fx.inContext(tenant, tenant.maker) {
        preparation.replaceLines(context(tenant), batchId, lines, rowVersion)
    }

    private fun equity(tenant: ManualJournalFixture.Tenant): UUID =
        checkNotNull(equityByOrganisation[tenant.organisationId]) { "provision the tenant first" }

    private fun context(
        tenant: ManualJournalFixture.Tenant,
        actor: UUID = tenant.maker,
    ): AccountingContext = AccountingContext(tenant.organisationId, null, actor)

    private fun balanced(
        tenant: ManualJournalFixture.Tenant,
        amount: String,
    ): List<OpeningLineInput> =
        listOf(
            line(1, tenant.cashAccountId, PostingSide.DEBIT, amount),
            line(2, equity(tenant), PostingSide.CREDIT, amount),
        )

    private fun line(
        number: Int,
        accountId: UUID,
        side: PostingSide,
        amount: String,
    ) = OpeningLineInput(
        lineNumber = number,
        accountId = accountId,
        branchId = null,
        branchUnresolved = false,
        side = side,
        amount = BigDecimal(amount),
        currencyCode = "KES",
        exchangeRate = null,
        subledgerItemCount = null,
    )

    private fun lineCount(batchId: UUID): Int =
        dsl.fetchCount(OPENING_BALANCE_LINE, OPENING_BALANCE_LINE.BATCH_ID.eq(batchId))

    private fun auditCount(
        tenant: ManualJournalFixture.Tenant,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(
                    tenant.organisationId,
                ).and(AUDIT_EVENT.ACTION.eq(action)),
        )
}
