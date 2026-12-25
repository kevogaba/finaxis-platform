package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.MEMBER_REVISION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.change.MemberRevisionStore
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A signatory in the changes of others (#545, ADR 0062 P15): the access export holds their role
 * there, and an erasure blanks it and locks all it writes in one order.
 */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberChangeErasureApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberChangeApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var revisions: MemberRevisionStore

        @Test
        fun `an access export holds the subject's role in other members' changes and no more`() {
            val admitted = admittedMember()

            fun individual() = captureId(admitted.maker, Form(admitted.branch).capture())
            val subject = individual()
            val other = individual()

            fun proposeFor(
                group: UUID,
                vararg signing: Pair<UUID, String>,
            ) = propose(
                admitted,
                "signatories" to signatories(*signing),
                member = group,
                rowVersion = 0,
            ).expect(201).text("id")

            fun decide(
                group: UUID,
                change: String,
                token: AppPrincipalAuthenticationToken,
                verb: String,
                vararg body: Pair<String, Any?>,
            ) = send(
                token,
                "${ApiPaths.MEMBERS}/$group/changes/$change/$verb",
                json("row_version" to 0, *body),
            ).expect(200)

            val signedFor = group(admitted)
            signs(admitted.tenant.id, signedFor, subject)
            signs(admitted.tenant.id, signedFor, other)
            // Named on the old side only, by a rejected change.
            val removal = proposeFor(signedFor, other to "OtherRole")
            decide(signedFor, removal, admitted.checker, "reject", "reason" to "OtherReason")
            // On both sides, by a pending one.
            proposeFor(signedFor, other to "OtherRole", subject to "PendingRole")
            // On the new side only, by a withdrawn one.
            val never = group(admitted)
            val withdrawn = proposeFor(never, subject to "NeverRole", other to "OtherRole")
            decide(never, withdrawn, admitted.maker, "withdraw")
            // Names someone else only.
            proposeFor(group(admitted), other to "OtherRole")

            val officer = officer(admitted.tenant.id)
            val today = today(admitted.tenant.id)
            val access =
                open(officer, subject, "ACCESS", today, today.plusDays(10))
                    .expect(201)
                    .text("id")
            val export =
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$access/export").expect(200)

            val held = export.required("signatory_changes").toList()
            assertEquals(
                listOf(
                    listOf("$signedFor", "REJECTED", "Chairperson", null),
                    listOf("$signedFor", "PENDING", "Chairperson", "PendingRole"),
                    listOf("$never", "WITHDRAWN", null, "NeverRole"),
                ),
                held.map { entry ->
                    listOf("member_id", "status", "old_role", "new_role").map { name ->
                        entry.get(name)?.takeUnless { it.isNull }?.asString()
                    }
                },
            )
            assertTrue(export.required("changes").isEmpty)
            val text = export.toString()
            listOf("$other", "OtherRole", "OtherReason", "ANY_ONE").forEach {
                assertFalse(it in text, it)
            }
        }

        @Test
        fun `erasing a signatory blanks their role in other members' changes`() {
            val admitted = admittedMember()

            fun individual() = captureId(admitted.maker, Form(admitted.branch).capture())
            val erased = individual()
            val kept = individual()

            fun proposeFor(
                group: UUID,
                vararg signing: Pair<UUID, String>,
            ) = propose(
                admitted,
                "signatories" to signatories(*signing),
                member = group,
                rowVersion = 0,
            ).expect(201).text("id")

            fun read(
                group: UUID,
                change: String,
            ) = get(admitted.checker, "${ApiPaths.MEMBERS}/$group/changes/$change").expect(200)

            val signedFor = group(admitted)
            signs(admitted.tenant.id, signedFor, erased)
            signs(admitted.tenant.id, signedFor, kept)
            // Named on the old side only, by a rejected change.
            val removal = proposeFor(signedFor, kept to "KeptRole")
            send(
                admitted.checker,
                "${ApiPaths.MEMBERS}/$signedFor/changes/$removal/reject",
                json("row_version" to 0, "reason" to "No"),
            ).expect(200)
            val pending = proposeFor(signedFor, kept to "KeptRole", erased to "PendingRole")
            // Proposed and never admitted.
            val never = group(admitted)
            val proposed = proposeFor(never, erased to "NeverRole")

            retain(admitted.tenant, "5")
            val officer = officer(admitted.tenant.id)
            val today = today(admitted.tenant.id)
            admitted(erased, "M-${erased.toString().takeLast(8)}", "EXITED", today.minusYears(20))
            val erasure =
                open(officer, erased, "ERASURE", today, today.plusDays(10)).expect(201).text("id")
            approve(officer(admitted.tenant.id), erasure, confirmationFor(erasure)).expect(200)

            val changes =
                listOf(
                    read(signedFor, removal),
                    read(signedFor, pending),
                    read(never, proposed),
                )
            changes.forEach {
                val text = it.toString()
                listOf("PendingRole", "NeverRole").forEach { role ->
                    assertFalse(role in text, text)
                }
                assertTrue("[erased]" in text, text)
            }
            val removed = changes[0].required("values").required("signatories")
            assertEquals(
                setOf("[erased]", "Chairperson"),
                removed
                    .required("old")
                    .required("signatories")
                    .toList()
                    .map { it.text("role") }
                    .toSet(),
            )
            assertTrue("KeptRole" in changes[1].toString())
            assertEquals(1L, changes[1].required("row_version").asLong())
        }

        @Test
        fun `an erasure locks every change it writes, in id order, before writing any`() {
            val admitted = admittedMember()
            val group = group(admitted)
            // Older, so first in id order, and someone else's.
            val others =
                send(
                    admitted.maker,
                    "${ApiPaths.MEMBERS}/$group/changes",
                    json(
                        "row_version" to 0,
                        "signatories" to signatories(admitted.member to "Chairperson"),
                    ),
                )
            val named = UUID.fromString(others.expect(201).text("id"))
            val own =
                UUID.fromString(
                    propose(admitted, "preferred_language" to "sw").expect(201).text("id"),
                )
            val locked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val holder =
                    pool.submit {
                        transactions.execute {
                            lockRow(named)
                            locked.countDown()
                            release.await(WAIT, TimeUnit.SECONDS)
                        }
                    }
                assertTrue(locked.await(WAIT, TimeUnit.SECONDS))
                val erasing =
                    pool.submit {
                        transactions.execute {
                            TenantDataScope.within(admitted.tenant.id) {
                                revisions.erase(
                                    admitted.tenant.id,
                                    admitted.member,
                                    seedUser("change-eraser"),
                                )
                            }
                        }
                    }
                await().atMost(Duration.ofSeconds(WAIT)).until { waitsForAChange() }

                transactions.execute { lockRow(own, noWait = true) }

                release.countDown()
                holder.get(WAIT, TimeUnit.SECONDS)
                erasing.get(WAIT, TimeUnit.SECONDS)
                assertTrue(detail(admitted, own.toString()).expect(200).get("values").isNull)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }

        private fun lockRow(
            change: UUID,
            noWait: Boolean = false,
        ) {
            val query =
                dsl
                    .select(MEMBER_REVISION.ID)
                    .from(MEMBER_REVISION)
                    .where(MEMBER_REVISION.ID.eq(change))
                    .forUpdate()
            if (noWait) query.noWait().fetch() else query.fetch()
        }

        private fun waitsForAChange() =
            dsl
                .fetch(
                    "SELECT 1 FROM pg_catalog.pg_stat_activity " +
                        "WHERE datname = pg_catalog.current_database() " +
                        "AND wait_event_type = 'Lock' AND query ILIKE ?",
                    "select%member_revision%for update%",
                ).isNotEmpty
    }
