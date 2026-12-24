package com.finaxis.platform.iam.application.bootstrap

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorOutcome.ALREADY_PROVISIONED
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorOutcome.PROVISIONED
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorOutcome.ROLE_UNAVAILABLE
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorOutcome.SUBJECT_ALREADY_KNOWN
import com.finaxis.platform.iam.application.bootstrap.FirstPlatformAdministratorOutcome.UNCHANGED
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rules of [FirstPlatformAdministratorService] (#719) on a database of their own, as the
 * application role. A case runs inside a transaction that is rolled back, so each starts with no
 * platform administrator; the cases that must commit (concurrency, a failing audit write) remove
 * what they created.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest(properties = ["finaxis.test.database=first-platform-administrators"])
@Suppress("LargeClass", "TooManyFunctions")
class FirstPlatformAdministratorProvisioningIntegrationTests
    @Autowired
    constructor(
        private val service: FirstPlatformAdministratorService,
        private val dsl: DSLContext,
        private val database: IsolatedPostgresDatabase,
        private val transactions: PlatformTransactionManager,
    ) {
        @MockitoSpyBean
        private lateinit var auditRepository: AuditEventRepository

        private val pool = Executors.newFixedThreadPool(2)

        @AfterEach
        fun removeProvisionedAccounts() {
            pool.shutdownNow()
            val owner = database.ownerDsl
            val users = "SELECT id FROM user_account WHERE username LIKE 'platform-admin-%'"
            owner.execute("DELETE FROM user_role_assignment WHERE user_id IN ($users)")
            owner.execute(
                "DELETE FROM user_organisation_membership_transition_log WHERE entity_id IN " +
                    "(SELECT id FROM user_organisation_membership WHERE user_id IN ($users))",
            )
            owner.execute("DELETE FROM user_organisation_membership WHERE user_id IN ($users)")
            owner.execute("DELETE FROM keycloak_identity_link WHERE user_id IN ($users)")
            owner.execute("DELETE FROM user_account WHERE username LIKE 'platform-admin-%'")
        }

        @Test
        fun `each identity gets one account, link, numbered membership, grant and audit row`() =
            rolledBack {
                val subjects = listOf(subject(), subject())
                val numberBefore = memberCounter()
                val outboxBefore = count("SELECT COUNT(*) FROM outbox_record")

                val result = provision(subjects)

                assertEquals(PROVISIONED, result.outcome)
                assertEquals(2, result.createdUserIds.size)
                result.createdUserIds.zip(subjects).forEach { (user, subject) ->
                    assertNewAdministrator(user, subject)
                }
                assertEquals(numberBefore + 2, memberCounter())
                assertEquals(outboxBefore, count("SELECT COUNT(*) FROM outbox_record"))
            }

        @Test
        fun `a settled administrator makes the setting change nothing`() =
            rolledBack {
                seedAdministrator()
                val before = footprint()

                val result = provision(listOf(subject()))

                assertEquals(ALREADY_PROVISIONED, result.outcome)
                assertEquals(before, footprint())
            }

        @Test
        fun `a second run creates nothing more`() =
            rolledBack {
                val subjects = listOf(subject(), subject())
                provision(subjects)
                val before = footprint()

                val again = provision(subjects)

                assertEquals(UNCHANGED, again.outcome)
                assertEquals(before, footprint())
            }

        @Test
        fun `a corrected subject withdraws the unused grant and refuses it afterwards`() =
            rolledBack {
                val kept = subject()
                val typo = subject()
                val right = subject()
                val (_, mistaken) = provision(listOf(kept, typo)).createdUserIds

                val result = provision(listOf(kept, right))

                assertEquals(PROVISIONED, result.outcome)
                assertEquals(listOf(mistaken), result.withdrawnUserIds)
                assertEquals(1, result.createdUserIds.size)
                assertEquals("REVOKED", membershipStatus(mistaken))
                assertEquals(0, activeAssignments(mistaken))
                assertEquals("INVITED", userStatus(mistaken))
                assertEquals(
                    listOf("SYSTEM"),
                    auditActors(mistaken, "platform_administrator.withdraw_unclaimed"),
                )

                val again = provision(listOf(kept, typo))
                assertEquals(SUBJECT_ALREADY_KNOWN, again.outcome)
                assertEquals(listOf(mistaken), again.knownUserIds)
                assertEquals("REVOKED", membershipStatus(mistaken))
            }

        /** An account the application already knows, in each way it can know it. */
        enum class Known {
            SUSPENDED,
            DEACTIVATED,
            UNLINKED,
            TENANT_USER,
            INVITED_BY_A_PERSON,
        }

        @ParameterizedTest
        @EnumSource(Known::class)
        fun `a known subject is refused and nothing is written`(known: Known) =
            rolledBack {
                val subject = subject()
                val user =
                    when (known) {
                        Known.SUSPENDED -> {
                            seedUser("SUSPENDED", subject)
                        }

                        Known.DEACTIVATED -> {
                            seedUser("DEACTIVATED", subject)
                        }

                        Known.UNLINKED -> {
                            seedUser("ACTIVE", subject, unlinked = true)
                        }

                        Known.TENANT_USER -> {
                            seedUser("ACTIVE", subject)
                        }

                        Known.INVITED_BY_A_PERSON -> {
                            seedAdministrator(
                                userStatus = "INVITED",
                                subject = subject,
                                assignedBy = uuidV7(),
                            )
                        }
                    }
                val before = footprint()

                val result = provision(listOf(subject(), subject))

                assertEquals(SUBJECT_ALREADY_KNOWN, result.outcome)
                assertEquals(listOf(user), result.knownUserIds)
                assertEquals(before, footprint())
                assertEquals(
                    listOf("DENIED:HIGH:SUBJECT_ALREADY_KNOWN"),
                    refusals(user),
                )
            }

        @Test
        fun `a bootstrap identity is refused`() =
            rolledBack {
                val bootstrap =
                    dsl
                        .fetchSingle(
                            "SELECT subject FROM keycloak_identity_link WHERE user_id = ?",
                            LOCAL_ADMIN,
                        ).get(0, String::class.java)
                val before = footprint()

                val result = provision(listOf(bootstrap))

                assertEquals(SUBJECT_ALREADY_KNOWN, result.outcome)
                assertEquals(before, footprint())
            }

        /** A holder of platform authority that must not count as an administrator. */
        enum class NotSettled {
            SUSPENDED_USER,
            SUSPENDED_MEMBERSHIP,
            REVOKED_ASSIGNMENT,
            UNLINKED,
            PLATFORM_SUPPORT,
            BOOTSTRAP_USER,
        }

        @ParameterizedTest
        @EnumSource(NotSettled::class)
        fun `an administrator who cannot act does not count`(case: NotSettled) =
            rolledBack {
                when (case) {
                    NotSettled.SUSPENDED_USER -> {
                        seedAdministrator(userStatus = "SUSPENDED")
                    }

                    NotSettled.SUSPENDED_MEMBERSHIP -> {
                        seedAdministrator(membershipStatus = "SUSPENDED")
                    }

                    NotSettled.REVOKED_ASSIGNMENT -> {
                        seedAdministrator(assignmentStatus = "REVOKED")
                    }

                    NotSettled.UNLINKED -> {
                        seedAdministrator(unlinked = true)
                    }

                    NotSettled.PLATFORM_SUPPORT -> {
                        seedAdministrator(role = PLATFORM_SUPPORT)
                    }

                    NotSettled.BOOTSTRAP_USER -> {
                        grantPlatform(LOCAL_ADMIN)
                    }
                }

                val result = provision(listOf(subject()))

                assertEquals(PROVISIONED, result.outcome)
                assertEquals(1, result.createdUserIds.size)
                assertTrue(result.withdrawnUserIds.isEmpty())
            }

        @Test
        fun `a role that is not active grants nothing`() =
            rolledBack {
                dsl.execute("UPDATE role SET status = 'DISABLED' WHERE id = ?", SUPER_ADMIN)
                val before = footprint()

                assertEquals(ROLE_UNAVAILABLE, provision(listOf(subject())).outcome)
                assertEquals(before, footprint())
            }

        @Test
        fun `no audit row holds a subject, an email, a username or a name`() =
            rolledBack {
                val first = subject()
                val typo = subject()
                val created = provision(listOf(first)).createdUserIds.single()
                provision(listOf(typo))
                provision(listOf(first))

                val rows =
                    dsl
                        .fetch(
                            "SELECT row_to_json(a)::text FROM audit_event a " +
                                "WHERE a.action LIKE 'platform_administrator.%' " +
                                "OR a.action = 'membership.revoke'",
                        ).map { it.get(0, String::class.java) }
                assertTrue(rows.any { "$created" in it })
                val forbidden =
                    listOf(first, typo, "@first-administrator", "platform-admin-") +
                        "Platform Administrator\""
                rows.forEach { row ->
                    forbidden.forEach { assertFalse(it in row, "$it in $row") }
                }
            }

        @Test
        fun `a failing audit write leaves nothing behind`() {
            doThrow(DataIntegrityViolationException("audit refused"))
                .whenever(auditRepository)
                .save(any())
            val before = footprint()

            assertFailsWith<DataIntegrityViolationException> { provision(listOf(subject())) }

            assertEquals(before, footprint())
        }

        @Test
        fun `a concurrent start waits and creates nothing more`() {
            val subjects = listOf(subject())
            val before = count(USERS)
            val provisioned = CountDownLatch(1)
            val release = CountDownLatch(1)
            val first =
                submit {
                    TransactionTemplate(transactions).execute {
                        provision(subjects).also {
                            provisioned.countDown()
                            check(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                }
            check(provisioned.await(WAIT_SECONDS, TimeUnit.SECONDS))

            val second = submit { provision(subjects) }
            awaitLockWaiter(second)
            release.countDown()

            assertEquals(PROVISIONED, first.get(WAIT_SECONDS, TimeUnit.SECONDS)?.outcome)
            assertEquals(UNCHANGED, second.get(WAIT_SECONDS, TimeUnit.SECONDS).outcome)
            assertEquals(before + 1, count(USERS))
            val user = first.get()!!.createdUserIds.single()
            assertEquals(1, auditActors(user, "platform_administrator.provision_first").size)
        }

        @Test
        fun `a first sign-in under way is waited for, not withdrawn`() {
            val claimant = provision(listOf(subject())).createdUserIds.single()
            val signedIn = CountDownLatch(1)
            val release = CountDownLatch(1)
            val signIn =
                submit {
                    TransactionTemplate(transactions).execute {
                        dsl.execute(
                            "UPDATE user_account SET status = 'ACTIVE' WHERE id = ?",
                            claimant,
                        )
                        signedIn.countDown()
                        check(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            check(signedIn.await(WAIT_SECONDS, TimeUnit.SECONDS))

            val correction = submit { provision(listOf(subject())) }
            awaitLockWaiter(correction)
            release.countDown()
            signIn.get(WAIT_SECONDS, TimeUnit.SECONDS)

            assertEquals(
                ALREADY_PROVISIONED,
                correction.get(WAIT_SECONDS, TimeUnit.SECONDS).outcome,
            )
            assertEquals("ACTIVE", membershipStatus(claimant))
        }

        private fun provision(subjects: List<String>) =
            service.provision(FirstPlatformAdministratorRequest(subjects, ISSUER, "finaxis"))

        private fun rolledBack(case: () -> Unit) {
            TransactionTemplate(transactions).executeWithoutResult { status ->
                status.setRollbackOnly()
                case()
            }
        }

        private fun <T> submit(act: () -> T): Future<T> = pool.submit(Callable { act() })

        private fun awaitLockWaiter(act: Future<*>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            val sql =
                "select 1 from pg_catalog.pg_stat_activity " +
                    "where datname = pg_catalog.current_database() and wait_event_type = 'Lock'"
            while (database.ownerDsl.fetch(sql).isEmpty()) {
                check(!act.isDone) {
                    "finished without waiting: " + runCatching { act.get() }
                }
                check(System.nanoTime() < deadline) { "no session waits on a lock" }
                Thread.sleep(POLL_MILLIS)
            }
        }

        private fun assertNewAdministrator(
            user: UUID,
            subject: String,
        ) {
            val row =
                dsl.fetchSingle(
                    "SELECT u.status, u.username, u.email, u.display_name, l.subject, " +
                        "m.membership_status, m.membership_type, m.member_number IS NOT NULL, " +
                        "m.joined_at IS NOT NULL, a.role_id, a.scope_type, a.assigned_by " +
                        "FROM user_account u " +
                        "JOIN keycloak_identity_link l ON l.user_id = u.id " +
                        "JOIN user_organisation_membership m ON m.user_id = u.id " +
                        "JOIN user_role_assignment a ON a.user_id = u.id " +
                        "WHERE u.id = ? AND m.organisation_id = ? AND a.status = 'ACTIVE'",
                    user,
                    PlatformOrganisation.ID,
                )
            assertEquals(
                listOf(
                    "INVITED",
                    "platform-admin-$user",
                    "platform-admin-$user@first-administrator.invalid",
                    "Platform Administrator",
                    subject,
                    "ACTIVE",
                    "ADMIN",
                    true,
                    true,
                    SUPER_ADMIN,
                    "TENANT",
                    SystemActor.ID,
                ),
                row.intoList(),
            )
            val audit =
                dsl.fetchSingle(
                    "SELECT organisation_id, actor_type, outcome, severity, subject_user_id, " +
                        "metadata_jsonb ->> 'source', metadata_jsonb ->> 'issuer', " +
                        "(metadata_jsonb ->> 'membershipId') IS NOT NULL, " +
                        "(metadata_jsonb ->> 'roleAssignmentId') IS NOT NULL " +
                        "FROM audit_event WHERE entity_id = ? AND action = ?",
                    user,
                    "platform_administrator.provision_first",
                )
            assertEquals(
                listOf(
                    PlatformOrganisation.ID,
                    "SYSTEM",
                    "SUCCESS",
                    "HIGH",
                    user,
                    "startup_setting",
                    ISSUER,
                    true,
                    true,
                ),
                audit.intoList(),
            )
        }

        private fun seedUser(
            status: String,
            subject: String,
            unlinked: Boolean = false,
        ): UUID {
            val id = uuidV7()
            dsl.execute(
                "INSERT INTO user_account (id, username, email, display_name, status, " +
                    "created_at, updated_at) VALUES (?, ?, ?, 'Seeded', ?, NOW(), NOW())",
                id,
                "seeded-$id",
                "seeded-$id@example.test",
                status,
            )
            dsl.execute(
                "INSERT INTO keycloak_identity_link (user_id, subject, linked_at, " +
                    "unlinked_at, created_at, updated_at) VALUES (?, ?, NOW(), " +
                    "CASE WHEN ? THEN NOW() END, NOW(), NOW())",
                id,
                subject,
                unlinked,
            )
            return id
        }

        @Suppress("LongParameterList")
        private fun seedAdministrator(
            userStatus: String = "ACTIVE",
            membershipStatus: String = "ACTIVE",
            assignmentStatus: String = "ACTIVE",
            unlinked: Boolean = false,
            role: UUID = SUPER_ADMIN,
            subject: String = subject(),
            assignedBy: UUID = SystemActor.ID,
        ): UUID {
            val id = seedUser(userStatus, subject, unlinked)
            grantPlatform(id, membershipStatus, assignmentStatus, role, assignedBy)
            return id
        }

        private fun grantPlatform(
            user: UUID,
            membershipStatus: String = "ACTIVE",
            assignmentStatus: String = "ACTIVE",
            role: UUID = SUPER_ADMIN,
            assignedBy: UUID? = null,
        ) {
            dsl.execute(
                "INSERT INTO user_organisation_membership (organisation_id, user_id, " +
                    "membership_status, membership_type, member_number, created_at, " +
                    "updated_at) VALUES (?, ?, ?, 'ADMIN', ?, NOW(), NOW())",
                PlatformOrganisation.ID,
                user,
                membershipStatus,
                TestMemberNumbers.next(dsl, PlatformOrganisation.ID),
            )
            dsl.execute(
                "INSERT INTO user_role_assignment (organisation_id, user_id, role_id, " +
                    "scope_type, status, assigned_at, assigned_by, created_at, updated_at) " +
                    "VALUES (?, ?, ?, 'TENANT', ?, NOW(), ?, NOW(), NOW())",
                PlatformOrganisation.ID,
                user,
                role,
                assignmentStatus,
                assignedBy,
            )
        }

        private fun footprint(): List<Int> =
            listOf(
                count(USERS),
                count("SELECT COUNT(*) FROM keycloak_identity_link"),
                count("SELECT COUNT(*) FROM user_organisation_membership"),
                count(
                    "SELECT COUNT(*) FROM user_organisation_membership " +
                        "WHERE membership_status = 'REVOKED'",
                ),
                count("SELECT COUNT(*) FROM user_role_assignment"),
                count("SELECT COUNT(*) FROM user_role_assignment WHERE status = 'ACTIVE'"),
                memberCounter(),
            )

        private fun memberCounter(): Int =
            count(
                "SELECT COALESCE(MAX(next_value), 1) FROM reference_sequence " +
                    "WHERE sequence_code = 'MEMBER' AND organisation_id = " +
                    "'${PlatformOrganisation.ID}'",
            )

        private fun count(sql: String): Int = dsl.fetchSingle(sql).get(0, Int::class.java)

        private fun membershipStatus(user: UUID): String =
            text(
                "SELECT membership_status FROM user_organisation_membership WHERE user_id = ?",
                user,
            )

        private fun userStatus(user: UUID): String =
            text("SELECT status FROM user_account WHERE id = ?", user)

        private fun text(
            sql: String,
            user: UUID,
        ): String = dsl.fetchSingle(sql, user).get(0, String::class.java)

        private fun activeAssignments(user: UUID): Int =
            dsl
                .fetchSingle(
                    "SELECT COUNT(*) FROM user_role_assignment " +
                        "WHERE user_id = ? AND status = 'ACTIVE'",
                    user,
                ).get(0, Int::class.java)

        private fun auditActors(
            user: UUID,
            action: String,
        ): List<String> =
            dsl
                .fetch(
                    "SELECT actor_type FROM audit_event WHERE entity_id = ? AND action = ?",
                    user,
                    action,
                ).map { it.get(0, String::class.java) }

        private fun refusals(user: UUID): List<String> =
            dsl
                .fetch(
                    "SELECT outcome || ':' || severity || ':' || reason FROM audit_event " +
                        "WHERE subject_user_id = ? AND outcome = 'DENIED'",
                    user,
                ).map { it.get(0, String::class.java) }

        private fun subject(): String = UUID.randomUUID().toString()

        private companion object {
            const val ISSUER = "https://issuer.example.test/realms/finaxis"
            const val USERS = "SELECT COUNT(*) FROM user_account"
            const val WAIT_SECONDS = 20L
            const val POLL_MILLIS = 20L
            val SUPER_ADMIN: UUID = UUID.fromString("50000000-0000-0000-0000-000000000001")
            val PLATFORM_SUPPORT: UUID = UUID.fromString("50000000-0000-0000-0000-000000000002")
            val LOCAL_ADMIN: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        }
    }
