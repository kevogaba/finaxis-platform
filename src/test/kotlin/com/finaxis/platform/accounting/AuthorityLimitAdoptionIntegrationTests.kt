package com.finaxis.platform.accounting

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalApproval
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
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
 * The authority limit adopters on the real approval and reversal paths (#508, Task 8, ADR 0060
 * W5 and D10).
 *
 * A tenant with no limit sees no change; a limit over an act refuses it with the single named
 * code, leaves the draft pending or the original unreversed, and writes one `DENIED` row that
 * names the class and holds no amount. Within and equal are approved. Every label carries the
 * reserved prefix (`AL-MJ` for approval, `AL-REV` for reversal), every tenant is fresh, and every
 * assertion filters by the test's own organisation.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators, and a fixture per path; one class covers both paths.
@Suppress("LongParameterList", "LargeClass")
class AuthorityLimitAdoptionIntegrationTests(
    private val manual: ManualJournalService,
    engine: PostingEngine,
    private val postings: PostingTransactionBoundary,
    private val reversals: JournalReversalService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val manualFx = ManualJournalFixture(dsl, manual, tenants, schema)
    private val reversalFx = JournalReversalFixture(dsl, engine, tenants, schema, postings)
    private val rows = AuthorityLimitRows(dsl)
    private val mapper = ObjectMapper()

    @Test
    fun `AL-MJ a tenant with no limits approves a draft exactly as before`() {
        val tenant = manualFx.provisionTenant("AL-MJ no limits")
        val draft = submittedDraft(tenant, "250.00")

        val approval = approve(tenant, tenant.checker, draft)

        assertEquals(ManualJournalStatus.POSTED, approval.journal.status)
        assertEquals(1, manualFx.journalCount(tenant))
        assertEquals(0, deniedRows(tenant.organisationId, APPROVE_ACTION).size)
    }

    @Test
    fun `AL-MJ a limit for the other class leaves approval unchanged`() {
        val tenant = manualFx.provisionTenant("AL-MJ other class")
        limit(
            tenant,
            tenant.checker,
            AuthoritySubjectType.USER,
            AuthorityOperationClass.JOURNAL_REVERSE,
            "1.00",
        )
        val draft = submittedDraft(tenant, "250.00")

        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, tenant.checker, draft).journal.status,
        )
        assertEquals(0, deniedRows(tenant.organisationId, APPROVE_ACTION).size)
    }

    @Test
    fun `AL-MJ a checker over the role limit is refused and the draft stays pending`() {
        val tenant = manualFx.provisionTenant("AL-MJ over role")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, roleOf(tenant, checker), AuthoritySubjectType.ROLE, APPROVE, "100.00")
        val draft = submittedDraft(tenant, "250.00")

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(tenant, checker, draft)
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
        assertEquals(
            ManualJournalStatus.PENDING_APPROVAL,
            statusOf(draft),
            "the refusal rolls the act back, so the draft stays submitted",
        )
        assertEquals(0, manualFx.journalCount(tenant))
        assertEquals(
            0,
            dsl.fetchCount(
                POSTING_REQUEST,
                POSTING_REQUEST.ORGANISATION_ID.eq(tenant.organisationId),
            ),
        )
    }

    @Test
    fun `AL-MJ the DENIED row names the class and holds no amount`() {
        val tenant = manualFx.provisionTenant("AL-MJ denied row")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, roleOf(tenant, checker), AuthoritySubjectType.ROLE, APPROVE, "100.00")
        val draft = submittedDraft(tenant, "250.00")
        assertFailsWith<ForbiddenOperationException> { approve(tenant, checker, draft) }

        val denied = deniedRows(tenant.organisationId, APPROVE_ACTION).single()

        assertEquals(draft, denied.resourceId)
        assertEquals(tenant.branchId, denied.branchId)
        assertEquals(
            mapOf(
                "refusalCode" to PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED,
                "operationClass" to APPROVE.name,
            ),
            denied.metadata,
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "250.00", "100.00")
    }

    @Test
    fun `AL-MJ a second checker whose user limit covers the amount approves it`() {
        val tenant = manualFx.provisionTenant("AL-MJ user covers")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, checker, AuthoritySubjectType.USER, APPROVE, "300.00")
        val draft = submittedDraft(tenant, "250.00")

        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, checker, draft).journal.status,
        )
        assertEquals(1, manualFx.journalCount(tenant))
    }

    @Test
    fun `AL-MJ a user limit replaces a higher role limit at approval`() {
        val tenant = manualFx.provisionTenant("AL-MJ user over role")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, roleOf(tenant, checker), AuthoritySubjectType.ROLE, APPROVE, "1000.00")
        limit(tenant, checker, AuthoritySubjectType.USER, APPROVE, "100.00")
        val draft = submittedDraft(tenant, "250.00")

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(tenant, checker, draft)
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
    }

    @Test
    fun `AL-MJ the highest role limit applies at approval`() {
        val tenant = manualFx.provisionTenant("AL-MJ highest role")
        val checker = approverWith(tenant, APPROVER_CODES)
        approverWith(tenant, APPROVER_CODES, checker)
        val roles = rolesOf(tenant, checker)
        assertEquals(2, roles.size, "the checker holds two roles")
        limit(tenant, roles[0], AuthoritySubjectType.ROLE, APPROVE, "100.00")
        limit(tenant, roles[1], AuthoritySubjectType.ROLE, APPROVE, "300.00")
        val draft = submittedDraft(tenant, "250.00")

        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, checker, draft).journal.status,
        )
    }

    @Test
    fun `AL-MJ an amount equal to the limit is approved`() {
        val tenant = manualFx.provisionTenant("AL-MJ equal")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, checker, AuthoritySubjectType.USER, APPROVE, "250.00")
        val draft = submittedDraft(tenant, "250.00")

        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, checker, draft).journal.status,
        )
        assertEquals(0, deniedRows(tenant.organisationId, APPROVE_ACTION).size)
    }

    @Test
    fun `AL-MJ a branch-scoped role limit governs a journal of its branch only`() {
        val tenant = manualFx.provisionTenant("AL-MJ branch scope")
        val checker = approverWith(tenant, APPROVER_CODES)
        val otherBranch = schema.insertBranch(tenant.organisationId, "AL-MJ-B2")
        tenants.grantBranchPermissionsWithViews(
            tenant.organisationId,
            otherBranch,
            checker,
            *APPROVER_CODES.toTypedArray(),
        )
        limit(
            tenant,
            branchRoleOf(tenant, otherBranch),
            AuthoritySubjectType.ROLE,
            APPROVE,
            "100.00",
        )
        val headOfficeDraft = submittedDraft(tenant, "250.00")
        val branchDraft = submittedDraft(tenant.copy(branchId = otherBranch), "250.00")

        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, checker, headOfficeDraft).journal.status,
            "a limit held at another branch does not count for this one",
        )
        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(tenant.copy(branchId = otherBranch), checker, branchDraft)
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
        assertEquals(
            otherBranch,
            deniedRows(tenant.organisationId, APPROVE_ACTION).single().branchId,
        )
    }

    @Test
    fun `AL-MJ the functional amount is judged, so a foreign amount under the limit is refused`() {
        val tenant = manualFx.provisionTenant("AL-MJ functional over")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, checker, AuthoritySubjectType.USER, APPROVE, "1000.00")
        val draft = foreignDraft(tenant, foreign = "10.00", rate = "129.5", functional = "1295.00")
        val counter = journalCounter(tenant)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(tenant, checker, draft)
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
        assertEquals(ManualJournalStatus.PENDING_APPROVAL, statusOf(draft))
        assertEquals(0, manualFx.journalCount(tenant))
        assertEquals(counter, journalCounter(tenant), "a refused approval burns no journal number")
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "10.00", "1295.00")
    }

    @Test
    fun `AL-MJ a foreign amount over the limit whose functional amount is within it is approved`() {
        val tenant = manualFx.provisionTenant("AL-MJ functional under")
        val checker = approverWith(tenant, APPROVER_CODES)
        limit(tenant, checker, AuthoritySubjectType.USER, APPROVE, "100.00")
        val draft = foreignDraft(tenant, foreign = "150.00", rate = "0.5", functional = "75.00")

        assertEquals(
            ManualJournalStatus.POSTED,
            approve(tenant, checker, draft).journal.status,
            "the functional amount, 75.00, is within the limit whatever the foreign one says",
        )
        assertEquals(0, deniedRows(tenant.organisationId, APPROVE_ACTION).size)
    }

    @Test
    fun `AL-REV a tenant with no limits reverses an original exactly as before`() {
        val tenant = reversalFx.provisionTenant("AL-REV no limits")
        val original = reversalFx.postOriginal(tenant)

        reverse(tenant, original.journalEntryId, "Undo a mis-posting")

        assertEquals(1, reversalFx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `AL-REV a reversal over the reverser's limit is refused and the original stays`() {
        val tenant = reversalFx.provisionTenant("AL-REV over limit")
        val original = reversalFx.postOriginal(tenant, debit = "500.00")
        limit(
            tenant.organisationId,
            tenant.businessDate,
            tenant.checker,
            AuthoritySubjectType.USER,
            REVERSE,
            "100.00",
        )
        val requests = postingRequests(tenant)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                reverse(tenant, original.journalEntryId, "Undo a mis-posting")
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
        assertEquals(0, reversalFx.reversalsOf(tenant, original.journalEntryId))
        assertEquals(requests, postingRequests(tenant), "the refusal posts no request")
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Undo a mis-posting",
            "500.00",
            "100.00",
        )
        assertEquals(
            1,
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(tenant.organisationId)),
        )
        val denied = deniedRows(tenant.organisationId, REVERSE_ACTION).single()
        assertEquals(original.journalEntryId, denied.resourceId)
        assertEquals(tenant.branchId, denied.branchId)
        assertEquals(
            mapOf(
                "refusalCode" to PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED,
                "operationClass" to REVERSE.name,
            ),
            denied.metadata,
        )
    }

    @Test
    fun `AL-REV a reversal equal to the limit is allowed`() {
        val tenant = reversalFx.provisionTenant("AL-REV equal")
        val original = reversalFx.postOriginal(tenant, debit = "500.00")
        limit(
            tenant.organisationId,
            tenant.businessDate,
            tenant.checker,
            AuthoritySubjectType.USER,
            REVERSE,
            "500.00",
        )

        reverse(tenant, original.journalEntryId, "Undo a mis-posting")

        assertEquals(1, reversalFx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `AL-REV a replay by another reverser under a lower limit is refused, not recorded`() {
        val tenant = reversalFx.provisionTenant("AL-REV replay lower")
        val original = reversalFx.postOriginal(tenant, debit = "500.00")
        reverse(tenant, original.journalEntryId, "Undo a mis-posting")
        val second = reversalFx.newChecker("AL-REV-second-${uuidV7()}")
        tenants.grantTenantPermissionsWithViews(
            tenant.organisationId,
            second,
            AccountingPermissions.JOURNAL_REVERSE,
            AccountingPermissions.JOURNAL_VIEW,
        )
        limit(
            tenant.organisationId,
            tenant.businessDate,
            second,
            AuthoritySubjectType.USER,
            REVERSE,
            "100.00",
        )

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                reverse(tenant, original.journalEntryId, "Undo a mis-posting", second)
            }

        assertEquals(PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED, refusal.code)
        assertEquals(
            0,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(tenant.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.JOURNAL_REVERSE_REPLAYED)),
            ),
            "the limit is judged before the replay, so no replay-by-another-actor row exists",
        )
        assertEquals(1, reversalFx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `AL-REV a session on another branch is refused the branch mismatch before the limit`() {
        val tenant = reversalFx.provisionTenant("AL-REV branch first")
        val original = reversalFx.postOriginal(tenant, debit = "500.00")
        limit(
            tenant.organisationId,
            tenant.businessDate,
            tenant.checker,
            AuthoritySubjectType.USER,
            REVERSE,
            "100.00",
        )
        val otherBranch = schema.insertBranch(tenant.organisationId, "AL-REV-B2")

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                reverse(
                    tenant.copy(branchId = otherBranch),
                    original.journalEntryId,
                    "Undo a mis-posting",
                )
            }

        assertEquals(PostingErrorCodes.REVERSAL_BRANCH_MISMATCH, refusal.code)
        assertEquals(0, deniedRows(tenant.organisationId, REVERSE_ACTION).size)
    }

    /**
     * A USD debit of [foreign] declared at [rate] (functional [functional]) against a KES credit,
     * submitted by the maker and ready for a checker.
     */
    private fun foreignDraft(
        tenant: ManualJournalFixture.Tenant,
        foreign: String,
        rate: String,
        functional: String,
    ): UUID {
        val usd = manualFx.manualAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val draft =
            manualFx.createLines(
                tenant,
                ManualJournalFixture.MAKER,
                listOf(
                    ManualJournalLine(
                        1,
                        usd,
                        PostingSide.DEBIT,
                        BigDecimal(foreign),
                        "USD",
                        null,
                        functionalPerUnitRate = BigDecimal(rate),
                        functionalAmount = BigDecimal(functional),
                    ),
                    ManualJournalLine(
                        2,
                        tenant.cashAccountId,
                        PostingSide.CREDIT,
                        BigDecimal(functional),
                        "KES",
                        null,
                    ),
                ),
            )
        manualFx.submit(tenant, ManualJournalFixture.MAKER, draft.id)
        return draft.id
    }

    /** The next journal number of [tenant], or null before its first posting. */
    private fun journalCounter(tenant: ManualJournalFixture.Tenant): Long? =
        dsl
            .select(REFERENCE_SEQUENCE.NEXT_VALUE)
            .from(REFERENCE_SEQUENCE)
            .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("JOURNAL"))
            .fetchOne(REFERENCE_SEQUENCE.NEXT_VALUE)

    /** A posted draft's submission, as the maker of [tenant] makes it, ready for a checker. */
    private fun submittedDraft(
        tenant: ManualJournalFixture.Tenant,
        debit: String,
    ): UUID {
        val draft = manualFx.create(tenant, ManualJournalFixture.MAKER, debit)
        manualFx.submit(tenant, ManualJournalFixture.MAKER, draft.id)
        return draft.id
    }

    private fun approve(
        tenant: ManualJournalFixture.Tenant,
        approver: UUID,
        journalId: UUID,
    ): ManualJournalApproval =
        manualFx.inContext(tenant, approver) {
            manual.approve(
                ManualJournalTransitionCommand(manualFx.context(tenant, approver), journalId),
            )
        }

    private fun reverse(
        tenant: JournalReversalFixture.Tenant,
        journalEntryId: UUID,
        reason: String,
        actor: UUID = tenant.checker,
    ) {
        reversalFx.inContext(tenant, actor) {
            postings.execute("A reversal under an authority limit") {
                reversals.reverse(reversalFx.command(tenant, journalEntryId, reason = reason))
            }
        }
    }

    /** A fresh person holding [codes] at tenant scope, and [also] as a second role of theirs. */
    private fun approverWith(
        tenant: ManualJournalFixture.Tenant,
        codes: List<String>,
        also: UUID? = null,
    ): UUID {
        val user = also ?: rows.newUser()
        tenants.grantTenantPermissionsWithViews(tenant.organisationId, user, *codes.toTypedArray())
        return user
    }

    /** An approved limit of a manual-journal tenant, in force from its business date. */
    private fun limit(
        tenant: ManualJournalFixture.Tenant,
        subject: UUID,
        type: AuthoritySubjectType,
        operationClass: AuthorityOperationClass,
        amount: String,
    ): UUID =
        limit(tenant.organisationId, tenant.businessDate, subject, type, operationClass, amount)

    /** An approved limit in force from the tenant's business date, for [subject]. */
    private fun limit(
        organisationId: UUID,
        businessDate: LocalDate,
        subject: UUID,
        type: AuthoritySubjectType,
        operationClass: AuthorityOperationClass,
        amount: String,
    ): UUID =
        rows.approved(
            LimitRow(
                organisation = organisationId,
                subject = subject,
                operationClass = operationClass,
                amount = amount,
                from = businessDate,
                proposedBy = rows.newUser(),
                decidedBy = rows.newUser(),
                subjectType = type,
            ),
        )

    private fun roleOf(
        tenant: ManualJournalFixture.Tenant,
        user: UUID,
    ): UUID = rolesOf(tenant, user).single()

    private fun rolesOf(
        tenant: ManualJournalFixture.Tenant,
        user: UUID,
    ): List<UUID> =
        dsl
            .select(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .from(USER_ROLE_ASSIGNMENT)
            .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(tenant.organisationId))
            .and(USER_ROLE_ASSIGNMENT.USER_ID.eq(user))
            .and(USER_ROLE_ASSIGNMENT.STATUS.eq("ACTIVE"))
            .fetch(USER_ROLE_ASSIGNMENT.ROLE_ID)
            .filterNotNull()

    private fun branchRoleOf(
        tenant: ManualJournalFixture.Tenant,
        branchId: UUID,
    ): UUID =
        requireNotNull(
            dsl
                .select(USER_ROLE_ASSIGNMENT.ROLE_ID)
                .from(USER_ROLE_ASSIGNMENT)
                .where(USER_ROLE_ASSIGNMENT.ORGANISATION_ID.eq(tenant.organisationId))
                .and(USER_ROLE_ASSIGNMENT.SCOPE_TYPE.eq("BRANCH"))
                .and(USER_ROLE_ASSIGNMENT.BRANCH_ID.eq(branchId))
                .fetchOne(USER_ROLE_ASSIGNMENT.ROLE_ID),
        ) { "the branch-scoped role of $branchId is missing" }

    private fun statusOf(journalId: UUID): ManualJournalStatus =
        requireNotNull(
            dsl
                .select(MANUAL_JOURNAL.STATUS)
                .from(MANUAL_JOURNAL)
                .where(MANUAL_JOURNAL.ID.eq(journalId))
                .fetchOne(MANUAL_JOURNAL.STATUS),
        ).let { ManualJournalStatus.valueOf(it) }

    private fun deniedRows(
        organisationId: UUID,
        action: String,
    ): List<DeniedRow> =
        dsl
            .select(
                AUDIT_EVENT.ENTITY_ID,
                AUDIT_EVENT.BRANCH_ID,
                AUDIT_EVENT.METADATA_JSONB,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .orderBy(AUDIT_EVENT.ID)
            .fetch { record ->
                DeniedRow(
                    resourceId = record.value1(),
                    branchId = record.value2(),
                    metadata =
                        mapper.readValue(
                            record.value3()!!.data(),
                            object : TypeReference<Map<String, Any?>>() {},
                        ),
                )
            }

    private data class DeniedRow(
        val resourceId: UUID?,
        val branchId: UUID?,
        val metadata: Map<String, Any?>,
    )

    private fun postingRequests(tenant: JournalReversalFixture.Tenant): Int =
        dsl.fetchCount(POSTING_REQUEST, POSTING_REQUEST.ORGANISATION_ID.eq(tenant.organisationId))

    private companion object {
        val APPROVE = AuthorityOperationClass.JOURNAL_APPROVE
        val REVERSE = AuthorityOperationClass.JOURNAL_REVERSE
        const val APPROVE_ACTION = "journal.approve"
        const val REVERSE_ACTION = "journal.reverse"
        val APPROVER_CODES: List<String> = listOf(AccountingPermissions.JOURNAL_APPROVE)
    }
}
