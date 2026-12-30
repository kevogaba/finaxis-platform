package com.finaxis.platform.lending.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LendingFixture
import com.finaxis.platform.lending.LendingFixture.Tenant
import com.finaxis.platform.lending.adapter.outbound.persistence.JooqLendingPersonalData
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.id
import com.finaxis.platform.lending.items
import com.finaxis.platform.lending.text
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Full-stack proof of the insider register's routes (#606, ADR 0069 N3): an entry and its end each
 * take a second person, a login is one member's, and erasure keeps no typed text.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LoanInsiderApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        codec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val personalData = context.getBean(JooqLendingPersonalData::class.java)
        private val transactions = context.getBean(TransactionTemplate::class.java)
        private val fixture = LendingFixture(context, dsl, database)
        private val api = LendingApi(mockMvc, codec, AUTHORITIES)

        @Test
        fun `an entry counts once a second person approved it, and ends the same way`() {
            val tenant = fixture.tenant()
            val member = fixture.member(tenant)
            val entry = propose(tenant, member).expect(201).id()
            propose(tenant, member).refused(409, "lending.insider_exists")
            end(tenant, entry, 0).refused(409, "lending.insider_not_current")
            act(tenant, tenant.maker, entry, "approve").refused(403, "lending.self_decision")
            act(tenant, tenant.checker, entry, "withdraw").refused(403, "lending.not_proposer")
            act(tenant, tenant.checker, entry, "approve").expect(200)

            act(tenant, tenant.checker, entry, "end/approve")
                .refused(409, "lending.insider_end_not_asked")
            end(tenant, entry, -1).refused(422, "lending.insider_end_invalid")
            end(tenant, entry, 400).refused(422, "lending.effective_from_too_far")
            end(tenant, entry, 30).expect(200)
            end(tenant, entry, 30).refused(409, "lending.insider_not_current")
            act(tenant, tenant.maker, entry, "end/cancel").expect(200)
            assertNull(get(tenant, "/$entry").expect(200).get("end")?.takeUnless { it.isNull })

            end(tenant, entry, 5).expect(200)
            act(tenant, tenant.maker, entry, "end/approve").refused(403, "lending.self_decision")
            act(tenant, tenant.checker, entry, "end/approve").expect(200)
            val ended = get(tenant, "/$entry").expect(200).required("end")
            assertEquals(tenant.today.plusDays(5).asApiDate(), ended.text("ends_on"))
            assertEquals(tenant.checker.toString(), ended.text("agreed_by"))
            act(tenant, tenant.maker, entry, "end/cancel")
                .refused(409, "lending.insider_end_not_asked")

            // Once it ended, the member may be entered again.
            propose(tenant, member).expect(201)
            assertEquals(2, get(tenant, "?member_id=$member").expect(200).items().size)
            assertEquals(
                listOf(entry),
                get(tenant, "?member_id=$member&status=APPROVED").expect(200).items().map {
                    it.id()
                },
            )
        }

        @Test
        fun `a relation is stated for related members alone, between two admitted members`() {
            val tenant = fixture.tenant()
            val member = fixture.member(tenant)
            val director = fixture.member(tenant)
            val related =
                arrayOf<Pair<String, Any?>>(
                    "capacity" to "RELATED",
                    "related_to_member_id" to director,
                    "relationship" to "SPOUSE",
                )
            listOf(
                arrayOf("capacity" to "RELATED"),
                arrayOf("relationship" to "SPOUSE"),
                arrayOf("related_to_member_id" to director),
                related + ("related_to_member_id" to member),
            ).forEach {
                propose(tenant, member, *it).refused(422, "lending.insider_relation_invalid")
            }
            listOf(
                uuidV7(),
                fixture.member(tenant, number = null),
                fixture.member(fixture.tenant()),
            ).forEach { stranger ->
                propose(tenant, stranger).refused(422, "lending.member_not_found")
                propose(tenant, member, *related, "related_to_member_id" to stranger)
                    .refused(422, "lending.member_not_found")
            }
            propose(tenant, member, *related).expect(201)
        }

        @Test
        fun `a login is one of the staff, and one member's only`() {
            val tenant = fixture.tenant()
            val member = fixture.member(tenant)
            listOf(uuidV7(), fixture.outsider(), fixture.tenant().maker).forEach {
                propose(tenant, member, "user_account_id" to it)
                    .refused(422, "lending.login_not_staff")
            }
            val first = propose(tenant, member, LOGIN to tenant.checker).expect(201).id()
            // The same member may hold a second office under the same login.
            propose(tenant, member, LOGIN to tenant.checker, "capacity" to "COMMITTEE").expect(201)
            propose(tenant, fixture.member(tenant), LOGIN to tenant.checker)
                .refused(409, "lending.login_taken")
            act(tenant, tenant.checker, first, "approve").expect(200)
        }

        @Test
        fun `another society's entry is not found, and each act needs its own code`() {
            val tenant = fixture.tenant()
            val other = fixture.tenant()
            val entry = propose(tenant, fixture.member(tenant)).expect(201).id()
            get(other, "/$entry").expect(404)
            listOf("approve", "withdraw", "end/approve", "end/cancel").forEach {
                act(other, other.checker, entry, it).expect(404)
            }
            val viewer = fixture.officer(tenant.id, LendingPermissions.INSIDER_VIEW)
            api.get(tenant.id, viewer, INSIDERS).expect(200)
            listOf("approve", "withdraw", "end/approve", "end/cancel").forEach {
                act(tenant, viewer, entry, it).refused(403, "forbidden")
            }
        }

        @Test
        fun `a member's entries are exported, and erasure forgets what they say of them`() {
            val tenant = fixture.tenant()
            val member = fixture.member(tenant)
            val director = fixture.member(tenant)
            val entry =
                propose(
                    tenant,
                    member,
                    "capacity" to "RELATED",
                    "related_to_member_id" to director,
                    "relationship" to "SPOUSE",
                ).expect(201).id()
            api
                .post(
                    tenant.id,
                    tenant.checker,
                    "$INSIDERS/$entry/reject",
                    mapOf("reason" to "Not the spouse"),
                ).expect(200)

            assertEquals(
                listOf("RELATED", "SPOUSE", "REJECTED", "Not the spouse"),
                personalData.of(tenant.id, member).single().notes,
            )
            transactions.executeWithoutResult {
                personalData.erase(tenant.id, director, tenant.checker)
            }
            val erased = get(tenant, "/$entry").expect(200)
            assertEquals("OTHER", erased.text("relationship"))
            assertEquals("[erased]", erased.required("decision").text("decision_reason"))
        }

        private fun propose(
            tenant: Tenant,
            member: UUID,
            vararg changes: Pair<String, Any?>,
        ) = api.post(
            tenant.id,
            tenant.maker,
            INSIDERS,
            mapOf(
                "member_id" to member,
                "capacity" to "BOARD",
                "effective_from" to tenant.today.minusYears(3).asApiDate(),
            ) + changes,
        )

        private fun end(
            tenant: Tenant,
            entry: UUID,
            inDays: Long,
        ) = api.post(
            tenant.id,
            tenant.maker,
            "$INSIDERS/$entry/end",
            mapOf("ends_on" to tenant.today.plusDays(inDays).asApiDate()),
        )

        private fun act(
            tenant: Tenant,
            person: UUID,
            entry: UUID,
            verb: String,
        ) = api.post(tenant.id, person, "$INSIDERS/$entry/$verb")

        private fun get(
            tenant: Tenant,
            path: String,
        ) = api.get(tenant.id, tenant.maker, "$INSIDERS$path")

        private companion object {
            const val INSIDERS = ApiPaths.LOAN_INSIDERS
            const val LOGIN = "user_account_id"
            val AUTHORITIES =
                setOf(
                    LendingPermissions.INSIDER_VIEW,
                    LendingPermissions.INSIDER_PROPOSE,
                    LendingPermissions.INSIDER_APPROVE,
                )
        }
    }
