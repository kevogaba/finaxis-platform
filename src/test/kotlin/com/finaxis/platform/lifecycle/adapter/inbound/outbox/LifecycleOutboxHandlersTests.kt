package com.finaxis.platform.lifecycle.adapter.inbound.outbox

import com.finaxis.platform.common.dayend.DayLeftTask
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.transitions.OutboxEvent
import com.finaxis.platform.lifecycle.domain.ApplicationInviteRequested
import com.finaxis.platform.lifecycle.domain.BusinessDateLeft
import com.finaxis.platform.lifecycle.domain.InvitationEmailRequested
import com.finaxis.platform.lifecycle.domain.KeycloakProvisioningRequested
import com.finaxis.platform.lifecycle.domain.MembershipActivated
import com.finaxis.platform.lifecycle.domain.OrganisationActivated
import com.finaxis.platform.notifications.WelcomeEmails
import io.namastack.outbox.annotation.OutboxHandler
import org.jobrunr.jobs.mappers.JobMapper
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.storage.InMemoryStorageProvider
import org.jobrunr.utils.mapper.jackson3.Jackson3JsonMapper
import org.junit.jupiter.api.Test
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.TypeReference
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LifecycleOutboxHandlersTests {
    private val storage =
        InMemoryStorageProvider().apply { setJobMapper(JobMapper(Jackson3JsonMapper())) }
    private val welcomed = mutableListOf<List<Any>>()
    private val task =
        object : DayLeftTask {
            override val name = "count-the-day"

            override fun dayLeft(
                organisationId: UUID,
                businessDate: LocalDate,
            ) = Unit
        }
    private val handlers =
        LifecycleOutboxHandlers(
            JobRequestScheduler(storage, emptyList()),
            WelcomeEmails { organisationId, membershipId, userId, activatedAt ->
                welcomed += listOf(organisationId, membershipId, userId, activatedAt)
            },
            listOf(task),
        )
    private val organisationId = uuidV7()
    private val membershipId = uuidV7()
    private val userId = uuidV7()

    @Test
    fun `an event dispatched twice queues its job once`() {
        // What a process that dies between a handler and the record's completion leaves behind.
        repeat(2) {
            handlers.bootstrapAdministrator(OrganisationActivated(organisationId))
            handlers.provisionKeycloakUser(
                KeycloakProvisioningRequested(
                    organisationId,
                    membershipId,
                    userId,
                    actorId = uuidV7(),
                    dispatchKey = "provision",
                    generation = 1,
                ),
            )
            handlers.sendKeycloakInvitation(
                InvitationEmailRequested(organisationId, userId, "provision", attempt = 2),
            )
            handlers.sendApplicationInvite(
                ApplicationInviteRequested(organisationId, membershipId, userId, "invite", 1),
            )
            handlers.settleDayLeft(
                BusinessDateLeft(organisationId, LocalDate.of(2026, 7, 13)),
            )
        }

        // These ids are the names jobs already stored are found under: they must not change.
        listOf(
            "$organisationId:BOOTSTRAP",
            "provision",
            "provision:resend:2",
            "invite",
            "daily-balance:$organisationId:2026-07-13",
            "count-the-day:$organisationId:2026-07-13",
        ).forEach { storage.getJobById(deterministicJobId(it)) }
        assertEquals(6L, storage.jobStats.enqueued)
    }

    @Test
    fun `a later invitation email is a job of its own`() {
        handlers.sendKeycloakInvitation(InvitationEmailRequested(organisationId, userId, "k", 0))
        handlers.sendKeycloakInvitation(InvitationEmailRequested(organisationId, userId, "k", 1))

        assertEquals(2L, storage.jobStats.enqueued)
    }

    @Test
    fun `an activated member is welcomed for that activation`() {
        val activatedAt = Instant.parse("2026-07-13T10:15:30Z")

        handlers.welcomeMember(
            MembershipActivated(organisationId, membershipId, userId, activatedAt),
        )

        assertEquals(
            listOf(listOf<Any>(organisationId, membershipId, userId, activatedAt)),
            welcomed,
        )
    }

    @Test
    fun `every outbox event has one handler under a stable id`() {
        val ids =
            handlerMethods().associate { method ->
                method.parameterTypes.single() to
                    method.getAnnotation(OutboxHandler::class.java).id
            }

        // A stored record finds its handler by this id: renaming one strands what is waiting.
        assertEquals<Map<out Class<*>, String>>(
            mapOf(
                OrganisationActivated::class.java to "lifecycle.bootstrap-administrator",
                KeycloakProvisioningRequested::class.java to "lifecycle.provision-keycloak-user",
                InvitationEmailRequested::class.java to "lifecycle.send-keycloak-invitation",
                ApplicationInviteRequested::class.java to "lifecycle.send-application-invite",
                MembershipActivated::class.java to "lifecycle.welcome-member",
                BusinessDateLeft::class.java to "lifecycle.build-daily-balances",
            ),
            ids,
        )
    }

    @Test
    fun `an outbox event carries identifiers and nothing about a person`() {
        val allowed =
            setOf(
                UUID::class.java,
                Instant::class.java,
                LocalDate::class.java,
                Integer.TYPE,
            )

        eventTypes().forEach { type ->
            type.declaredFields.filterNot { it.isSynthetic }.forEach { field ->
                assertTrue(
                    field.type in allowed || field.name == "dispatchKey",
                    "${type.simpleName}.${field.name} is not an identifier",
                )
            }
        }
    }

    @Test
    fun `the native image can store and read back every event and call its handler`() {
        val hints =
            RuntimeHints().also { LifecycleOutboxHints().registerHints(it, javaClass.classLoader) }

        // Without these, serialization silently writes `{}` into outbox_record rather than failing.
        eventTypes().forEach {
            assertTrue(
                RuntimeHintsPredicates
                    .reflection()
                    .onType(TypeReference.of(it))
                    .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
                    .test(hints),
                "expected ${it.name} to be registered with its constructors",
            )
        }
        handlerMethods().forEach {
            assertTrue(
                RuntimeHintsPredicates.reflection().onMethodInvocation(it).test(hints),
                "expected ${it.name} to be registered for invocation",
            )
        }
    }

    private fun handlerMethods() =
        LifecycleOutboxHandlers::class.java.declaredMethods.filter {
            it.isAnnotationPresent(OutboxHandler::class.java)
        }

    private fun eventTypes() =
        handlerMethods()
            .map { it.parameterTypes.single() }
            .onEach { assertTrue(OutboxEvent::class.java.isAssignableFrom(it), it.name) }
}
