package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.messaging.Recipient
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.application.kyc.KycReviewDaily
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The daily KYC work (#546): the reviews it opens and the reminders it asks for. */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class KycReviewDailyIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var daily: KycReviewDaily

        @Autowired private lateinit var recipients: RecipientDirectory

        @Test
        fun `a review is reminded once at each stage, also after days the job did not run`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val review = review(member)
            val version = reviewVersion(review)
            prefers(member, "sw")

            runOn(society, DUE.minusDays(31))
            assertEquals(emptyList(), sent(society, member))

            // The job did not run on the 30th day before.
            runOn(society, DUE.minusDays(25))
            runOn(society, DUE.minusDays(24))
            assertEquals(listOf(Sent(DUE_EVENT, review, "DUE_30")), sent(society, member))

            runOn(society, DUE.minusDays(7))
            runOn(society, DUE)
            runOn(society, DUE.plusDays(1))
            runOn(society, DUE.plusDays(40))

            assertEquals(
                listOf(
                    Sent(DUE_EVENT, review, "DUE_30"),
                    Sent(DUE_EVENT, review, "DUE_7"),
                    Sent(EXPIRED_EVENT, review, "EXPIRED"),
                ),
                sent(society, member),
            )
            assertEquals("EXPIRED", lastReminder(review))
            assertEquals(version, reviewVersion(review))
            assertEquals("16-01-2046", dueDate(society, member, review))
            assertNull(dueDate(society, member, society.tenant.id))
            assertEquals("sw", recipient(society, member, review)?.language)
        }

        @Test
        fun `a submitted review is not reminded, nor a suspended tenant`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            act(
                society.maker,
                member,
                "kyc-reviews/${review(member)}/submit",
                attempt = Attempt(reviewVersion(review(member))),
            ).expect(200)

            runOn(society, DUE.minusDays(5))
            assertEquals(emptyList(), sent(society, member))

            act(
                society.maker,
                member,
                "kyc-reviews/${review(member)}/withdraw",
                attempt = Attempt(reviewVersion(review(member))),
            ).expect(200)
            status(society, "SUSPENDED")
            runOn(society, DUE.minusDays(5))
            assertEquals(emptyList(), sent(society, member))

            status(society, "ACTIVE")
            runOn(society, DUE.minusDays(5))
            assertEquals(listOf("DUE_7"), sent(society, member).map { it.stage })
        }

        @Test
        fun `an expiring number and its scan are one reminder, with no interval at all`() {
            val society = society()
            val member = admitted(society)
            val identifier = identifierExpires(member, TODAY.plusDays(20))
            documentExpires(member, "ID_SCAN", TODAY.plusDays(20))

            runOn(society, TODAY)
            runOn(society, TODAY.plusDays(1))
            assertEquals(listOf(Sent(DUE_EVENT, identifier, "DUE_30")), sent(society, member))
            assertEquals("05-02-2045", dueDate(society, member, identifier))

            runOn(society, TODAY.plusDays(21))
            runOn(society, TODAY.plusDays(22))
            assertEquals(
                listOf("DUE_30", "EXPIRED"),
                sent(society, member).map { it.stage },
            )
        }

        @Test
        fun `a document of its own day is reminded, and an old expiry is left alone`() {
            val society = society()
            val member = admitted(society)
            val scan = documentExpires(member, "ID_SCAN", TODAY.plusDays(3))
            identifierExpires(member, TODAY.minusDays(31))

            runOn(society, TODAY)

            assertEquals(listOf(Sent(DUE_EVENT, scan, "DUE_7")), sent(society, member))
            assertEquals("19-01-2045", dueDate(society, member, scan))
        }

        @Test
        fun `the job opens the reviews of members who have none`() {
            val society = society()
            val member = admitted(society)
            runOn(society, TODAY)
            assertEquals(0, reviews(member))

            bind(society.tenant.id, society.rules, refreshMonths = 12)
            daily.run()
            daily.run()

            assertEquals(1, reviews(member))
            assertEquals(emptyList(), sent(society, member))
        }

        private data class Sent(
            val event: String,
            val subject: UUID,
            val stage: String,
        )

        private fun runOn(
            society: Society,
            date: LocalDate,
        ) {
            dateOnly(society.tenant.id, date)
            daily.run()
        }

        /** The KYC messages asked for, one a stage (the SMS row of the two channels). */
        private fun sent(
            society: Society,
            member: UUID,
        ): List<Sent> =
            dsl
                .selectFrom(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.ORGANISATION_ID.eq(society.tenant.id))
                .and(NOTIFICATION_DISPATCH.RECIPIENT_ID.eq(member))
                .and(NOTIFICATION_DISPATCH.EVENT_CODE.like("member.kyc.%"))
                .and(NOTIFICATION_DISPATCH.CHANNEL.eq("SMS"))
                .orderBy(NOTIFICATION_DISPATCH.ID)
                .fetch {
                    Sent(
                        checkNotNull(it.eventCode),
                        checkNotNull(it.subjectId),
                        checkNotNull(it.dedupeKey).split(":")[2],
                    )
                }

        private fun dueDate(
            society: Society,
            member: UUID,
            subject: UUID,
        ): String? = recipient(society, member, subject)?.values?.get("due_date")

        private fun recipient(
            society: Society,
            member: UUID,
            subject: UUID,
        ): Recipient? =
            TenantDataScope.within(society.tenant.id) {
                recipients.resolve(
                    RecipientQuery(
                        society.tenant.id,
                        RecipientKind.MEMBER,
                        member,
                        DUE_EVENT,
                        subject,
                    ),
                )
            }

        private fun prefers(
            member: UUID,
            language: String,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.PREFERRED_LANGUAGE, language)
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun admitted(society: Society): UUID {
            val member = approved(society)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        private fun status(
            society: Society,
            status: String,
        ) {
            database.ownerDsl
                .update(ORGANISATION)
                .set(ORGANISATION.STATUS, status)
                .where(ORGANISATION.ID.eq(society.tenant.id))
                .execute()
        }

        private fun identifierExpires(
            member: UUID,
            on: LocalDate,
        ): UUID =
            checkNotNull(
                dsl
                    .update(MEMBER_IDENTIFIER)
                    .set(MEMBER_IDENTIFIER.EXPIRES_ON, on)
                    .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                    .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq("NATIONAL_ID"))
                    .returning(MEMBER_IDENTIFIER.ID)
                    .fetchOne()
                    ?.id,
            )

        private fun documentExpires(
            member: UUID,
            type: String,
            on: LocalDate,
        ): UUID =
            checkNotNull(
                dsl
                    .update(MEMBER_DOCUMENT)
                    .set(MEMBER_DOCUMENT.EXPIRES_ON, on)
                    .where(MEMBER_DOCUMENT.MEMBER_ID.eq(member))
                    .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.eq(type))
                    .returning(MEMBER_DOCUMENT.ID)
                    .fetchOne()
                    ?.id,
            )

        private fun reviews(member: UUID): Int =
            dsl.fetchCount(KYC_REVIEW, KYC_REVIEW.MEMBER_ID.eq(member))

        private fun review(member: UUID): UUID =
            checkNotNull(
                dsl.fetchValue(KYC_REVIEW.ID, KYC_REVIEW.MEMBER_ID.eq(member)),
            )

        private fun reviewVersion(review: UUID): Long =
            checkNotNull(dsl.fetchValue(KYC_REVIEW.ROW_VERSION, KYC_REVIEW.ID.eq(review)))

        private fun lastReminder(review: UUID): String? =
            dsl.fetchValue(KYC_REVIEW.LAST_REMINDER, KYC_REVIEW.ID.eq(review))

        private companion object {
            const val DUE_EVENT = "member.kyc.due"
            const val EXPIRED_EVENT = "member.kyc.expired"
            val DUE: LocalDate = LocalDate.of(2046, 1, 16)
        }
    }
