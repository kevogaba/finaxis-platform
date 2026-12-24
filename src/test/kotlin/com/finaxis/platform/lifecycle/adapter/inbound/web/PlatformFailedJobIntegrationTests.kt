package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.jayway.jsonpath.JsonPath
import org.jobrunr.jobs.lambdas.JobRequest
import org.jobrunr.jobs.lambdas.JobRequestHandler
import org.jobrunr.jobs.states.StateName
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.storage.StorageProvider
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `/platform/failed-jobs` (ADR 0063, decision 13): a platform operator finds the jobs whose
 * retries have ended and runs them again. Test contexts run no job worker, so a job stays in the
 * state a test puts it in.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PlatformFailedJobIntegrationTests(
    private val mockMvc: MockMvc,
    private val dsl: DSLContext,
    private val jobs: JobRequestScheduler,
    private val storage: StorageProvider,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a failed job is listed without its message and runs again once`() {
        val admin = operator()
        val job = failedJob()

        mockMvc
            .get("$BASE?size=100") { with(authentication(token(admin, VIEW))) }
            .andExpect {
                status { isOk() }
                jsonPath("$.items[?(@.id == '$job')].kind") { value("FailedJobProbe") }
                jsonPath("$.items[?(@.id == '$job')].failure") { value("IllegalStateException") }
                jsonPath("$.items[?(@.id == '$job')].failures") { value(1) }
            }

        post("$BASE/$job/rerun", REASON, token(admin, VIEW, RERUN))
            .andExpect { status { isAccepted() } }
        assertEquals(StateName.ENQUEUED, storage.getJobById(job).state)

        post("$BASE/$job/rerun", REASON, token(admin, VIEW, RERUN))
            .andExpect { status { isConflict() } }
        post("$BASE/${uuidV7()}/rerun", REASON, token(admin, VIEW, RERUN))
            .andExpect { status { isNotFound() } }
        assertEquals(1, audited(admin, RERUN), "only the re-run that happened is a re-run")
        // The refused requests rolled back; what was asked is still on record.
        assertEquals(3, audited(admin, RERUN_REQUESTED))
    }

    @Test
    fun `every failed job of a kind runs again`() {
        val admin = operator()
        // A kind of its own: the other tests leave failed jobs behind.
        val failed = List(2) { failedJob(BulkRerunProbeRequest()) }

        post(
            "$BASE/rerun",
            """{"kind":"BulkRerunProbe","reason":"Keycloak is back"}""",
            token(admin, VIEW, RERUN),
        ).andExpect {
            status { isOk() }
            jsonPath("$.requeued") { value(2) }
            jsonPath("$.more") { value(false) }
        }

        assertEquals(setOf(StateName.ENQUEUED), failed.map { storage.getJobById(it).state }.toSet())
        assertEquals("BulkRerunProbe", JsonPath.read(metadata(admin, RERUN_REQUESTED), "$.kind"))
        assertEquals("BulkRerunProbe", JsonPath.read(metadata(admin, RERUN), "$.kind"))
        assertEquals(2, JsonPath.read(metadata(admin, RERUN), "$.requeued"))
    }

    @Test
    fun `a caller without the permission is refused and nothing runs`() {
        val admin = operator()
        val stranger = seedUser()
        val job = failedJob()

        post("$BASE/$job/rerun", REASON, token(admin, VIEW)).andExpect { status { isForbidden() } }
        // The authority is claimed but the user holds no grant: the service names the code.
        post("$BASE/$job/rerun", REASON, token(stranger, VIEW, RERUN)).andExpect {
            status { isForbidden() }
            jsonPath("$.detail") { value("Missing permission: background_job.rerun.") }
        }
        mockMvc
            .get(BASE) { with(authentication(token(stranger, VIEW))) }
            .andExpect { status { isForbidden() } }
        post("$BASE/$job/rerun", REASON, token(admin, VIEW, RERUN, organisation = uuidV7()))
            .andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("platform_context_required") }
            }
        assertEquals(StateName.FAILED, storage.getJobById(job).state)
    }

    @Test
    fun `a reason is required`() {
        val job = failedJob()

        post("$BASE/$job/rerun", """{"reason":" "}""", token(operator(), VIEW, RERUN))
            .andExpect { status { isBadRequest() } }
        assertEquals(StateName.FAILED, storage.getJobById(job).state)
    }

    private fun failedJob(request: JobRequest = FailedJobProbeRequest()): UUID {
        val id = uuidV7()
        jobs.enqueue(id, request)
        val job = storage.getJobById(id)
        job.failed("probe failure", IllegalStateException("someone@example.test"))
        storage.save(job)
        return id
    }

    private fun operator(): UUID = seedUser().also(fixture::grantPlatformSuperAdmin)

    private fun metadata(
        actor: UUID,
        action: String,
    ): String? =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ACTOR_USER_ID.eq(actor).and(AUDIT_EVENT.ACTION.eq(action)))
            .fetchSingle()
            .value1()
            ?.data()

    private fun audited(
        actor: UUID,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ACTOR_USER_ID.eq(actor).and(AUDIT_EVENT.ACTION.eq(action)),
        )

    private fun post(
        path: String,
        body: String,
        token: AppPrincipalAuthenticationToken,
    ) = mockMvc.post(path) {
        contentType = MediaType.APPLICATION_JSON
        content = body
        with(authentication(token))
    }

    private fun seedUser(): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "failed-jobs-$id")
            .set(USER_ACCOUNT.EMAIL, "$id@failed-jobs.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Operator")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun token(
        userId: UUID,
        vararg permissions: String,
        organisation: UUID = PlatformOrganisation.ID,
    ) = AppPrincipalAuthenticationToken(
        AppPrincipal(
            userId = userId,
            keycloakSubject = "user-$userId",
            organisationId = organisation,
            membershipId = uuidV7(),
            email = "operator@failed-jobs.test",
            fullName = "Operator",
            permissions = permissions.toSet(),
        ),
    )

    private companion object {
        const val BASE = ApiPaths.PLATFORM_FAILED_JOBS
        const val VIEW = "background_job.view"
        const val RERUN = "background_job.rerun"
        const val RERUN_REQUESTED = "background_job.rerun_requested"
        const val REASON = """{"reason":"The cause is mended"}"""
    }
}

internal class FailedJobProbeRequest : JobRequest {
    override fun getJobRequestHandler() = FailedJobProbeJobRequestHandler::class.java
}

internal class FailedJobProbeJobRequestHandler : JobRequestHandler<FailedJobProbeRequest> {
    override fun run(jobRequest: FailedJobProbeRequest) = Unit
}

internal class BulkRerunProbeRequest : JobRequest {
    override fun getJobRequestHandler() = BulkRerunProbeJobRequestHandler::class.java
}

internal class BulkRerunProbeJobRequestHandler : JobRequestHandler<BulkRerunProbeRequest> {
    override fun run(jobRequest: BulkRerunProbeRequest) = Unit
}
