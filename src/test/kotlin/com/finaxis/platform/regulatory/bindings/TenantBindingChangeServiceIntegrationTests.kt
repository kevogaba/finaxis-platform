package com.finaxis.platform.regulatory.bindings

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.records.OrganisationRegulatoryBindingRecord
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.bindings.BindingDecisionCommand
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.application.bindings.RequestBindingChangeCommand
import com.finaxis.platform.regulatory.application.bindings.TenantBindingChangeService
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.resolution.PolicyTestSupport
import com.finaxis.platform.regulatory.application.resolution.TenantPackBindingLookup
import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The pack-change service of a bound tenant (#512, [TenantBindingChangeService]): request, approve
 * and reject, with their named refusals, their audit and change rows, and the binding the policy
 * reads across a change. Market `XQ`, dated in the reserved years 2055 and 2056. Tenants are
 * written as the owner. Actors are real platform users, because `audit_event` names its actor
 * through a foreign key. Each call of the service runs in its own transaction.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantBindingChangeServiceIntegrationTests(
    private val service: TenantBindingChangeService,
    private val lookup: TenantPackBindingLookup,
    organisations: OrganisationProvisioningService,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    // Field-injected to keep the constructor within detekt's parameter budget (test precedent).
    @Autowired
    private lateinit var policy: RegulatoryPolicy

    @Autowired
    private lateinit var proposals: PackVersionProposalService

    @Autowired
    private lateinit var decisions: PackVersionDecisionService

    private val appDsl = dsl
    private val ownerDsl = database.ownerDsl
    private val support = RegulatoryBindingTestSupport(dsl, ownerDsl)
    private val actors = TenantAdminOrganisationFixture(organisations, dsl)

    @Test
    fun `an initial binding of an unbound tenant starts on its business date`() {
        val organisation = operatingTenant()
        val pack = support.insertPack(MARKET)
        val checker = actor()

        val requested = request(actor(), organisation, codeOf(pack), null)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, requested.status)
        assertNull(requested.effectiveFrom)
        val approved = approve(checker, organisation, requested.id)

        assertEquals(RegulatoryBindingStatus.ACTIVE, approved.status)
        assertEquals(MAR10, approved.effectiveFrom)
        assertNull(approved.effectiveTo)
        assertEquals(checker, approved.approvedBy)
        assertEquals(pack, lookup.boundPackId(organisation, MAR10))
        val row = auditRows(APPROVE_ACTION, requested.id).single()
        assertEquals("SUCCESS", row.outcome)
        assertEquals("10-03-2055", row.metadata.getValue("effectiveFrom"))
        assertEquals("CHANGE_REQUEST", row.metadata.getValue("origin"))
        assertNull(row.metadata["predecessorBindingId"])
    }

    @Test
    fun `an initial binding of an unbound tenant refuses a dated request`() {
        val organisation = operatingTenant()

        val refusal =
            assertFailsWith<InvalidOperationException> {
                request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_EFFECTIVE_FROM_NOT_ALLOWED, refusal.code)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a change takes effect on its date and ends its predecessor the day before`() {
        val organisation = boundTenant(JAN1, MAR10)
        val predecessor = bindingOf(organisation)
        val newPack = support.insertPack(MARKET)
        val pending = request(actor(), organisation, codeOf(newPack), APR1)
        val checker = actor()

        val approved = approve(checker, organisation, pending.id)

        assertEquals(RegulatoryBindingStatus.ACTIVE, approved.status)
        assertEquals(APR1, approved.effectiveFrom)
        val ended = bindingById(predecessor.id)
        assertEquals(RegulatoryBindingStatus.ENDED, ended.status)
        assertEquals(MAR31, ended.effectiveTo)
        // An ENDED row keeps the checker that activated it; the change's checker is on the row's
        // change row, not here.
        assertEquals(predecessor.approvedBy, ended.approvedBy)
        assertEquals(predecessor.packId, lookup.boundPackId(organisation, MAR31))
        assertEquals(newPack, lookup.boundPackId(organisation, APR1))
        val row = auditRows(APPROVE_ACTION, pending.id).single()
        assertEquals(predecessor.id.toString(), row.metadata.getValue("predecessorBindingId"))
    }

    @Test
    fun `across a change every date of 2055 has exactly one binding in force`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
        approve(actor(), organisation, pending.id)

        val windows =
            ownerDsl
                .select(
                    ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM,
                    ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO,
                ).from(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisation))
                .and(ORGANISATION_REGULATORY_BINDING.STATUS.`in`(IN_FORCE))
                .fetch()
                .map { checkNotNull(it.value1()) to it.value2() }

        var day = JAN1
        while (!day.isAfter(DEC31)) {
            val inForce =
                windows.count { (from, to) ->
                    !day.isBefore(from) && (to == null || !day.isAfter(to))
                }
            assertEquals(1, inForce, "exactly one binding in force on $day")
            assertNotNull(lookup.boundPackId(organisation, day), "a pack bound on $day")
            day = day.plusDays(1)
        }
    }

    @Test
    fun `a change dated on or before the business date is refused not_future`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pack = codeOf(support.insertPack(MARKET))

        for (date in listOf(MAR10, MAR10.minusDays(1))) {
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    request(actor(), organisation, pack, date)
                }
            assertEquals(RegulatoryBindingErrors.BINDING_EFFECTIVE_FROM_NOT_FUTURE, refusal.code)
        }
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a change dated at or before the start of the binding it ends is refused`() {
        // The binding in force starts on APR1, after the business date, so a change dated between
        // the two would start before the binding it replaces.
        val organisation = boundTenant(APR1, MAR10)
        val pack = codeOf(support.insertPack(MARKET))

        for (date in listOf(APR1, APR1.minusDays(5))) {
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    request(actor(), organisation, pack, date)
                }
            assertEquals(RegulatoryBindingErrors.BINDING_STARTS_BEFORE_PREDECESSOR, refusal.code)
        }
    }

    @Test
    fun `a change to the pack already bound is refused pack_unchanged`() {
        val organisation = boundTenant(JAN1, MAR10)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                request(actor(), organisation, codeOf(bindingOf(organisation).packId), APR1)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_UNCHANGED, refusal.code)
    }

    @Test
    fun `a change of a bound tenant without a date is refused effective_from_required`() {
        val organisation = boundTenant(JAN1, MAR10)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                request(actor(), organisation, codeOf(support.insertPack(MARKET)), null)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_EFFECTIVE_FROM_REQUIRED, refusal.code)
    }

    @Test
    fun `a second request while one is pending is refused pending_exists`() {
        val organisation = boundTenant(JAN1, MAR10)
        request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<ConflictException> {
                request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PENDING_EXISTS, refusal.code)
    }

    @Test
    fun `an approval after the business date passed the change is refused and writes nothing`() {
        val organisation = boundTenant(JAN1, MAR10)
        val predecessor = bindingOf(organisation)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
        advanceBusinessDate(organisation, APR1.plusDays(1))

        val refusal =
            assertFailsWith<InvalidOperationException> {
                approve(actor(), organisation, pending.id)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_EFFECTIVE_FROM_NOT_FUTURE, refusal.code)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
        assertEquals(RegulatoryBindingStatus.ACTIVE, bindingById(predecessor.id).status)
        assertTrue(auditRows(APPROVE_ACTION, pending.id).isEmpty())
        val rejected = reject(actor(), organisation, pending.id, "The request went stale.")
        assertEquals(RegulatoryBindingStatus.REJECTED, rejected.status)
    }

    @Test
    fun `the requester approving their own change is refused and the DENIED row survives`() {
        val organisation = boundTenant(JAN1, MAR10)
        val requester = actor()
        val pending = request(requester, organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(requester, organisation, pending.id)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, refusal.code)
        val denied = auditRows(APPROVE_ACTION, pending.id).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, denied.reason)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `the requester rejecting their own change is refused checker_is_requester`() {
        val organisation = boundTenant(JAN1, MAR10)
        val requester = actor()
        val pending = request(requester, organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                reject(requester, organisation, pending.id, "a reason")
            }

        assertEquals(RegulatoryBindingErrors.BINDING_CHECKER_IS_REQUESTER, refusal.code)
        assertEquals("DENIED", auditRows(REJECT_ACTION, pending.id).single().outcome)
    }

    @Test
    fun `the system actor is refused binding_system_actor and recorded DENIED`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pack = codeOf(support.insertPack(MARKET))

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                request(SystemActor.ID, organisation, pack, APR1)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, refusal.code)
        val denied = auditRowsOf(organisation, REQUEST_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, denied.reason)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `the platform organisation is refused binding_platform_organisation`() {
        val refusal =
            assertFailsWith<ConflictException> {
                request(actor(), PlatformOrganisation.ID, codeOf(support.insertPack(MARKET)), APR1)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PLATFORM_ORGANISATION, refusal.code)
    }

    @Test
    fun `a draft tenant is refused tenant_not_operating and recorded DENIED`() {
        val organisation = support.insertOrganisation(market = MARKET, status = "DRAFT")
        support.insertBusinessDate(organisation, MAR10)

        val refusal =
            assertFailsWith<ConflictException> {
                request(actor(), organisation, codeOf(support.insertPack(MARKET)), null)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_OPERATING, refusal.code)
        assertEquals("DENIED", auditRowsOf(organisation, REQUEST_ACTION).single().outcome)
    }

    @Test
    fun `a request by a user without regulatory_binding request names that code`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pack = codeOf(support.insertPack(MARKET))
        val narrow = plainUser()
        actors.grantPlatformPermissionsExactly(narrow, PACK_VIEW_CODE)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                request(narrow, organisation, pack, APR1)
            }

        assertEquals(REQUEST_CODE, refusal.permissionCode)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a request without its view is refused naming regulatory_pack view`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pack = codeOf(support.insertPack(MARKET))
        val exact = plainUser()
        actors.grantPlatformPermissionsExactly(exact, REQUEST_CODE)

        val refusal =
            assertFailsWith<MissingPermissionException> { request(exact, organisation, pack, APR1) }

        assertEquals(PACK_VIEW_CODE, refusal.permissionCode)
        assertNull(pendingOrNull(organisation))
    }

    @Test
    fun `a rejection keeps the reason, its audit row only its length, and the binding stays`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
        val checker = actor()
        val reason = "The pack is not the one this licence needs."

        val rejected = reject(checker, organisation, pending.id, reason)

        assertEquals(RegulatoryBindingStatus.REJECTED, rejected.status)
        assertEquals(checker, rejected.approvedBy)
        assertEquals(reason, decisionReasonOf(pending.id))
        assertEquals(RegulatoryBindingStatus.ACTIVE, bindingOf(organisation).status)
        val row = auditRows(REJECT_ACTION, pending.id).single()
        assertEquals(reason.length.toString(), row.metadata.getValue("reasonLength"))
        assertNull(row.reason)
        assertTrue(!row.metadataText.contains(reason))
    }

    @Test
    fun `a blank rejection reason is refused binding_reason_invalid`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                reject(actor(), organisation, pending.id, "   ")
            }

        assertEquals(RegulatoryBindingErrors.BINDING_REASON_INVALID, refusal.code)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `the policy reads the old version the day before a change, the new one on its day`() {
        val fixtures =
            PolicyTestSupport(
                proposals,
                decisions,
                RegulatorySchemaFixture(appDsl, ownerDsl),
                actors,
            )
        val oldPack = fixtures.pack(MARKET, PREFIX)
        val newPack = fixtures.pack(MARKET, PREFIX)
        val oldVersion = fixtures.approve(oldPack, JAN1)
        val newVersion = fixtures.approve(newPack, JAN1)
        val organisation = boundTenant(JAN1, MAR10, pack = oldPack.id)
        // Read before the request, so the policy has the old answer cached when the change lands.
        assertEquals(oldVersion.id, policy.forTenant(organisation, APR1).packVersionId)
        val pending = request(actor(), organisation, newPack.packCode, APR1)
        approve(actor(), organisation, pending.id)

        assertEquals(newVersion.id, policy.forTenant(organisation, APR1).packVersionId)
        assertEquals(oldVersion.id, policy.forTenant(organisation, MAR31).packVersionId)
    }

    @Test
    fun `a change writes its moved columns, approved_by on each decision and no reason`() {
        val organisation = boundTenant(JAN1, MAR10)
        val predecessorId = bindingOf(organisation).id
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
        val checker = actor()

        approve(checker, organisation, pending.id)

        // A change's start is written when it is requested, so its approval moves the status only.
        val successor = changeRows(pending.id)
        assertEquals(
            setOf("status"),
            successor.filter { it.approvedBy == checker }.map { it.column }.toSet(),
        )
        assertTrue(successor.none { it.column.contains("reason") })
        val predecessor = changeRows(predecessorId).filter { it.approvedBy == checker }
        assertEquals(setOf("status", "effective_to"), predecessor.map { it.column }.toSet())
    }

    @Test
    fun `the system actor approving a change is refused binding_system_actor`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                approve(SystemActor.ID, organisation, pending.id)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, refusal.code)
        val denied = auditRowsOf(organisation, APPROVE_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, denied.reason)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `the system actor rejecting a change is refused binding_system_actor`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                reject(SystemActor.ID, organisation, pending.id, "a reason")
            }

        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, refusal.code)
        val denied = auditRowsOf(organisation, REJECT_ACTION).single()
        assertEquals("DENIED", denied.outcome)
        assertEquals(RegulatoryBindingErrors.BINDING_SYSTEM_ACTOR, denied.reason)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    @Test
    fun `a suspended tenant accepts a change request`() {
        val organisation = support.insertOrganisation(market = MARKET, status = "SUSPENDED")
        support.insertBusinessDate(organisation, MAR10)
        support.insertBinding(organisation, support.insertPack(MARKET), ACTIVE, JAN1)

        val requested = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)

        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, requested.status)
        assertEquals(APR1, requested.effectiveFrom)
    }

    @Test
    fun `an unknown tenant is refused binding_tenant_not_found and writes no audit row`() {
        val unknown = uuidV7()

        val refusal =
            assertFailsWith<ResourceNotFoundException> {
                request(actor(), unknown, codeOf(support.insertPack(MARKET)), APR1)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TENANT_NOT_FOUND, refusal.code)
        assertTrue(auditRowsOf(unknown, REQUEST_ACTION).isEmpty())
    }

    @Test
    fun `a binding of another tenant is refused binding_not_found`() {
        val owner = boundTenant(JAN1, MAR10)
        val other = boundTenant(JAN1, MAR10)
        val pending = request(actor(), owner, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<ResourceNotFoundException> {
                approve(actor(), other, pending.id)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
        assertTrue(auditRowsOf(other, APPROVE_ACTION).isEmpty())
    }

    @Test
    fun `approving a change that is no longer pending is refused transition_not_allowed`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)
        approve(actor(), organisation, pending.id)

        val refusal =
            assertFailsWith<ConflictException> {
                approve(actor(), organisation, pending.id)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_TRANSITION_NOT_ALLOWED, refusal.code)
        assertEquals(RegulatoryBindingStatus.ACTIVE, bindingById(pending.id).status)
        assertEquals(1, auditRows(APPROVE_ACTION, pending.id).size)
    }

    @Test
    fun `a pack retired after the request is refused pack_retired at approval`() {
        // Only the retired-pack case is covered: undeploying a market needs the deployment's
        // market list, which the test properties do not vary per test.
        val organisation = boundTenant(JAN1, MAR10)
        val pack = support.insertPack(MARKET)
        val pending = request(actor(), organisation, codeOf(pack), APR1)
        retire(pack)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                approve(actor(), organisation, pending.id)
            }

        assertEquals(RegulatoryBindingErrors.BINDING_PACK_RETIRED, refusal.code)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
        assertTrue(auditRows(APPROVE_ACTION, pending.id).isEmpty())
    }

    @Test
    fun `a rejection reason over 500 code points is refused and writes no row`() {
        val organisation = boundTenant(JAN1, MAR10)
        val pending = request(actor(), organisation, codeOf(support.insertPack(MARKET)), APR1)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                reject(actor(), organisation, pending.id, "a".repeat(501))
            }

        assertEquals(RegulatoryBindingErrors.BINDING_REASON_INVALID, refusal.code)
        assertTrue(auditRows(REJECT_ACTION, pending.id).isEmpty())
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL, bindingById(pending.id).status)
    }

    /** Retires [pack] as the owner, so a later check of it refuses `binding_pack_retired`. */
    private fun retire(pack: UUID) {
        ownerDsl
            .update(REGULATORY_PACK)
            .set(REGULATORY_PACK.STATUS, "RETIRED")
            .where(REGULATORY_PACK.ID.eq(pack))
            .execute()
    }

    /** An `ACTIVE` tenant of [MARKET] whose business date is [date]. */
    private fun operatingTenant(date: LocalDate = MAR10): UUID {
        val organisation = support.insertOrganisation(market = MARKET, status = "ACTIVE")
        support.insertBusinessDate(organisation, date)
        return organisation
    }

    /**
     * An `ACTIVE` tenant of [MARKET] bound to [pack] (a fresh pack unless named) from [from], with
     * its business date on [date].
     */
    private fun boundTenant(
        from: LocalDate,
        date: LocalDate,
        pack: UUID? = null,
    ): UUID {
        val organisation = operatingTenant(date)
        support.insertBinding(organisation, pack ?: support.insertPack(MARKET), ACTIVE, from)
        return organisation
    }

    private fun advanceBusinessDate(
        organisation: UUID,
        date: LocalDate,
    ) {
        ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()
    }

    private fun request(
        actor: UUID,
        organisation: UUID,
        packCode: String,
        effectiveFrom: LocalDate?,
    ): OrganisationRegulatoryBinding =
        service.request(
            RequestBindingChangeCommand(
                actorId = actor,
                organisationId = organisation,
                packCode = packCode,
                effectiveFrom = effectiveFrom,
            ),
        )

    private fun approve(
        actor: UUID,
        organisation: UUID,
        bindingId: UUID,
    ): OrganisationRegulatoryBinding =
        service.approve(
            BindingDecisionCommand(
                actorId = actor,
                organisationId = organisation,
                bindingId = bindingId,
            ),
        )

    private fun reject(
        actor: UUID,
        organisation: UUID,
        bindingId: UUID,
        reason: String,
    ): OrganisationRegulatoryBinding =
        service.reject(
            BindingDecisionCommand(
                actorId = actor,
                organisationId = organisation,
                bindingId = bindingId,
                reason = reason,
            ),
        )

    private fun actor(): UUID = actors.createPlatformOperator("binding-change-${uuidV7()}")

    /**
     * A platform user holding no role, so a test can prove a refusal for the permission it lacks
     * (`createPlatformOperator` grants every platform permission).
     */
    private fun plainUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        appDsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "plain-$id")
            .set(USER_ACCOUNT.EMAIL, "plain-$id@platform-operator.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "plain")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun codeOf(packId: UUID): String =
        checkNotNull(
            ownerDsl
                .select(REGULATORY_PACK.PACK_CODE)
                .from(REGULATORY_PACK)
                .where(REGULATORY_PACK.ID.eq(packId))
                .fetchSingle()
                .value1(),
        )

    private fun pendingOrNull(organisation: UUID): OrganisationRegulatoryBinding? =
        ownerDsl
            .selectFrom(ORGANISATION_REGULATORY_BINDING)
            .where(
                ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID
                    .eq(organisation)
                    .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(PENDING)),
            ).fetchOne()
            ?.let(::toBinding)

    /** The binding of [organisation] in force today's business date terms: the latest ACTIVE. */
    private fun bindingOf(organisation: UUID): OrganisationRegulatoryBinding =
        checkNotNull(
            ownerDsl
                .selectFrom(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisation))
                .and(ORGANISATION_REGULATORY_BINDING.STATUS.eq(ACTIVE))
                .fetchOne()
                ?.let(::toBinding),
        ) { "no ACTIVE binding for the tenant" }

    private fun bindingById(id: UUID): OrganisationRegulatoryBinding =
        checkNotNull(
            ownerDsl
                .selectFrom(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ID.eq(id))
                .fetchOne()
                ?.let(::toBinding),
        )

    private fun decisionReasonOf(id: UUID): String? =
        ownerDsl
            .select(ORGANISATION_REGULATORY_BINDING.DECISION_REASON)
            .from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ID.eq(id))
            .fetchSingle()
            .value1()

    private fun auditRows(
        action: String,
        entityId: UUID,
    ): List<AuditRow> = auditRowsWhere("action = ? AND entity_id = ?", action, entityId)

    private fun auditRowsOf(
        organisation: UUID,
        action: String,
    ): List<AuditRow> = auditRowsWhere("organisation_id = ? AND action = ?", organisation, action)

    private fun auditRowsWhere(
        clause: String,
        vararg bindValues: Any,
    ): List<AuditRow> =
        ownerDsl
            .fetch(
                "SELECT outcome, reason, metadata_jsonb::text AS meta " +
                    "FROM public.audit_event WHERE $clause ORDER BY event_time",
                *bindValues,
            ).map {
                AuditRow(
                    outcome = it.get("outcome", String::class.java),
                    reason = it.get("reason", String::class.java),
                    metadataText = it.get("meta", String::class.java),
                )
            }

    private fun changeRows(bindingId: UUID): List<ChangeRow> =
        ownerDsl
            .fetch(
                "SELECT column_affected, approved_by FROM public.configuration_change " +
                    "WHERE entity_id = ? ORDER BY column_affected",
                bindingId,
            ).map {
                ChangeRow(
                    column = it.get("column_affected", String::class.java),
                    approvedBy = it.get("approved_by", UUID::class.java),
                )
            }

    private fun toBinding(
        record: OrganisationRegulatoryBindingRecord,
    ): OrganisationRegulatoryBinding =
        OrganisationRegulatoryBinding(
            id = checkNotNull(record.id),
            organisationId = checkNotNull(record.organisationId),
            packId = checkNotNull(record.packId),
            effectiveFrom = record.effectiveFrom,
            effectiveTo = record.effectiveTo,
            status = RegulatoryBindingStatus.valueOf(checkNotNull(record.status)),
            requestedBy = checkNotNull(record.requestedBy),
            approvedBy = record.approvedBy,
            decidedAt = record.decidedAt?.toInstant(),
            rowVersion = checkNotNull(record.rowVersion),
        )

    /** One `audit_event` row as the test reads it. */
    private class AuditRow(
        val outcome: String,
        val reason: String?,
        val metadataText: String,
    ) {
        /** The metadata's keys mapped to the text of their values. */
        val metadata: Map<String, String> by lazy {
            JSON.readTree(metadataText).properties().associate { it.key to it.value.asText() }
        }
    }

    /** One configuration change row as the test reads it. */
    private data class ChangeRow(
        val column: String,
        val approvedBy: UUID?,
    )

    private companion object {
        const val MARKET = "XQ"
        const val PREFIX = "R512C"
        const val PENDING = "PENDING_APPROVAL"
        const val ACTIVE = "ACTIVE"
        const val REQUEST_CODE = "regulatory_binding.request"
        const val PACK_VIEW_CODE = "regulatory_pack.view"
        const val REQUEST_ACTION = "regulatory_binding.request"
        const val APPROVE_ACTION = "regulatory_binding.approve"
        const val REJECT_ACTION = "regulatory_binding.reject"
        val IN_FORCE: List<String> = listOf("ACTIVE", "ENDED")
        val JAN1: LocalDate = LocalDate.of(2055, 1, 1)
        val MAR10: LocalDate = LocalDate.of(2055, 3, 10)
        val MAR31: LocalDate = LocalDate.of(2055, 3, 31)
        val APR1: LocalDate = LocalDate.of(2055, 4, 1)
        val DEC31: LocalDate = LocalDate.of(2055, 12, 31)
        val JSON = ObjectMapper()
    }
}
