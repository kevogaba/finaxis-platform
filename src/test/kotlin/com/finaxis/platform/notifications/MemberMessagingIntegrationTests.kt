package com.finaxis.platform.notifications

import com.finaxis.platform.TestcontainersConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_TEMPLATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.notifications.application.dispatch.DispatchOutcome
import com.finaxis.platform.notifications.application.dispatch.DispatchStatus
import com.finaxis.platform.notifications.application.dispatch.NotificationDispatchStore
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryReceipt
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsMessage
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsReceipt
import com.finaxis.platform.notifications.application.template.NotificationTemplateStore
import com.finaxis.platform.notifications.application.template.TemplateContent
import com.finaxis.platform.notifications.application.template.TemplateKey
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A member message from the request, through the outbox and JobRunr, to the gateways (#536). */
@Import(TestcontainersConfiguration::class)
@SpringBootTest(
    properties = [
        "jobrunr.background-job-server.enabled=true",
        "jobrunr.background-job-server.poll-interval-in-seconds=5",
        "jobrunr.dashboard.enabled=false",
        "finaxis.email.enabled=true",
    ],
)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@MockitoBean(types = [SmsGateway::class, EmailGateway::class])
@MockitoSpyBean(types = [RecipientDirectory::class])
class MemberMessagingIntegrationTests(
    private val messaging: MemberMessaging,
    private val transactions: TransactionTemplate,
    private val templates: NotificationTemplateStore,
    private val dsl: DSLContext,
    private val jdbc: JdbcClient,
    provisioning: OrganisationProvisioningService,
) {
    @Autowired
    private lateinit var dispatches: NotificationDispatchStore

    @Autowired
    private lateinit var sms: SmsGateway

    @Autowired
    private lateinit var email: EmailGateway

    @Autowired
    private lateinit var directory: RecipientDirectory

    private val tenants = TenantAdminOrganisationFixture(provisioning, dsl)

    @Test
    fun `a Kiswahili speaker is sent Kiswahili text by SMS and email, from their tenant only`() {
        val tenant = tenant()
        val other = tenant()
        templates.insertIfAbsent(
            TemplateKey(other, EVENT.code, NotificationChannel.SMS, "sw"),
            TemplateContent(null, "Another tenant's text", true),
            uuidV7(),
        )
        val member = uuidV7()
        val subject = uuidV7()
        // Matches only when the send hands the directory the request's subject.
        val query = RecipientQuery(tenant, RecipientKind.MEMBER, member, EVENT.code, subject)
        whenever(directory.resolve(query)) doReturn
            Recipient(
                "sw",
                mapOf("member_name" to "Asha", "member_number" to "M-1"),
                PHONE,
                ADDRESS,
            )
        whenever(sms.send(any())) doReturn SmsReceipt("ref-1")
        whenever(email.send(any())) doReturn EmailDeliveryReceipt("mail-1")

        repeat(2) { request(tenant, member, "admitted:$member", subject) }

        awaitStatuses(tenant, "SENT", "SENT")
        val text = argumentCaptor<SmsMessage>()
        verify(sms, times(1)).send(text.capture())
        assertEquals(PHONE, text.firstValue.phoneNumber)
        assertTrue("Ndugu Asha" in text.firstValue.text)
        val mail = argumentCaptor<EmailMessage>()
        verify(email, times(1)).send(mail.capture())
        assertEquals(ADDRESS, mail.firstValue.recipientEmail)
        assertTrue("Ndugu Asha" in checkNotNull(mail.firstValue.content).text)

        val owners =
            dsl
                .select(NOTIFICATION_TEMPLATE.ORGANISATION_ID, NOTIFICATION_DISPATCH.LANGUAGE)
                .from(NOTIFICATION_DISPATCH)
                .join(NOTIFICATION_TEMPLATE)
                .on(NOTIFICATION_TEMPLATE.ID.eq(NOTIFICATION_DISPATCH.TEMPLATE_ID))
                .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(tenant))
                .fetch()
        owners.forEach {
            assertNull(it.value1())
            assertEquals("sw", it.value2())
        }

        assertLateFailureLeavesSentRows(tenant)

        val stored =
            jdbc
                .sql(
                    "SELECT payload FROM platform_runtime.outbox_record UNION ALL " +
                        "SELECT jobasjson FROM platform_runtime.jobrunr_jobs",
                ).query(String::class.java)
                .list()
                .joinToString()
        assertFalse(PHONE in stored)
        assertFalse(ADDRESS in stored)
        assertFalse("Ndugu" in stored)
    }

    @Test
    fun `a member with no address yet is skipped`() {
        val fixture = MemberSchemaFixture(dsl)
        val organisation = fixture.organisation()
        val member = fixture.member(organisation, fixture.branch(organisation))

        request(organisation, member, "admitted:$member")

        awaitStatuses(organisation, "SKIPPED", "SKIPPED")
    }

    private fun assertLateFailureLeavesSentRows(organisationId: UUID) {
        fun states() =
            dsl
                .selectFrom(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(organisationId))
                .orderBy(NOTIFICATION_DISPATCH.ID)
                .fetch()

        val sent = states().map { Triple(it.status, it.attempts, it.failureCode) }
        states().forEach {
            dispatches.record(
                organisationId,
                checkNotNull(it.id),
                DispatchOutcome(DispatchStatus.FAILED, failureCode = "UNAVAILABLE"),
            )
        }
        assertEquals(sent, states().map { Triple(it.status, it.attempts, it.failureCode) })
    }

    private fun request(
        organisationId: UUID,
        member: UUID,
        dedupeKey: String,
        subject: UUID? = null,
    ) = transactions.executeWithoutResult {
        val kind = RecipientKind.MEMBER
        messaging.request(
            MemberMessage(organisationId, EVENT.code, kind, member, dedupeKey, subject),
        )
    }

    private fun awaitStatuses(
        organisationId: UUID,
        vararg expected: String,
    ) = await().atMost(60, TimeUnit.SECONDS).untilAsserted {
        assertEquals(
            expected.toList(),
            dsl
                .select(NOTIFICATION_DISPATCH.STATUS)
                .from(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(organisationId))
                .fetch(NOTIFICATION_DISPATCH.STATUS),
        )
    }

    private fun tenant(): UUID {
        val admin = tenants.createPlatformOperator("messaging-admin")
        return withRequestContext {
            tenants.createActiveOrganisation("messaging", admin, TenantMarket.TANZANIA)
        }
    }

    private companion object {
        val EVENT = NotificationEvent.MEMBER_ADMITTED
        const val PHONE = "+255700000002"
        const val ADDRESS = "asha@member.test"
    }
}
