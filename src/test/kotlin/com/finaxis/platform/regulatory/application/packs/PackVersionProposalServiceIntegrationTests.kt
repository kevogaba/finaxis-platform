package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.APPROVED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.DRAFT
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.PENDING_APPROVAL
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The maker's acts on a pack version (#509, the proposal service): propose, amend, submit and
 * withdraw, each with its transition-log row, its `HIGH` audit row and its change rows, and each
 * refusal with its code. Packs and versions are planted as the owner where the application role
 * has no grant. Market `XC`, years 2043 (decision P); licence classes are `P5A` plus a counter so
 * that every pack is its own identity.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionProposalServiceIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
    private val parameters: RegulatoryParameterStore,
    private val dsl: DSLContext,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, ownerDsl)

    @Test
    fun `propose writes a DRAFT version 1, its PROPOSE log row, a HIGH audit row and changes`() {
        val pack = freshPack()
        val set = everyClassSet(pack.licenceClass)
        val maker = tenants.createPlatformOperator("maker-propose")

        val version =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, FROM_JULY, "Initial", set),
                )
            }

        assertEquals(DRAFT, version.status)
        assertEquals(1, version.versionNumber)
        assertEquals(1, version.parameterRevision)
        assertNull(version.contentDigest)
        val log = transitionLog.listForVersion(version.id)
        assertEquals(listOf("PROPOSE"), log.map { it.transitionName })
        assertEquals("DRAFT" to "DRAFT", log.single().statusFrom to log.single().statusTo)
        assertTrue(log.single().metadataJson.contains("parameterCount"))
        val audit = auditRows(PROPOSE_ACTION, version.id)
        assertEquals(listOf("HIGH"), audit.map { it.get("severity", String::class.java) })
        assertEquals(
            listOf(PLATFORM_ID),
            audit.map { it.get("organisation_id", UUID::class.java) },
        )
        val columns = changeRows(version.id)
        val versionColumns =
            listOf(
                "pack_id",
                "version_number",
                "effective_from",
                "change_summary",
                "status",
                "parameter_revision",
            )
        for (column in versionColumns) {
            assertTrue(columns.contains(Triple(TABLE_VERSION, column, "ADD")), column)
        }
        for (parameter in set) {
            assertTrue(columns.contains(Triple(TABLE_PARAMETER, parameter.parameterKey, "ADD")))
        }
    }

    @Test
    fun `propose numbers a second version after the first is approved`() {
        val pack = freshPack()
        plantApproved(pack.id, FROM_JULY)
        val maker = tenants.createPlatformOperator("maker-second")

        val second =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(
                        maker,
                        pack.id,
                        FROM_SEPTEMBER,
                        "Second",
                        everyClassSet(pack.licenceClass),
                    ),
                )
            }

        assertEquals(2, second.versionNumber)
    }

    @Test
    fun `propose refuses a retired pack, an unknown pack and a pack in preparation`() {
        val retired = freshPack(status = "RETIRED")
        val maker = tenants.createPlatformOperator("maker-refusals")
        val retiredRefusal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    proposals.propose(command(maker, retired.id, retired.licenceClass))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.PACK_RETIRED, retiredRefusal.code)

        val unknownRefusal =
            assertFailsWith<ResourceNotFoundException> {
                withRequestContext {
                    proposals.propose(command(maker, uuidV7(), "P5A" + counter.incrementAndGet()))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.PACK_NOT_FOUND, unknownRefusal.code)

        val open = freshPack()
        schema.insertVersion(open.id, VersionRow(status = DRAFT.name))
        val openRefusal =
            assertFailsWith<ConflictException> {
                withRequestContext { proposals.propose(command(maker, open.id, open.licenceClass)) }
            }
        assertEquals(RegulatoryPackVersionErrors.IN_PREPARATION, openRefusal.code)
    }

    @Test
    fun `propose refuses an effective date that is not after today and accepts the day after`() {
        PackVersionTestSupport.withBusinessDate(
            tenants,
            ownerDsl,
            MARKET,
            LocalDate.of(2043, 6, 1),
        ) {
            val pack = freshPack()
            val maker = tenants.createPlatformOperator("maker-today")

            val refusal =
                assertFailsWith<InvalidOperationException> {
                    withRequestContext {
                        proposals.propose(
                            command(maker, pack.id, pack.licenceClass, LocalDate.of(2043, 6, 1)),
                        )
                    }
                }
            assertEquals(RegulatoryPackVersionErrors.EFFECTIVE_FROM_NOT_FUTURE, refusal.code)

            val accepted =
                withRequestContext {
                    proposals.propose(
                        command(maker, pack.id, pack.licenceClass, LocalDate.of(2043, 6, 2)),
                    )
                }
            assertEquals(DRAFT, accepted.status)
        }
    }

    @Test
    fun `propose refuses too many parameters before the catalogue reads any of them`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-limits")
        val tooMany =
            (1..PackVersionLimits.MAX_PARAMETERS + 1).map {
                ProposedParameter("unknown_$it", null, "\"v\"", "CITE-$it")
            }

        val refusal =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    proposals.propose(
                        ProposePackVersionCommand(maker, pack.id, FROM_JULY, "Many", tooMany),
                    )
                }
            }

        assertEquals(RegulatoryPackVersionErrors.TOO_MANY_PARAMETERS, refusal.code)
    }

    @Test
    fun `propose refuses a blank or over-long change summary`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-summary")
        for (summary in listOf("", "a".repeat(PackVersionLimits.MAX_SUMMARY + 1))) {
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    withRequestContext {
                        proposals.propose(
                            ProposePackVersionCommand(
                                maker,
                                pack.id,
                                FROM_JULY,
                                summary,
                                everyClassSet(pack.licenceClass),
                            ),
                        )
                    }
                }
            assertEquals(RegulatoryPackVersionErrors.CHANGE_SUMMARY_INVALID, refusal.code)
        }
    }

    @Test
    fun `propose refuses a missing required key with the catalogue's own code`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-missing")
        val incomplete = everyClassSet(pack.licenceClass).drop(1)

        val refusal =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    proposals.propose(
                        ProposePackVersionCommand(maker, pack.id, FROM_JULY, "Gap", incomplete),
                    )
                }
            }

        assertTrue(refusal.code.startsWith("regulatory.parameter"), refusal.code)
    }

    @Test
    fun `propose refuses an effective date on or before the latest approved start`() {
        val pack = freshPack()
        plantApproved(pack.id, FROM_SEPTEMBER)
        val maker = tenants.createPlatformOperator("maker-predecessor")

        val refusal =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    proposals.propose(
                        command(maker, pack.id, pack.licenceClass, FROM_SEPTEMBER),
                    )
                }
            }

        assertEquals(RegulatoryPackVersionErrors.STARTS_BEFORE_PREDECESSOR, refusal.code)
    }

    @Test
    fun `a system actor and an actor with no grant are refused, the system actor audited DENIED`() {
        val pack = freshPack()
        val before = deniedSystemRows()

        val systemRefusal =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    proposals.propose(command(SystemActor.ID, pack.id, pack.licenceClass))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.SYSTEM_ACTOR, systemRefusal.code)
        assertEquals(before + 1, deniedSystemRows())

        val nobody = seedUser("no-grant")
        val permissionRefusal =
            assertFailsWith<MissingPermissionException> {
                withRequestContext {
                    proposals.propose(command(nobody, pack.id, pack.licenceClass))
                }
            }
        assertTrue(permissionRefusal.message.orEmpty().contains(PROPOSE_CODE))
    }

    @Test
    fun `a user granted the mutation without its view is refused naming the view`() {
        val pack = freshPack()
        val exact = seedUser("view-missing")
        tenants.grantPlatformPermissionsExactly(exact, PROPOSE_CODE)

        val refusal =
            assertFailsWith<MissingPermissionException> {
                withRequestContext { proposals.propose(command(exact, pack.id, pack.licenceClass)) }
            }

        assertTrue(refusal.message.orEmpty().contains(PACK_VIEW), refusal.message)
    }

    @Test
    fun `amend replaces the set at revision 2 and records only the difference`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-amend")
        val set = everyClassSet(pack.licenceClass)
        val draft = proposeWith(maker, pack, set)
        val changed =
            set.mapIndexed { index, parameter ->
                if (index == 0) parameter.copy(sourceCitation = CHANGED_CITATION) else parameter
            }

        val amended =
            withRequestContext {
                proposals.amend(AmendPackVersionCommand(maker, draft.id, changed))
            }

        assertEquals(2, amended.parameterRevision)
        val names = transitionLog.listForVersion(draft.id).map { it.transitionName }
        assertEquals(listOf("PROPOSE", "AMEND"), names)
        assertEquals(set.size, parameters.findByRevision(draft.id, 1).size)
        val rows = changeRows(draft.id)
        assertTrue(rows.contains(Triple(TABLE_VERSION, "parameter_revision", "MODIFY")))
        assertEquals(
            1,
            rows.count { it.first == TABLE_PARAMETER && it.third == "MODIFY" },
        )
    }

    @Test
    fun `amend with an identical set writes nothing`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-noop")
        val set = everyClassSet(pack.licenceClass)
        val draft = proposeWith(maker, pack, set)
        val logBefore = transitionLog.listForVersion(draft.id).size
        val auditBefore = auditRows(AMEND_ACTION, draft.id).size + changeRows(draft.id).size

        val unchanged =
            withRequestContext { proposals.amend(AmendPackVersionCommand(maker, draft.id, set)) }

        assertEquals(draft, unchanged)
        assertEquals(logBefore, transitionLog.listForVersion(draft.id).size)
        val auditAfter = auditRows(AMEND_ACTION, draft.id).size + changeRows(draft.id).size
        assertEquals(auditBefore, auditAfter)
    }

    @Test
    fun `submit computes the digest and moves to PENDING_APPROVAL with its reason cleared`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-submit")
        val set = everyClassSet(pack.licenceClass)
        val draft = proposeWith(maker, pack, set)

        val submitted =
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }

        assertEquals(PENDING_APPROVAL, submitted.status)
        assertNull(submitted.statusReason)
        val expected =
            PackVersionDigest.of(
                pack.packCode,
                1,
                FROM_JULY,
                RegulatoryParameterCatalog.checkVersion(pack.licenceClass, set).requireValid(),
            )
        assertEquals(expected, submitted.contentDigest)
        val last = transitionLog.listForVersion(draft.id).last()
        assertEquals("SUBMIT", last.transitionName)
        assertTrue(last.metadataJson.contains(expected))
    }

    @Test
    fun `withdraw cancels a draft with its reason kept out of the audit row`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-withdraw")
        val draft = proposeWith(maker, pack, everyClassSet(pack.licenceClass))

        val withdrawn =
            withRequestContext {
                proposals.withdraw(WithdrawPackVersionCommand(maker, draft.id, WITHDRAWAL_REASON))
            }

        assertEquals(RegulatoryPackVersionStatus.CANCELLED, withdrawn.status)
        assertEquals(WITHDRAWAL_REASON, withdrawn.statusReason)
        val entry = transitionLog.listForVersion(draft.id).last()
        assertEquals(WITHDRAWAL_REASON, entry.reason)
        val audit = auditRows(WITHDRAW_ACTION, draft.id).single()
        assertNull(audit.get("reason", String::class.java))
    }

    @Test
    fun `amend, submit and withdraw by another proposer are refused and audited DENIED`() {
        val pack = freshPack()
        val author = tenants.createPlatformOperator("author")
        val other = tenants.createPlatformOperator("other")
        val draft = proposeWith(author, pack, everyClassSet(pack.licenceClass))

        assertNotAuthor { withRequestContext { proposals.amend(amendBy(other, draft.id)) } }
        assertNotAuthor {
            withRequestContext { proposals.submit(SubmitPackVersionCommand(other, draft.id)) }
        }
        assertNotAuthor {
            withRequestContext {
                proposals.withdraw(WithdrawPackVersionCommand(other, draft.id, WITHDRAWAL_REASON))
            }
        }

        for (action in listOf(AMEND_ACTION, SUBMIT_ACTION, WITHDRAW_ACTION)) {
            val denied =
                auditRows(action, draft.id).filter {
                    it.get("outcome", String::class.java) == "DENIED"
                }
            assertEquals(
                listOf(RegulatoryPackVersionErrors.NOT_AUTHOR),
                denied.map { it.get("reason", String::class.java) },
                action,
            )
        }
    }

    @Test
    fun `a version that is no longer a draft refuses the maker's act with 409`() {
        val pack = freshPack()
        val approved = plantApproved(pack.id, FROM_JULY)
        val maker = tenants.createPlatformOperator("maker-state")

        val refusal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    proposals.amend(
                        AmendPackVersionCommand(
                            maker,
                            approved,
                            everyClassSet(pack.licenceClass),
                        ),
                    )
                }
            }

        assertEquals(RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED, refusal.code)
    }

    private fun assertNotAuthor(act: () -> Unit) {
        val refusal = assertFailsWith<ForbiddenOperationException>(block = act)
        assertEquals(RegulatoryPackVersionErrors.NOT_AUTHOR, refusal.code)
    }

    private fun proposeWith(
        maker: UUID,
        pack: PackRef,
        set: List<ProposedParameter>,
        effectiveFrom: LocalDate = FROM_JULY,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.propose(
                ProposePackVersionCommand(maker, pack.id, effectiveFrom, "Initial", set),
            )
        }

    private fun amendBy(
        actor: UUID,
        versionId: UUID,
    ): AmendPackVersionCommand =
        AmendPackVersionCommand(actor, versionId, listOf(ProposedParameter("x", null, "1", "CITE")))

    private fun command(
        actor: UUID,
        packId: UUID,
        licenceClass: String,
        effectiveFrom: LocalDate = FROM_JULY,
    ): ProposePackVersionCommand =
        ProposePackVersionCommand(
            actor,
            packId,
            effectiveFrom,
            "Summary",
            everyClassSet(licenceClass),
        )

    private fun freshPack(status: String = "ACTIVE"): PackRef {
        val licenceClass = "P5A" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(
                    marketCode = MARKET,
                    regulator = REGULATOR,
                    licenceClass = licenceClass,
                    name = "Proposal pack $licenceClass",
                    status = status,
                ),
            )
        return PackRef(id, licenceClass, "$MARKET-$REGULATOR-$licenceClass", MARKET)
    }

    /** Plants an approved version of [packId] from [effectiveFrom], as the owner would. */
    private fun plantApproved(
        packId: UUID,
        effectiveFrom: LocalDate,
    ): UUID =
        schema.insertVersion(
            packId,
            VersionRow(effectiveFrom = effectiveFrom).asStatus(APPROVED),
        )

    private fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@regulatory.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    /** Every `audit_event` row of [action] on [resourceId], read after the act's commit. */
    private fun auditRows(
        action: String,
        resourceId: UUID,
    ) = dsl
        .fetch(
            "SELECT outcome, severity, reason, organisation_id FROM public.audit_event " +
                "WHERE action = ? AND entity_id = ? ORDER BY event_time",
            action,
            resourceId,
        ).toList()

    /** The `DENIED` proposal rows a system actor has, across the context (a count, so a delta). */
    private fun deniedSystemRows(): Long =
        dsl
            .fetchOne(
                "SELECT count(*) FROM public.audit_event " +
                    "WHERE action = ? AND outcome = 'DENIED' AND actor_type = 'SYSTEM'",
                PROPOSE_ACTION,
            )!!
            .get(0, Long::class.java)

    /** Configuration change rows of [versionId] as (table, column, kind). */
    private fun changeRows(versionId: UUID): List<Triple<String, String, String>> =
        dsl
            .fetch(
                "SELECT table_affected, column_affected, change_kind " +
                    "FROM public.configuration_change " +
                    "WHERE entity_id = ?",
                versionId,
            ).map {
                Triple(
                    it.get("table_affected", String::class.java),
                    it.get("column_affected", String::class.java),
                    it.get("change_kind", String::class.java),
                )
            }

    /** One planted or proposed pack and its licence class. */
    private data class PackRef(
        val id: UUID,
        val licenceClass: String,
        val packCode: String,
        val marketCode: String,
    )

    private companion object {
        const val MARKET = "XC"
        const val REGULATOR = "R509"
        const val PACK_VIEW = "regulatory_pack.view"
        const val PROPOSE_CODE = "regulatory_pack.propose"
        const val TABLE_VERSION = "regulatory_pack_version"
        const val TABLE_PARAMETER = "regulatory_parameter"
        const val PROPOSE_ACTION = "regulatory_pack_version.propose"
        const val AMEND_ACTION = "regulatory_pack_version.amend"
        const val SUBMIT_ACTION = "regulatory_pack_version.submit"
        const val WITHDRAW_ACTION = "regulatory_pack_version.withdraw"
        const val WITHDRAWAL_REASON = "Superseded by a later draft"
        const val CHANGED_CITATION = "ADR 0060 D12 (amended)"
        const val PLATFORM_ID_TEXT = "00000000-0000-0000-0000-000000000000"
        val PLATFORM_ID: UUID = UUID.fromString(PLATFORM_ID_TEXT)
        val FROM_JULY: LocalDate = LocalDate.of(2043, 7, 1)
        val FROM_SEPTEMBER: LocalDate = LocalDate.of(2043, 9, 1)

        val counter = AtomicInteger()

        /**
         * Every parameter the catalogue requires of every licence class (the identity keys), with
         * the valid values of [CatalogueSamples]; an unknown class needs exactly these.
         */
        fun everyClassSet(licenceClass: String): List<ProposedParameter> {
            val every =
                CatalogueSamples
                    .validVersion(RegulatoryLicenceClasses.TIER3A)
                    .filter { parameter ->
                        RegulatoryParameterCatalog
                            .definition(parameter.parameterKey)
                            ?.requiredFor
                            ?.containsAll(RegulatoryLicenceClasses.ALL) == true
                    }
            return if (licenceClass in RegulatoryLicenceClasses.ALL) {
                CatalogueSamples.validVersion(licenceClass)
            } else {
                every
            }
        }
    }
}
