package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.TestLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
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

/**
 * A pack-version route names its pack (#513, decision D): a version of another pack is the same
 * 404 as an unknown version, checked after the permission and the lock and before the legality
 * check, so a wrong pack never reveals the version's state. The permission still comes first.
 *
 * Market `XU`, year 2059 (the #513 test-data reservation). Every pack is fresh, with its own
 * licence class, so no test moves another's dates.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionPackScopeIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val versions: RegulatoryPackVersionStore,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, dsl)

    @Test
    fun `a submit naming another pack is 404 and leaves the draft as it was`() {
        val maker = tenants.createPlatformOperator("scope-maker-submit")
        val packA = freshPack()
        val packB = freshPack()
        val draft = propose(maker, packA)

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    proposals.submit(SubmitPackVersionCommand(maker, draft.id, packB.id))
                }
            }

        assertEquals(VERSION_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryPackVersionStatus.DRAFT, statusOf(draft.id))
    }

    @Test
    fun `a submit naming its own pack moves the draft to pending approval`() {
        val maker = tenants.createPlatformOperator("scope-maker-own")
        val pack = freshPack()
        val draft = propose(maker, pack)

        val submitted =
            withRequestContext {
                proposals.submit(SubmitPackVersionCommand(maker, draft.id, pack.id))
            }

        assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, submitted.status)
    }

    @Test
    fun `an approval naming another pack is 404 and the pending version stays pending`() {
        val maker = tenants.createPlatformOperator("scope-maker-approve")
        val checker = tenants.createPlatformOperator("scope-checker-approve")
        val packA = freshPack()
        val packB = freshPack()
        val pending = pending(maker, packA)

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(checker, pending.id, packB.id))
                }
            }

        assertEquals(VERSION_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, statusOf(pending.id))
    }

    @Test
    fun `an amendment naming another pack is 404 and the draft keeps its parameters`() {
        val maker = tenants.createPlatformOperator("scope-maker-amend")
        val packA = freshPack()
        val packB = freshPack()
        val draft = propose(maker, packA)

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    proposals.amend(
                        AmendPackVersionCommand(
                            actorId = maker,
                            versionId = draft.id,
                            parameters = PackVersionTestSupport.everyClassSet(packA.licenceClass),
                            packId = packB.id,
                        ),
                    )
                }
            }

        assertEquals(VERSION_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryPackVersionStatus.DRAFT, statusOf(draft.id))
    }

    @Test
    fun `a withdrawal naming another pack is 404 and the draft stays a draft`() {
        val maker = tenants.createPlatformOperator("scope-maker-withdraw")
        val packA = freshPack()
        val packB = freshPack()
        val draft = propose(maker, packA)

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    proposals.withdraw(
                        WithdrawPackVersionCommand(
                            actorId = maker,
                            versionId = draft.id,
                            reason = WITHDRAW_REASON,
                            packId = packB.id,
                        ),
                    )
                }
            }

        assertEquals(VERSION_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryPackVersionStatus.DRAFT, statusOf(draft.id))
    }

    @Test
    fun `a return naming another pack is 404 and the pending version stays pending`() {
        val maker = tenants.createPlatformOperator("scope-maker-return")
        val checker = tenants.createPlatformOperator("scope-checker-return")
        val packA = freshPack()
        val packB = freshPack()
        val pending = pending(maker, packA)

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    decisions.returnToDraft(
                        ReturnPackVersionCommand(
                            actorId = checker,
                            versionId = pending.id,
                            reason = RETURN_REASON,
                            packId = packB.id,
                        ),
                    )
                }
            }

        assertEquals(VERSION_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, statusOf(pending.id))
    }

    @Test
    fun `a rejection naming another pack is 404 and the pending version stays pending`() {
        val maker = tenants.createPlatformOperator("scope-maker-reject")
        val checker = tenants.createPlatformOperator("scope-checker-reject")
        val packA = freshPack()
        val packB = freshPack()
        val pending = pending(maker, packA)

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    decisions.reject(
                        RejectPackVersionCommand(
                            actorId = checker,
                            versionId = pending.id,
                            reason = REJECT_REASON,
                            packId = packB.id,
                        ),
                    )
                }
            }

        assertEquals(VERSION_NOT_FOUND, refusal.code)
        assertEquals(RegulatoryPackVersionStatus.PENDING_APPROVAL, statusOf(pending.id))
    }

    @Test
    fun `a caller without the permission is refused by the permission, not by the pack`() {
        val maker = tenants.createPlatformOperator("scope-maker-permission")
        val packA = freshPack()
        val packB = freshPack()
        val draft = propose(maker, packA)
        val nobody = bareUser("scope-nobody")

        val refusal =
            assertFailsWith<MissingPermissionException> {
                withRequestContext {
                    proposals.submit(SubmitPackVersionCommand(nobody, draft.id, packB.id))
                }
            }

        assertEquals(PROPOSE_CODE, refusal.permissionCode)
        assertEquals(RegulatoryPackVersionStatus.DRAFT, statusOf(draft.id))
    }

    private fun propose(
        actor: UUID,
        pack: Pack,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.propose(
                ProposePackVersionCommand(
                    actorId = actor,
                    packId = pack.id,
                    effectiveFrom = JAN_2059,
                    changeSummary = SUMMARY,
                    parameters = PackVersionTestSupport.everyClassSet(pack.licenceClass),
                ),
            )
        }

    private fun pending(
        maker: UUID,
        pack: Pack,
    ): RegulatoryPackVersion {
        val draft = propose(maker, pack)
        return withRequestContext {
            proposals.submit(SubmitPackVersionCommand(maker, draft.id, pack.id))
        }
    }

    private fun statusOf(versionId: UUID): RegulatoryPackVersionStatus? =
        versions.findById(versionId)?.status

    /** A user account with no grant of any kind, as the owner inserts it. */
    private fun bareUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@platform-operator.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun freshPack(): Pack {
        val licenceClass = TestLicenceClasses.next()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return Pack(id, licenceClass)
    }

    /** One pack, as these tests address it. */
    private data class Pack(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XU"
        const val REGULATOR = "R513"
        const val SUMMARY = "Pack scope summary"
        const val PROPOSE_CODE = "regulatory_pack.propose"
        const val VERSION_NOT_FOUND = "regulatory.pack_version_not_found"
        const val WITHDRAW_REASON = "Withdrawn in the pack scope test"
        const val RETURN_REASON = "Returned in the pack scope test"
        const val REJECT_REASON = "Rejected in the pack scope test"
        val JAN_2059: LocalDate = LocalDate.of(2059, 1, 1)
    }
}
