package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.domain.AuthorityLimitAuditActions
import com.finaxis.platform.iam.domain.AuthorityLimitPermissions
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ROLE_ASSIGNMENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.Record6
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The approval, rejection and supersession of authority limits over the real stores (#508,
 * Task 7; ADR 0060 K, L, W5 and O).
 *
 * Every test makes its own tenant (functional currency `KES`, business date 1 December 2094), so
 * no assertion can see another test's rows. Labels carry the reserved prefix `AL-SVC`, and every
 * username and role code carries the full UUIDv7.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AuthorityLimitDecisionIntegrationTests(
    private val dsl: DSLContext,
    private val service: AuthorityLimitService,
    private val limits: AuthorityLimits,
    private val database: IsolatedPostgresDatabase,
    private val organisations: OrganisationProvisioningService,
    private val transactions: TransactionTemplate,
) {
    private val fixture by lazy { TenantAdminOrganisationFixture(organisations, dsl) }
    private val rows by lazy { AuthorityLimitRows(dsl) }

    @Test
    fun `a checker approves and the limit applies from its start`() {
        val scene = scene()
        val holder = holderOf(scene, scene.role)
        val pending = propose(scene.caller(scene.maker), roleLimit(scene.role, amount = "100"))

        val approved = approve(scene.caller(scene.checker), pending.id)

        assertEquals(AuthorityLimitStatus.APPROVED, approved.status)
        assertEquals(scene.checker, approved.decidedBy)
        assertEquals(
            ChangeRow("status", "MODIFY", "\"PENDING\"", "\"APPROVED\"", scene.checker),
            changeRows(pending.id).last(),
        )
        assertEquals(AuthorityLimitOutcome.NONE_CONFIGURED, check(holder, scene.organisation, "1"))
        setBusinessDate(scene.organisation, D10)
        assertEquals(AuthorityLimitOutcome.WITHIN, check(holder, scene.organisation, "100"))
        assertEquals(AuthorityLimitOutcome.OVER, check(holder, scene.organisation, "100.000001"))
    }

    @Test
    fun `approving a successor supersedes the limit in force the day before it starts`() {
        val scene = scene()
        val holder = holderOf(scene, scene.role)
        val first = approveLimit(scene, amount = "100", from = D10)

        val successor =
            approve(
                scene.caller(scene.checker),
                propose(scene.caller(scene.maker), roleLimit(scene.role, "500", D11)).id,
            )

        val superseded = limitOf(scene, first.id)
        assertEquals(AuthorityLimitStatus.SUPERSEDED, superseded.status)
        assertEquals(D10, superseded.effectiveTo)
        assertEquals(
            listOf(
                ChangeRow("effective_to", "MODIFY", "null", "\"10-12-2094\"", scene.checker),
                ChangeRow("status", "MODIFY", "\"APPROVED\"", "\"SUPERSEDED\"", scene.checker),
            ),
            changeRows(first.id).takeLast(2),
        )
        val audit = auditRows(scene.organisation, successor.id)
        val approval = audit.single { it.action == AuthorityLimitAuditActions.APPROVE }
        assertTrue(approval.metadata.orEmpty().contains(first.id.toString()))
        setBusinessDate(scene.organisation, D10)
        assertEquals(AuthorityLimitOutcome.WITHIN, check(holder, scene.organisation, "100"))
        assertEquals(AuthorityLimitOutcome.OVER, check(holder, scene.organisation, "101"))
        setBusinessDate(scene.organisation, D11)
        assertEquals(AuthorityLimitOutcome.WITHIN, check(holder, scene.organisation, "500"))
        assertEquals(AuthorityLimitOutcome.OVER, check(holder, scene.organisation, "501"))
    }

    @Test
    fun `a successor starting on or before its predecessor's start is refused at approval`() {
        val scene = scene()
        val first = approveLimit(scene, amount = "100", from = D10)
        // A pending row the proposal path would refuse: the approval must refuse it too.
        val rogue =
            rows.pending(
                LimitRow(
                    organisation = scene.organisation,
                    subject = scene.role,
                    operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                    amount = "50",
                    from = D10,
                    proposedBy = scene.maker,
                ),
            )

        assertRefused(AuthorityLimitErrors.STARTS_BEFORE_PREDECESSOR) {
            approve(scene.caller(scene.checker), rogue)
        }

        assertEquals(
            AuthorityLimitStatus.APPROVED,
            limitOf(scene, first.id).status,
        )
        assertEquals(
            AuthorityLimitStatus.PENDING,
            limitOf(scene, rogue).status,
        )
    }

    @Test
    fun `a successor after a bounded predecessor that ended earlier supersedes nothing`() {
        val scene = scene()
        val first = approveLimit(scene, amount = "100", from = D10, to = D10)
        val before = changeRows(first.id)

        val successor =
            approve(
                scene.caller(scene.checker),
                propose(scene.caller(scene.maker), roleLimit(scene.role, "500", D11)).id,
            )

        val after = limitOf(scene, first.id)
        assertEquals(AuthorityLimitStatus.APPROVED, after.status)
        assertEquals(D10, after.effectiveTo)
        assertEquals(before, changeRows(first.id))
        val approval =
            auditRows(scene.organisation, successor.id).single {
                it.action == AuthorityLimitAuditActions.APPROVE
            }
        assertFalse(approval.metadata.orEmpty().contains(first.id.toString()))
    }

    @Test
    fun `an approver who is the subject of a user limit needs user assign_self`() {
        val scene = scene()
        val approver = seedUser("AL-SVC-self-approver")
        fixture.grantTenantPermissionsWithViews(
            scene.organisation,
            approver,
            AuthorityLimitPermissions.APPROVE,
        )
        val limit =
            propose(
                scene.caller(scene.maker),
                roleLimit(scene.role).copy(
                    subjectType = AuthoritySubjectType.USER,
                    roleId = null,
                    userId = approver,
                ),
            )

        val refusal =
            assertFailsWith<MissingPermissionException> {
                approve(TenantCaller(approver, scene.organisation), limit.id)
            }

        assertEquals(SELF_ASSIGN, refusal.permissionCode)
        assertEquals(
            AuthorityLimitErrors.SELF_RULE,
            deniedRows(scene.organisation, AuthorityLimitAuditActions.APPROVE).single().reason,
        )
        assertEquals(AuthorityLimitStatus.PENDING, limitOf(scene, limit.id).status)
    }

    @Test
    fun `the proposer cannot approve or reject, and each refusal is audited DENIED`() {
        val scene = scene()
        val limit = propose(scene.caller(scene.maker), roleLimit(scene.role))

        val onApprove =
            assertFailsWith<ForbiddenOperationException> {
                approve(scene.caller(scene.maker), limit.id)
            }
        val onReject =
            assertFailsWith<ForbiddenOperationException> {
                reject(scene.caller(scene.maker), limit.id, "a reason")
            }

        assertEquals(AuthorityLimitErrors.SELF_DECISION, onApprove.code)
        assertEquals(AuthorityLimitErrors.SELF_DECISION, onReject.code)
        assertEquals(
            AuthorityLimitErrors.SELF_DECISION,
            deniedRows(scene.organisation, AuthorityLimitAuditActions.APPROVE).single().reason,
        )
        assertEquals(
            AuthorityLimitErrors.SELF_DECISION,
            deniedRows(scene.organisation, AuthorityLimitAuditActions.REJECT).single().reason,
        )
        assertEquals(
            AuthorityLimitStatus.PENDING,
            limitOf(scene, limit.id).status,
        )
    }

    @Test
    fun `approving a limit on a role one holds needs user assign_self`() {
        val scene = scene()
        val approver = seedUser("AL-SVC-approver")
        fixture.grantTenantPermissionsWithViews(
            scene.organisation,
            approver,
            AuthorityLimitPermissions.APPROVE,
        )
        val held = newRole(scene.organisation)
        assignRoleTo(scene.organisation, approver, held)
        val limit = propose(scene.caller(scene.maker), roleLimit(held))

        val refusal =
            assertFailsWith<MissingPermissionException> {
                approve(TenantCaller(approver, scene.organisation), limit.id)
            }

        assertEquals(SELF_ASSIGN, refusal.permissionCode)
        assertEquals(
            AuthorityLimitErrors.SELF_RULE,
            deniedRows(scene.organisation, AuthorityLimitAuditActions.APPROVE).single().reason,
        )
        assertEquals(
            AuthorityLimitStatus.PENDING,
            limitOf(scene, limit.id).status,
        )
        assignRoleTo(scene.organisation, scene.checker, held)
        assertEquals(
            AuthorityLimitStatus.APPROVED,
            approve(scene.caller(scene.checker), limit.id).status,
        )
    }

    @Test
    fun `a stale request whose start the business date has passed cannot be approved`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), roleLimit(scene.role, from = D10))
        setBusinessDate(scene.organisation, D11)

        assertRefused(AuthorityLimitErrors.EFFECTIVE_FROM_PAST) {
            approve(scene.caller(scene.checker), pending.id)
        }
        assertEquals(
            AuthorityLimitStatus.PENDING,
            limitOf(scene, pending.id).status,
        )
    }

    @Test
    fun `reject needs a reason of at most 500 characters`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), roleLimit(scene.role))
        val checker = scene.caller(scene.checker)

        assertRefused(AuthorityLimitErrors.REASON_REQUIRED) { reject(checker, pending.id, null) }
        assertRefused(AuthorityLimitErrors.REASON_REQUIRED) { reject(checker, pending.id, "  ") }
        assertRefused(AuthorityLimitErrors.REASON_TOO_LONG) {
            reject(checker, pending.id, EMOJI.repeat(501))
        }
        val rejected = reject(checker, pending.id, EMOJI.repeat(500))

        assertEquals(AuthorityLimitStatus.REJECTED, rejected.status)
        assertEquals(
            ChangeRow("status", "MODIFY", "\"PENDING\"", "\"REJECTED\""),
            changeRows(pending.id).last(),
        )
        val audit = auditRows(scene.organisation, pending.id)
        val rejection = audit.single { it.action == AuthorityLimitAuditActions.REJECT }
        assertTrue(rejection.metadata.orEmpty().contains("\"reasonLength\": 500"))
        assertFalse(rejection.metadata.orEmpty().contains(EMOJI))
        val again = propose(scene.caller(scene.maker), roleLimit(scene.role))
        assertEquals(AuthorityLimitStatus.PENDING, again.status)
    }

    @Test
    fun `a decided request cannot be decided again`() {
        val scene = scene()
        val pending = propose(scene.caller(scene.maker), roleLimit(scene.role))
        val checker = scene.caller(scene.checker)
        approve(checker, pending.id)

        assertRefused(AuthorityLimitErrors.NOT_PENDING) { approve(checker, pending.id) }
        assertRefused(AuthorityLimitErrors.NOT_PENDING) { reject(checker, pending.id, "late") }
    }

    @Test
    fun `an approval needs authority_limit approve, named before any lookup`() {
        val scene = scene()
        val reader = seedUser("AL-SVC-reader")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                approve(TenantCaller(reader, scene.organisation), uuidV7())
            }

        assertEquals(AuthorityLimitPermissions.APPROVE, refusal.permissionCode)
    }

    @Test
    fun `a rejection needs authority_limit approve, named before the reason and any lookup`() {
        val scene = scene()
        val reader = seedUser("AL-SVC-rejecter")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                reject(TenantCaller(reader, scene.organisation), uuidV7(), null)
            }

        assertEquals(AuthorityLimitPermissions.APPROVE, refusal.permissionCode)
    }

    @Test
    fun `deciding an unknown or another tenant's limit is not found`() {
        val scene = scene()
        val other = scene()
        val otherLimit = propose(other.caller(other.maker), roleLimit(other.role))

        assertFailsWith<ResourceNotFoundException> {
            approve(scene.caller(scene.checker), uuidV7())
        }
        assertFailsWith<ResourceNotFoundException> {
            approve(scene.caller(scene.checker), otherLimit.id)
        }
        assertFailsWith<ResourceNotFoundException> {
            reject(scene.caller(scene.checker), otherLimit.id, "a reason")
        }
    }

    /** The limit [id] as the tenant's checker reads it, whatever its status (404 if not theirs). */
    private fun limitOf(
        scene: Scene,
        id: UUID,
    ): AuthorityLimit = withRequestContext { service.get(scene.caller(scene.checker), id) }

    /** Proposes [command] as [caller], inside a request context, and returns the stored row. */
    private fun propose(
        caller: TenantCaller,
        command: ProposeAuthorityLimitCommand,
    ): AuthorityLimit =
        withRequestContext {
            service.propose(command.copy(caller = caller))
        }

    private fun approve(
        caller: TenantCaller,
        limitId: UUID,
    ): AuthorityLimit =
        withRequestContext {
            service.approve(AuthorityLimitDecisionCommand(caller, limitId))
        }

    private fun reject(
        caller: TenantCaller,
        limitId: UUID,
        reason: String?,
    ): AuthorityLimit =
        withRequestContext {
            service.reject(AuthorityLimitDecisionCommand(caller, limitId, reason))
        }

    /** Proposes and approves a role limit by the checker, as a real approval would. */
    private fun approveLimit(
        scene: Scene,
        amount: String,
        from: LocalDate,
        to: LocalDate? = null,
    ): AuthorityLimit =
        approve(
            scene.caller(scene.checker),
            propose(scene.caller(scene.maker), roleLimit(scene.role, amount, from, to)).id,
        )

    /** A role-subject proposal of the functional currency, valid unless a test says otherwise. */
    private fun roleLimit(
        role: UUID,
        amount: String = "250000.5",
        from: LocalDate = D10,
        to: LocalDate? = null,
    ): ProposeAuthorityLimitCommand =
        ProposeAuthorityLimitCommand(
            caller = placeholderCaller,
            subjectType = AuthoritySubjectType.ROLE,
            roleId = role,
            userId = null,
            operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
            currencyCode = "KES",
            maxAmount = BigDecimal(amount),
            effectiveFrom = from,
            effectiveTo = to,
        )

    private fun check(
        holder: UUID,
        organisation: UUID,
        amount: String,
    ): AuthorityLimitOutcome =
        checkNotNull(
            transactions.execute {
                limits.check(
                    AuthorityLimitQuery(
                        organisationId = organisation,
                        actorId = holder,
                        branchId = null,
                        operationClass = AuthorityOperationClass.JOURNAL_APPROVE,
                        amount = BigDecimal(amount),
                        currencyCode = "KES",
                    ),
                )
            },
        )

    /** A fresh user with an ACTIVE membership and one TENANT-scope assignment to [scene]'s role. */
    private fun holderOf(
        scene: Scene,
        role: UUID,
    ): UUID {
        val holder = seedUser("AL-SVC-holder")
        fixture.grantTenantPermissionsWithViews(
            scene.organisation,
            holder,
            AuthorityLimitPermissions.VIEW,
        )
        assignRoleTo(scene.organisation, holder, role)
        return holder
    }

    /** A tenant with a maker holding propose and approve, and a second administrator. */
    private fun scene(): Scene {
        val admin = fixture.createPlatformOperator("AL-SVC-admin")
        val organisation =
            withRequestContext { fixture.createActiveOrganisation("AL-SVC", admin) }
        setBusinessDate(organisation, TODAY)
        val maker = seedUser("AL-SVC-maker")
        val checker = seedUser("AL-SVC-checker")
        fixture.grantTenantPermissionsWithViews(
            organisation,
            maker,
            AuthorityLimitPermissions.PROPOSE,
        )
        fixture.grantTenantPermissionsWithViews(
            organisation,
            maker,
            AuthorityLimitPermissions.APPROVE,
        )
        fixture.grantTenantAdmin(organisation, checker)
        return Scene(organisation, maker, checker, newRole(organisation))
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

    /** A fresh ACTIVE, non-system role of [organisation] with the full UUIDv7 in its code. */
    private fun newRole(organisation: UUID): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(ROLE)
            .set(ROLE.ORGANISATION_ID, organisation)
            .set(ROLE.ROLE_CODE, "AL-SVC-role-${uuidV7()}")
            .set(ROLE.ROLE_NAME, "AL-SVC role")
            .set(ROLE.SYSTEM_ROLE, false)
            .set(ROLE.STATUS, "ACTIVE")
            .set(ROLE.CREATED_AT, now)
            .set(ROLE.CREATED_BY, SystemActor.ID)
            .set(ROLE.UPDATED_AT, now)
            .set(ROLE.UPDATED_BY, SystemActor.ID)
            .returning(ROLE.ID)
            .fetchOne()
            ?.id ?: error("the role insert returned no id")
    }

    /** Gives [user] an ACTIVE tenant-wide assignment to [role], without the role's lock. */
    private fun assignRoleTo(
        organisation: UUID,
        user: UUID,
        role: UUID,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ROLE_ASSIGNMENT)
            .set(USER_ROLE_ASSIGNMENT.ID, uuidV7())
            .set(USER_ROLE_ASSIGNMENT.ORGANISATION_ID, organisation)
            .set(USER_ROLE_ASSIGNMENT.USER_ID, user)
            .set(USER_ROLE_ASSIGNMENT.ROLE_ID, role)
            .set(USER_ROLE_ASSIGNMENT.SCOPE_TYPE, "TENANT")
            .set(USER_ROLE_ASSIGNMENT.STATUS, "ACTIVE")
            .set(USER_ROLE_ASSIGNMENT.ASSIGNED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.CREATED_AT, now)
            .set(USER_ROLE_ASSIGNMENT.UPDATED_AT, now)
            .execute()
    }

    /** A platform user holding no role and no membership until a test grants one. */
    private fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@authority-limit.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** The configuration change rows of one limit, in order. */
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

    /** The audit rows of one limit, read through its own tenant. */
    private fun auditRows(
        organisation: UUID,
        resourceId: UUID,
    ): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.OUTCOME,
                AUDIT_EVENT.ENTITY_ID,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
            .and(AUDIT_EVENT.ENTITY_ID.eq(resourceId))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch { auditRow(it) }

    /** The refusals of [action] recorded for [organisation], whatever the limit they named. */
    private fun deniedRows(
        organisation: UUID,
        action: String,
    ): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.OUTCOME,
                AUDIT_EVENT.ENTITY_ID,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisation))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch { auditRow(it) }

    private fun auditRow(row: Record6<String?, String?, JSONB?, String?, String?, UUID?>) =
        AuditRow(
            action = requireNotNull(row.value1()),
            severity = requireNotNull(row.value2()),
            metadata = row.value3()?.data(),
            reason = row.value4(),
            outcome = requireNotNull(row.value5()),
            resourceId = row.value6(),
        )

    private fun assertRefused(
        code: String,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<ApplicationException> { act() }
        assertEquals(code, refusal.code)
    }

    private data class Scene(
        val organisation: UUID,
        val maker: UUID,
        val checker: UUID,
        val role: UUID,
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
        val resourceId: UUID?,
    )

    private companion object {
        val TODAY: LocalDate = LocalDate.of(2094, 12, 1)
        val D10: LocalDate = LocalDate.of(2094, 12, 10)
        val D11: LocalDate = LocalDate.of(2094, 12, 11)
        const val SELF_ASSIGN = "user.assign_self"
        const val EMOJI = "\uD83D\uDE00"

        /** Replaced by each caller before the command is handed to the service. */
        val placeholderCaller =
            TenantCaller(actorId = UUID(0, 0), activeOrganisationId = UUID(0, 0))
    }
}
