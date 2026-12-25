package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private const val WAIT_SECONDS = 20L

/** Approving a change of who signs for a group (#545c). */
class MemberChangeApprovalSignatoryApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApprovalTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Test
        fun `new signatories need the signed mandate and replace the old ones`() {
            val group = group()
            val change = proposeSignatories(group, "ALL", group.holders[0], group.newcomer)
            assertEquals(
                "member.document_required",
                approveChange(group.case.checker, group.case, change, 0).expect(422).text("code"),
            )
            val mandate = upload(group.case, change, "MANDATE", 0)
            val before = version(group.case.member)

            approveChange(group.case.checker, group.case, change, mandate.second).expect(200)

            assertEquals(setOf(group.holders[0], group.newcomer), signatories(group.case.member))
            assertEquals(before + 1, version(group.case.member))
            assertEquals("CURRENT", documentStatus(mandate.first))
        }

        @Test
        fun `a refused signatory is named where the change request holds it`() {
            val group = group()
            val twice = mapOf("member_id" to group.newcomer, "role" to "Holder")
            val refused =
                send(
                    group.case.maker,
                    "${path(group.case)}/changes",
                    json(
                        "row_version" to version(group.case.member),
                        "signatories" to
                            mapOf("mandate_rule" to "ALL", "signatories" to listOf(twice, twice)),
                        "documents" to true,
                    ),
                ).expect(422)

            assertEquals(
                "signatories.signatories[1]",
                refused.required("violations").get(0).text("field"),
            )
        }

        @Test
        fun `a signatory's row is taken before the change, as an erasure takes them`() {
            val group = group()
            val change = proposeSignatories(group, "ANY_TWO", group.holders[0], group.newcomer)
            val mandate = upload(group.case, change, "MANDATE", 0)
            val pool = Executors.newSingleThreadExecutor()
            try {
                var approving: Future<Int> = CompletableFuture()
                transactions.executeWithoutResult {
                    // As an erasure of that signatory would hold the row.
                    dsl
                        .select(MEMBER.ID)
                        .from(MEMBER)
                        .where(MEMBER.ID.eq(group.newcomer))
                        .forUpdate()
                        .fetch()
                    approving =
                        pool.submit<Int> {
                            approveChange(group.case.checker, group.case, change, mandate.second)
                                .andReturn()
                                .response.status
                        }
                    await().atMost(Duration.ofSeconds(WAIT_SECONDS)).until {
                        approving.isDone || waitingForSignatory()
                    }
                    assertFalse(approving.isDone, "The approval did not wait for the signatory")
                    // Fails at once if the approval already holds the change.
                    dsl
                        .select(MEMBER_REVISION.ID)
                        .from(MEMBER_REVISION)
                        .where(MEMBER_REVISION.ID.eq(UUID.fromString(change)))
                        .forUpdate()
                        .noWait()
                        .fetchSingle()
                }
                assertEquals(200, approving.get(WAIT_SECONDS, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
        }

        private fun waitingForSignatory(): Boolean =
            database.ownerDsl
                .fetch(
                    "SELECT 1 FROM pg_catalog.pg_stat_activity " +
                        "WHERE datname = pg_catalog.current_database() " +
                        "AND wait_event_type = 'Lock' AND query ILIKE ?",
                    "select%member%for share%",
                ).isNotEmpty

        private inner class Group(
            val case: Case,
            val holders: List<UUID>,
            val newcomer: UUID,
        )

        /** An ACTIVE group that two ACTIVE individuals sign for, and a third who does not. */
        private fun group(): Group {
            val society = society()
            val people =
                (1..3).map { number ->
                    draft(society).also {
                        admitted(it, "M-$number-${it.toString().takeLast(8)}", "ACTIVE", null)
                    }
                }
            val member =
                captureId(
                    society.maker,
                    """{"member_type":"GROUP","home_branch_id":"${society.branch}",
                        "name":"Umoja Traders"}""",
                )
            val stated =
                people.take(2).joinToString(",") { """{"member_id":"$it","role":"Holder"}""" }
            mockMvc
                .put("${ApiPaths.MEMBERS}/$member/signatories") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":0,"mandate_rule":"ANY_TWO","signatories":[$stated]}"""
                    with(authentication(society.maker))
                }.expect(200)
            admitted(member, "M-G-${member.toString().takeLast(8)}", "ACTIVE", null)
            return Group(Case(society, member), people.take(2), people[2])
        }

        private fun proposeSignatories(
            group: Group,
            rule: String,
            vararg members: UUID,
        ): String =
            propose(
                group.case,
                "signatories" to
                    mapOf(
                        "mandate_rule" to rule,
                        "signatories" to
                            members.map { mapOf("member_id" to it, "role" to "Holder") },
                    ),
                "documents" to true,
            )

        private fun signatories(member: UUID): Set<UUID> =
            dsl
                .select(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID)
                .from(MEMBER_SIGNATORY)
                .where(MEMBER_SIGNATORY.MEMBER_ID.eq(member))
                .and(MEMBER_SIGNATORY.ENDED_AT.isNull)
                .fetch(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID)
                .filterNotNull()
                .toSet()
    }
