package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_CALENDAR_CLOSURE
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.BusinessCalendar
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.LifecycleErrorCodes
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.domain.BusinessCalendarAuditActions
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.domain.ClosureStatus
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The tenant and branch closures over the real stores (#507, ADR 0060 Q8; plan decisions B, H,
 * K, L and M).
 *
 * Every test makes its own tenant, moved to the market `NA` (Namibia) with business date 1
 * December 2099. No other test class holds a holiday for `NA`, and no test here creates one, so the
 * market's holidays never reach these tenants. Closure dates are in December 2099 and each test
 * uses its own dates within its own tenant.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BusinessCalendarClosureServiceIntegrationTests(
    private val dsl: DSLContext,
    private val service: BusinessCalendarClosureService,
    private val calendar: BusinessCalendar,
    private val database: IsolatedPostgresDatabase,
    private val organisations: OrganisationProvisioningService,
) {
    private val fixture by lazy { TenantAdminOrganisationFixture(organisations, dsl) }

    @Test
    fun `a maker proposes, a checker approves, and the calendar closes the day`() {
        val scene = scene()
        val date = LocalDate.of(2099, 12, 24)
        val proposed = propose(scene.caller(scene.maker), date)
        assertEquals(ClosureStatus.PENDING, proposed.status)
        val approved = approve(scene.caller(scene.checker), proposed.id)
        assertEquals(ClosureStatus.APPROVED, approved.status)
        assertEquals(scene.checker, approved.decidedBy)
        assertFalse(calendar.isBusinessDay(scene.organisation, null, date))

        assertEquals(
            listOf(
                ChangeRow("closure_date", "ADD", null, "\"24-12-2099\""),
                ChangeRow("status", "ADD", null, "\"PENDING\""),
                ChangeRow(
                    "status",
                    "MODIFY",
                    "\"PENDING\"",
                    "\"APPROVED\"",
                    approvedBy = scene.checker,
                ),
            ),
            changeRows(proposed.id),
        )
        assertEquals(
            listOf(
                BusinessCalendarAuditActions.CLOSURE_PROPOSE to
                    "{\"scope\": \"TENANT\", \"status\": \"PENDING\", " +
                    "\"reasonLength\": ${PROPOSAL_REASON.length}}",
                BusinessCalendarAuditActions.CLOSURE_APPROVE to
                    "{\"scope\": \"TENANT\", \"status\": \"APPROVED\"}",
            ),
            auditRows(proposed.id).map { it.action to it.metadata },
        )
        assertTrue(auditRows(proposed.id).all { it.severity == "MEDIUM" })
        assertTrue(auditRows(proposed.id).all { it.before == null && it.after == null })
    }

    @Test
    fun `the proposer cannot approve, reject or cancel their own closure`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        val pending = propose(maker, LocalDate.of(2099, 12, 10))
        val approved = propose(maker, LocalDate.of(2099, 12, 11))
        approve(scene.caller(scene.checker), approved.id)

        assertSelfDecision(BusinessCalendarAuditActions.CLOSURE_APPROVE, pending.id) {
            approve(maker, pending.id)
        }
        assertSelfDecision(BusinessCalendarAuditActions.CLOSURE_REJECT, pending.id) {
            reject(maker, pending.id, "Refused by the proposer")
        }
        assertSelfDecision(BusinessCalendarAuditActions.CLOSURE_CANCEL, approved.id) {
            cancel(maker, approved.id, "Cancelled by the proposer")
        }
        assertEquals(
            ClosureStatus.PENDING,
            withRequestContext { service.get(pending.id, maker) }.status,
        )
        assertEquals(
            ClosureStatus.APPROVED,
            withRequestContext { service.get(approved.id, maker) }.status,
        )
    }

    @Test
    fun `only the proposer withdraws`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 12))
        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                withdraw(scene.caller(scene.checker), pending.id)
            }
        assertEquals(BusinessCalendarErrors.CLOSURE_NOT_PROPOSER, refusal.code)
        assertEquals(1, deniedRows(pending.id, BusinessCalendarAuditActions.CLOSURE_WITHDRAW).size)

        val withdrawn = withdraw(scene.caller(scene.maker), pending.id)
        assertEquals(ClosureStatus.WITHDRAWN, withdrawn.status)
        // A withdrawn proposal no longer holds its scope and date: the same day can be proposed.
        val again = propose(scene.caller(scene.checker), LocalDate.of(2099, 12, 12))
        assertEquals(ClosureStatus.PENDING, again.status)
    }

    @Test
    fun `a rejection and a cancellation need a reason, kept on the row and out of the logs`() {
        val scene = scene()
        val checker = scene.caller(scene.checker)
        val pending = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 13))
        assertRefused(BusinessCalendarErrors.REASON_REQUIRED) { reject(checker, pending.id, " ") }
        assertRefused(BusinessCalendarErrors.REASON_TOO_LONG) {
            reject(checker, pending.id, "\uD83D\uDE00".repeat(501))
        }
        val rejected = reject(checker, pending.id, REJECTION_REASON)
        assertEquals(ClosureStatus.REJECTED, rejected.status)
        assertEquals(REJECTION_REASON, rejected.decisionReason)

        val approved = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 14))
        approve(checker, approved.id)
        assertRefused(BusinessCalendarErrors.REASON_REQUIRED) { cancel(checker, approved.id, null) }
        val cancelled = cancel(checker, approved.id, CANCELLATION_REASON)
        assertEquals(ClosureStatus.CANCELLED, cancelled.status)
        assertEquals(CANCELLATION_REASON, cancelled.cancellationReason)

        val audit = auditRows(pending.id) + auditRows(approved.id)
        assertEquals(
            "{\"scope\": \"TENANT\", \"status\": \"REJECTED\", " +
                "\"reasonLength\": ${REJECTION_REASON.length}}",
            audit.single { it.action == BusinessCalendarAuditActions.CLOSURE_REJECT }.metadata,
        )
        val recorded =
            audit.map { it.toString() } + changeRows(pending.id).map { it.toString() } +
                changeRows(approved.id).map { it.toString() }
        assertFalse(
            recorded.any { it.contains(REJECTION_REASON) || it.contains(CANCELLATION_REASON) },
        )
    }

    @Test
    fun `an approval after the business date reached the closure is refused`() {
        val scene = scene()
        val early = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 3))
        setBusinessDate(scene.organisation, LocalDate.of(2099, 12, 3))
        assertRefused(BusinessCalendarErrors.CLOSURE_DATE_NOT_FUTURE) {
            approve(scene.caller(scene.checker), early.id)
        }
        assertEquals(
            ClosureStatus.PENDING,
            withRequestContext { service.get(early.id, scene.caller(scene.maker)) }.status,
        )

        val later = scene()
        val approved = propose(later.caller(later.maker), LocalDate.of(2099, 12, 5))
        approve(later.caller(later.checker), approved.id)
        setBusinessDate(later.organisation, LocalDate.of(2099, 12, 5))
        assertRefused(BusinessCalendarErrors.CLOSURE_DATE_NOT_FUTURE) {
            cancel(later.caller(later.checker), approved.id, "Too late to cancel")
        }
        assertFalse(calendar.isBusinessDay(later.organisation, null, LocalDate.of(2099, 12, 5)))
    }

    @Test
    fun `a second pending closure for the scope and date is a conflict, another scope is not`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        propose(maker, LocalDate.of(2099, 12, 10))
        assertRefused(BusinessCalendarErrors.CLOSURE_PENDING_EXISTS) {
            propose(scene.caller(scene.checker), LocalDate.of(2099, 12, 10))
        }
        val branch = propose(maker, LocalDate.of(2099, 12, 10), scene.branchA)
        assertEquals(scene.branchA, branch.branchId)
        assertRefused(BusinessCalendarErrors.CLOSURE_PENDING_EXISTS) {
            propose(maker, LocalDate.of(2099, 12, 10), scene.branchA)
        }
    }

    @Test
    fun `a closure already approved for the scope and date refuses a new proposal`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        val approved = propose(maker, LocalDate.of(2099, 12, 11))
        approve(scene.caller(scene.checker), approved.id)
        assertRefused(BusinessCalendarErrors.CLOSURE_ALREADY_APPROVED) {
            propose(maker, LocalDate.of(2099, 12, 11))
        }
        // The tenant-wide approval is another scope: a branch may still propose the same day.
        assertEquals(
            scene.branchA,
            propose(maker, LocalDate.of(2099, 12, 11), scene.branchA).branchId,
        )
    }

    @Test
    fun `a branch-scoped proposer proposes for its branch but not tenant-wide`() {
        val scene = scene()
        val branchMaker = seedUser("closure-branch-maker")
        fixture.grantBranchPermissionsWithViews(
            scene.organisation,
            scene.branchA,
            branchMaker,
            BusinessCalendarPermissions.PROPOSE,
        )
        val caller = TenantCaller(branchMaker, scene.organisation)
        assertEquals(
            scene.branchA,
            propose(caller, LocalDate.of(2099, 12, 12), scene.branchA).branchId,
        )
        assertNamed403(BusinessCalendarPermissions.PROPOSE) {
            propose(caller, LocalDate.of(2099, 12, 13), scene.branchB)
        }
        assertNamed403(BusinessCalendarPermissions.PROPOSE) {
            propose(caller, LocalDate.of(2099, 12, 13), null)
        }
    }

    @Test
    fun `a decision on an unknown or invisible closure is the same 403 for a branch holder`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        val tenantWide = propose(maker, LocalDate.of(2099, 12, 14))
        val inB = propose(maker, LocalDate.of(2099, 12, 15), scene.branchB)
        val branchApprover = seedUser("closure-branch-approver")
        fixture.grantBranchPermissionsWithViews(
            scene.organisation,
            scene.branchA,
            branchApprover,
            BusinessCalendarPermissions.APPROVE,
        )
        val caller = TenantCaller(branchApprover, scene.organisation)
        val refusals =
            listOf(uuidV7(), tenantWide.id, inB.id).map { id ->
                assertFailsWith<ForbiddenOperationException> { approve(caller, id) }
            }
        assertEquals(1, refusals.map { it.code to it.safeDetail }.distinct().size)
        assertFailsWith<ResourceNotFoundException> {
            approve(scene.caller(scene.checker), uuidV7())
        }
        assertEquals(
            ClosureStatus.PENDING,
            withRequestContext { service.get(inB.id, maker) }.status,
        )
    }

    @Test
    fun `a branch viewer lists its branch's closures and every tenant-wide closure`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        val tenantWide = propose(maker, LocalDate.of(2099, 12, 16))
        val inA = propose(maker, LocalDate.of(2099, 12, 17), scene.branchA)
        val inB = propose(maker, LocalDate.of(2099, 12, 18), scene.branchB)
        val viewer = seedUser("closure-branch-viewer")
        fixture.grantBranchPermissionsWithViews(
            scene.organisation,
            scene.branchA,
            viewer,
            BusinessCalendarPermissions.VIEW,
        )
        val caller = TenantCaller(viewer, scene.organisation)
        val page =
            withRequestContext {
                service.list(
                    ClosureFilter(organisationId = scene.organisation),
                    caller,
                )
            }
        assertEquals(2L, page.totalItems)
        assertEquals(setOf(tenantWide.id, inA.id), page.items.map { it.id }.toSet())
        assertEquals(inA.id, withRequestContext { service.get(inA.id, caller) }.id)
        assertEquals(tenantWide.id, withRequestContext { service.get(tenantWide.id, caller) }.id)
        // A target-aware read refusal stays unnamed (ADR 0030): the holder of the view is told
        // nothing about a branch it cannot see, not even that it is missing a permission.
        val hidden =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { service.get(inB.id, caller) }
            }
        assertFalse(hidden is MissingPermissionException)
    }

    @Test
    fun `a caller without the view is refused by name`() {
        val scene = scene()
        val proposerOnly = seedUser("closure-proposer-only")
        fixture.grantTenantPermissionsExactly(
            scene.organisation,
            proposerOnly,
            BusinessCalendarPermissions.PROPOSE,
        )
        val caller = TenantCaller(proposerOnly, scene.organisation)
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            propose(caller, LocalDate.of(2099, 12, 19))
        }
        val closure = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 20))
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            withRequestContext { service.list(ClosureFilter(scene.organisation), caller) }
        }
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            withRequestContext { service.get(closure.id, caller) }
        }
    }

    @Test
    fun `a decision refused by name before any lookup, the mutation first then its view`() {
        val scene = scene()
        val nobody = seedUser("closure-nobody")
        assertNamed403(BusinessCalendarPermissions.APPROVE) {
            approve(TenantCaller(nobody, scene.organisation), uuidV7())
        }
        val approverOnly = seedUser("closure-approver-only")
        fixture.grantTenantPermissionsExactly(
            scene.organisation,
            approverOnly,
            BusinessCalendarPermissions.APPROVE,
        )
        val pending = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 21))
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            approve(TenantCaller(approverOnly, scene.organisation), pending.id)
        }
        assertEquals(
            ClosureStatus.PENDING,
            withRequestContext { service.get(pending.id, scene.caller(scene.maker)) }.status,
        )
    }

    @Test
    fun `a closure for an unknown or another tenant's branch is not found and writes nothing`() {
        val scene = scene()
        val other = scene()
        val maker = scene.caller(scene.maker)
        val date = LocalDate.of(2099, 12, 22)
        listOf(uuidV7(), other.branchA).forEach { branch ->
            assertFailsWith<ResourceNotFoundException> { propose(maker, date, branch) }
        }
        assertEquals(0, closureRowCount(scene.organisation))
        assertEquals(0, proposeAuditCount(scene.organisation))
        assertEquals(
            0,
            dsl.fetchCount(
                CONFIGURATION_CHANGE,
                CONFIGURATION_CHANGE.ORGANISATION_ID
                    .eq(scene.organisation)
                    .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq(CLOSURE_TABLE)),
            ),
        )
    }

    @Test
    fun `a pending closure cannot be cancelled and a rejected one cannot be approved`() {
        val scene = scene()
        val checker = scene.caller(scene.checker)
        val pending = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 23))
        assertRefused(BusinessCalendarErrors.CLOSURE_NOT_APPROVED) {
            cancel(checker, pending.id, CANCELLATION_REASON)
        }
        assertEquals(ClosureStatus.REJECTED, reject(checker, pending.id, REJECTION_REASON).status)
        assertRefused(BusinessCalendarErrors.CLOSURE_NOT_PENDING) { approve(checker, pending.id) }
    }

    @Test
    fun `a rejection and a withdrawal still succeed once the business date reached the closure`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)
        val rejectable = propose(maker, LocalDate.of(2099, 12, 24))
        val withdrawable = propose(maker, LocalDate.of(2099, 12, 25))
        setBusinessDate(scene.organisation, LocalDate.of(2099, 12, 26))
        assertEquals(
            ClosureStatus.REJECTED,
            reject(scene.caller(scene.checker), rejectable.id, REJECTION_REASON).status,
        )
        assertEquals(ClosureStatus.WITHDRAWN, withdraw(maker, withdrawable.id).status)
    }

    @Test
    fun `a closure dated outside years 1 to 9999 is refused before any write`() {
        val scene = scene()
        val maker = scene.caller(scene.maker)

        assertRefused(BusinessCalendarErrors.DATE_OUT_OF_RANGE) {
            propose(maker, LocalDate.of(10000, 12, 2))
        }
        assertEquals(0, closureRowCount(scene.organisation))
        assertEquals(0, proposeAuditCount(scene.organisation))
    }

    @Test
    fun `the platform organisation refuses every proposal and decision`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 27))
        val refused = LifecycleErrorCodes.PLATFORM_ORGANISATION_PROTECTED
        assertRefused(refused) {
            propose(TenantCaller(scene.maker, PlatformOrganisation.ID), LocalDate.of(2099, 12, 28))
        }
        assertRefused(refused) {
            approve(TenantCaller(scene.checker, PlatformOrganisation.ID), pending.id)
        }
    }

    @Test
    fun `a branch closure's change rows carry its branch and its tenant`() {
        val scene = scene()
        val closure = propose(scene.caller(scene.maker), LocalDate.of(2099, 12, 29), scene.branchA)
        val rows =
            dsl
                .select(
                    CONFIGURATION_CHANGE.COLUMN_AFFECTED,
                    CONFIGURATION_CHANGE.CHANGE_KIND,
                    CONFIGURATION_CHANGE.BRANCH_ID,
                    CONFIGURATION_CHANGE.ORGANISATION_ID,
                ).from(CONFIGURATION_CHANGE)
                .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(closure.id))
                .orderBy(CONFIGURATION_CHANGE.ID)
                .fetch()
        val first = rows.first()
        assertEquals("branch_id", first.value1())
        assertEquals("ADD", first.value2())
        assertEquals(scene.branchA, first.value3())
        assertEquals(scene.organisation, first.value4())
        assertTrue(rows.all { it.value3() == scene.branchA && it.value4() == scene.organisation })
    }

    /** A fresh tenant with two branches, and a maker and a checker holding both codes. */
    private fun scene(): Scene {
        val admin = fixture.createPlatformOperator("closure-admin")
        val organisation =
            withRequestContext { fixture.createActiveOrganisation("closure", admin) }
        database.ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, "NA")
            .where(ORGANISATION.ID.eq(organisation))
            .execute()
        setBusinessDate(organisation, LocalDate.of(2099, 12, 1))
        val maker = seedUser("closure-maker")
        val checker = seedUser("closure-checker")
        val codes =
            arrayOf(BusinessCalendarPermissions.PROPOSE, BusinessCalendarPermissions.APPROVE)
        fixture.grantTenantPermissionsWithViews(organisation, maker, *codes)
        fixture.grantTenantPermissionsWithViews(organisation, checker, *codes)
        return Scene(
            organisation = organisation,
            branchA = secondBranch(organisation),
            branchB = secondBranch(organisation),
            maker = maker,
            checker = checker,
        )
    }

    private fun propose(
        caller: TenantCaller,
        date: LocalDate,
        branch: UUID? = null,
    ): BusinessCalendarClosure =
        withRequestContext {
            service.propose(ProposeClosureCommand(caller, branch, date, PROPOSAL_REASON))
        }

    private fun approve(
        caller: TenantCaller,
        closureId: UUID,
    ): BusinessCalendarClosure =
        withRequestContext { service.approve(ClosureDecisionCommand(caller, closureId)) }

    private fun reject(
        caller: TenantCaller,
        closureId: UUID,
        reason: String?,
    ): BusinessCalendarClosure =
        withRequestContext { service.reject(ClosureDecisionCommand(caller, closureId, reason)) }

    private fun withdraw(
        caller: TenantCaller,
        closureId: UUID,
    ): BusinessCalendarClosure =
        withRequestContext { service.withdraw(ClosureDecisionCommand(caller, closureId)) }

    private fun cancel(
        caller: TenantCaller,
        closureId: UUID,
        reason: String?,
    ): BusinessCalendarClosure =
        withRequestContext { service.cancel(ClosureDecisionCommand(caller, closureId, reason)) }

    /** The refused act is a `DENIED` self-decision: the code, and one audited row each. */
    private fun assertSelfDecision(
        action: String,
        closureId: UUID,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<ForbiddenOperationException> { act() }
        assertEquals(BusinessCalendarErrors.CLOSURE_SELF_DECISION, refusal.code)
        val denied = deniedRows(closureId, action)
        assertEquals(1, denied.size)
        assertEquals(BusinessCalendarErrors.CLOSURE_SELF_DECISION, denied.single().reason)
        assertEquals("HIGH", denied.single().severity)
    }

    private fun assertRefused(
        code: String,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<ApplicationException> { act() }
        assertEquals(code, refusal.code)
    }

    private fun assertNamed403(
        permissionCode: String,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<MissingPermissionException> { act() }
        assertEquals(permissionCode, refusal.permissionCode)
        assertEquals("Missing permission: $permissionCode.", refusal.message)
    }

    private fun setBusinessDate(
        organisation: UUID,
        date: LocalDate,
    ) {
        database.ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()
    }

    /** A platform user holding no role: the subject of a grant in the tenant. */
    private fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@calendar.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** A second ACTIVE branch of [organisation], beside the head office the provisioning made. */
    private fun secondBranch(organisation: UUID): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(BRANCH)
            .set(BRANCH.ID, id)
            .set(BRANCH.ORGANISATION_ID, organisation)
            .set(BRANCH.BRANCH_CODE, "B-$id")
            .set(BRANCH.BRANCH_NAME, "Closure branch")
            .set(BRANCH.BRANCH_TYPE, "BRANCH")
            .set(BRANCH.STATUS, "ACTIVE")
            .set(BRANCH.TIMEZONE, "Africa/Nairobi")
            .set(BRANCH.CREATED_AT, now)
            .set(BRANCH.UPDATED_AT, now)
            .execute()
        return id
    }

    private fun changeRows(entityId: UUID): List<ChangeRow> =
        dsl
            .select(
                CONFIGURATION_CHANGE.COLUMN_AFFECTED,
                CONFIGURATION_CHANGE.CHANGE_KIND,
                CONFIGURATION_CHANGE.OLD_VALUE,
                CONFIGURATION_CHANGE.NEW_VALUE,
                CONFIGURATION_CHANGE.APPROVED_BY,
            ).from(CONFIGURATION_CHANGE)
            .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(entityId))
            .orderBy(CONFIGURATION_CHANGE.ID)
            .fetch { row ->
                ChangeRow(
                    column = requireNotNull(row.value1()),
                    kind = requireNotNull(row.value2()),
                    oldValue = row.value3()?.data(),
                    newValue = row.value4()?.data(),
                    approvedBy = row.value5(),
                )
            }

    private fun auditRows(resourceId: UUID): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.BEFORE_JSONB,
                AUDIT_EVENT.AFTER_JSONB,
                AUDIT_EVENT.OUTCOME,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ENTITY_ID.eq(resourceId))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch { row ->
                AuditRow(
                    action = requireNotNull(row.value1()),
                    severity = requireNotNull(row.value2()),
                    metadata = row.value3()?.data(),
                    reason = row.value4(),
                    before = row.value5()?.data(),
                    after = row.value6()?.data(),
                    outcome = requireNotNull(row.value7()),
                )
            }

    private fun deniedRows(
        resourceId: UUID,
        action: String,
    ): List<AuditRow> =
        auditRows(resourceId).filter { row ->
            row.action == action && row.outcome == "DENIED"
        }

    private fun closureRowCount(organisation: UUID): Int =
        dsl.fetchCount(
            BUSINESS_CALENDAR_CLOSURE,
            BUSINESS_CALENDAR_CLOSURE.ORGANISATION_ID.eq(organisation),
        )

    private fun proposeAuditCount(organisation: UUID): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(organisation)
                .and(AUDIT_EVENT.ACTION.eq(BusinessCalendarAuditActions.CLOSURE_PROPOSE)),
        )

    private data class Scene(
        val organisation: UUID,
        val branchA: UUID,
        val branchB: UUID,
        val maker: UUID,
        val checker: UUID,
    ) {
        fun caller(actor: UUID): TenantCaller = TenantCaller(actor, organisation)
    }

    private data class ChangeRow(
        val column: String,
        val kind: String,
        val oldValue: String?,
        val newValue: String?,
        val approvedBy: UUID? = null,
    )

    private data class AuditRow(
        val action: String,
        val outcome: String,
        val severity: String,
        val metadata: String?,
        val reason: String?,
        val before: String?,
        val after: String?,
    )

    private companion object {
        const val PROPOSAL_REASON = "Proposed for the closure test, not for any log"
        const val REJECTION_REASON = "Rejected for the closure test, not for any log"
        const val CANCELLATION_REASON = "Cancelled for the closure test, not for any log"
        const val CLOSURE_TABLE = "business_calendar_closure"
    }
}
