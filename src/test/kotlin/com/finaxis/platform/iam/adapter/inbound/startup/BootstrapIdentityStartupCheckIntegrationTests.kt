package com.finaxis.platform.iam.adapter.inbound.startup

import com.finaxis.platform.SharedTestContainers
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.adapter.outbound.persistence.JooqBootstrapIdentityStore
import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Import
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The bootstrap identity start-up check (#477) against a Flyway-migrated scratch database,
 * connected as the application login role (the pool's role in production). Each case starts an
 * [ApplicationContextRunner] holding only the check, its store, the properties and a [DSLContext],
 * so the database's own memberships decide the outcome.
 *
 * The scratch database holds the seeded `local.admin` (V3, `ACTIVE` in `FINAXIS-LOCAL`) and
 * `local.checker` (V4, `ACTIVE` in `FINAXIS-LOCAL`, membership `dddddddd-…-dddddddddd03`). A case
 * changes them as owner, and [restoreBootstrapState] puts every seeded row back after each case.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BootstrapIdentityStartupCheckIntegrationTests {
    private lateinit var scratch: IsolatedPostgresDatabase

    @BeforeAll
    fun migratedDatabase() {
        scratch = SharedTestContainers.newDatabase()
        val (user, password) = SharedTestContainers.superuser
        Flyway
            .configure()
            .configuration(
                mapOf(
                    "flyway.postgresql.transactional.lock" to "false",
                    "flyway.placeholders.app-role" to SharedTestContainers.APP_ROLE,
                ),
            ).dataSource(scratch.jdbcUrl, user, password)
            .locations("classpath:db/migration")
            .load()
            .migrate()
    }

    @AfterAll
    fun dropDatabase() = scratch.close()

    @AfterEach
    fun restoreBootstrapState() {
        scratch.ownerDsl.execute(
            "DELETE FROM public.user_organisation_membership " +
                "WHERE organisation_id = ? AND user_id = ?",
            PLATFORM,
            ADMIN,
        )
        scratch.ownerDsl.execute(
            "UPDATE public.user_organisation_membership SET membership_status = 'ACTIVE' " +
                "WHERE id IN (?, ?)",
            ADMIN_MEMBERSHIP,
            CHECKER_MEMBERSHIP,
        )
        scratch.ownerDsl.execute(
            "UPDATE public.user_account SET username = 'local.admin', status = 'ACTIVE' " +
                "WHERE id = ?",
            ADMIN,
        )
        scratch.ownerDsl.execute(
            "UPDATE public.user_account SET username = 'local.checker', status = 'ACTIVE' " +
                "WHERE id = ?",
            CHECKER,
        )
    }

    @Test
    fun `a fresh database refuses under FAIL and names both bootstrap identities`() {
        val message = messageOf(startWith("FAIL"))

        assertTrue("2 bootstrap identity membership(s) are ACTIVE" in message, message)
        assertTrue("local.admin in organisation $TENANT" in message, message)
        assertTrue("local.checker in organisation $TENANT" in message, message)
        assertTrue("bootstrap-identity-check=WARN or OFF" in message, message)
    }

    @Test
    fun `a fresh database starts under WARN`() {
        assertNull(startWith("WARN"))
    }

    @Test
    fun `a fresh database starts under OFF`() {
        assertNull(startWith("OFF"))
    }

    @Test
    fun `a revoked local admin membership leaves the checker and still refuses`() {
        scratch.ownerDsl.execute(
            "UPDATE public.user_organisation_membership SET membership_status = 'REVOKED' " +
                "WHERE id = ?",
            ADMIN_MEMBERSHIP,
        )

        val message = messageOf(startWith("FAIL"))

        assertTrue("1 bootstrap identity membership(s) are ACTIVE" in message, message)
        assertTrue("local.checker in organisation $TENANT" in message, message)
        assertFalse("local.admin" in message, message)
    }

    @Test
    fun `a revoked and a suspended membership start under FAIL`() {
        scratch.ownerDsl.execute(
            "UPDATE public.user_organisation_membership SET membership_status = 'REVOKED' " +
                "WHERE id = ?",
            ADMIN_MEMBERSHIP,
        )
        scratch.ownerDsl.execute(
            "UPDATE public.user_organisation_membership SET membership_status = 'SUSPENDED' " +
                "WHERE id = ?",
            CHECKER_MEMBERSHIP,
        )

        assertNull(startWith("FAIL"))
    }

    @Test
    fun `an ACTIVE membership in the PLATFORM organisation refuses and names it`() {
        scratch.ownerDsl.execute(
            "UPDATE public.user_organisation_membership SET membership_status = 'REVOKED' " +
                "WHERE id IN (?, ?)",
            ADMIN_MEMBERSHIP,
            CHECKER_MEMBERSHIP,
        )
        val membership = uuidV7()
        scratch.ownerDsl
            .execute(
                "INSERT INTO public.user_organisation_membership (id, organisation_id, user_id, " +
                    "membership_status, membership_type, joined_at, member_number, created_at, " +
                    "updated_at) VALUES (?, ?, ?, 'ACTIVE', 'ADMIN', NOW(), ?, NOW(), NOW())",
                membership,
                PLATFORM,
                ADMIN,
                TestMemberNumbers.next(scratch.ownerDsl, PLATFORM),
            )

        val message = messageOf(startWith("FAIL"))

        assertTrue("local.admin in organisation $PLATFORM" in message, message)
        assertFalse("local.checker" in message, message)
    }

    @Test
    fun `renamed and deactivated users with ACTIVE memberships still refuse`() {
        scratch.ownerDsl.execute(
            "UPDATE public.user_account SET username = 'retired.one', status = 'DEACTIVATED' " +
                "WHERE id = ?",
            ADMIN,
        )
        scratch.ownerDsl.execute(
            "UPDATE public.user_account SET username = 'retired.two', status = 'DEACTIVATED' " +
                "WHERE id = ?",
            CHECKER,
        )

        val message = messageOf(startWith("FAIL"))

        assertTrue("2 bootstrap identity membership(s) are ACTIVE" in message, message)
        assertFalse("retired.one" in message || "retired.two" in message, message)
    }

    /** Starts the check's context with `finaxis.security.bootstrap-identity-check=[mode]`. */
    private fun startWith(mode: String): Throwable? {
        var failure: Throwable? = null
        ApplicationContextRunner()
            .withUserConfiguration(BootstrapIdentityCheckOnly::class.java)
            .withBean(
                DSLContext::class.java,
                { DSL.using(scratchDataSource(), SQLDialect.POSTGRES) },
            ).withPropertyValues("finaxis.security.bootstrap-identity-check=$mode")
            .run { context -> failure = context.startupFailure }
        return failure
    }

    private fun scratchDataSource() =
        DriverManagerDataSource(scratch.jdbcUrl, scratch.username, scratch.password)

    private fun messageOf(failure: Throwable?): String =
        generateSequence(failure) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    private companion object {
        val TENANT: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val PLATFORM: UUID = UUID.fromString("00000000-0000-0000-0000-000000000000")
        val ADMIN: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val CHECKER: UUID = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddd01")
        val ADMIN_MEMBERSHIP: UUID = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val CHECKER_MEMBERSHIP: UUID = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddd03")
    }
}

/**
 * The check, its store, the properties and nothing else. Not a `@Configuration`: nested in the
 * test class it would replace the application, and top-level the component scan would find it.
 */
@EnableConfigurationProperties(BootstrapIdentityCheckProperties::class)
@Import(
    BootstrapIdentityStartupCheck::class,
    JooqBootstrapIdentityStore::class,
)
class BootstrapIdentityCheckOnly
