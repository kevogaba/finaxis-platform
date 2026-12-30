package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.DepositOffsetRequest
import com.finaxis.platform.deposits.DepositOffsets
import com.finaxis.platform.deposits.adapter.outbound.persistence.JooqDepositPersonalData
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The deposit part of [MemberPrivacySweepIntegrationTests]: in a society of its own, a child's
 * savings account, a refused request to freeze it, a legal hold on it and a refused offset, each
 * with what a person typed about it.
 */
internal class PrivacySweepDeposits(
    private val context: ApplicationContext,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    private val mockMvc: MockMvc,
    private val apiJsonCodec: ApiJsonCodec,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** Drives the flows and returns what erases the member's deposits afterwards. */
    fun drive(): () -> Unit {
        val society = fixture.society()
        val product =
            fixture.product(society.tenant, SavingsPolicy, DepositProductType.CHILDREN, "KID")
        val member = fixture.member(society, "M-0001")
        val account =
            send(
                officer(society),
                ApiPaths.SAVINGS_ACCOUNTS,
                """{"member_id":"$member","savings_product_id":"$product","details":{
                    "name":"$ACCOUNT_NAME",
                    "child":{"name":"$CHILD_NAME","born_on":"$CHILD_BORN"}}}""",
                expected = 201,
            )
        val request =
            send(
                officer(society),
                "${ApiPaths.SAVINGS_ACCOUNTS}/$account/requests",
                """{"kind":"FREEZE","reason":"$REQUEST_REASON"}""",
                expected = 201,
            )
        send(
            officer(society),
            "${ApiPaths.SAVINGS_ACCOUNT_REQUESTS}/$request/reject",
            """{"reason":"$REQUEST_REFUSAL"}""",
        )
        val order =
            send(
                officer(society),
                "${ApiPaths.SAVINGS_ACCOUNTS}/$account/requests",
                """{"kind":"PLACE_HOLD","reason":"$REQUEST_REASON",
                    "legal_order":{"amount":"10.00","reference":"$LEGAL_ORDER"}}""",
                expected = 201,
            )
        send(officer(society), "${ApiPaths.SAVINGS_ACCOUNT_REQUESTS}/$order/approve", "")
        refusedOffset(society, member, UUID.fromString(account))
        return { erase(society, member) }
    }

    /** A loan that was to be paid from the account, asked for and refused. */
    private fun refusedOffset(
        society: Society,
        member: UUID,
        account: UUID,
    ) {
        fixture.credit(society, member, CreditTarget.Account(account), "100")
        val asker = fixture.officer(society.id, DepositPermissions.SAVINGS_OFFSET)
        val offset =
            fixture.posting(society, person = asker) {
                context.getBean(DepositOffsets::class.java).request(
                    DepositOffsetRequest(
                        organisationId = society.id,
                        actorId = asker,
                        depositAccountId = account,
                        obligationReference = "loan-1",
                        amount = BigDecimal.ONE,
                        noticeGivenOn = society.today,
                        reason = OFFSET_REASON,
                    ),
                )
            }
        send(
            officer(society),
            "${ApiPaths.SAVINGS_OFFSETS}/$offset/reject",
            """{"reason":"$OFFSET_REFUSAL"}""",
        )
    }

    private fun erase(
        society: Society,
        member: UUID,
    ) {
        val data = context.getBean(JooqDepositPersonalData::class.java)
        val transactions = context.getBean(PlatformTransactionManager::class.java)
        TransactionTemplate(transactions).executeWithoutResult {
            data.erase(society.id, member, society.cashier)
        }
    }

    private fun officer(society: Society): AppPrincipalAuthenticationToken {
        val codes =
            arrayOf(
                DepositPermissions.SAVINGS_MAINTAIN,
                DepositPermissions.SAVINGS_APPROVE,
                DepositPermissions.SAVINGS_OFFSET,
            )
        val person = fixture.officer(society.id, *codes)
        return AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = person,
                keycloakSubject = "subject-$person",
                organisationId = society.id,
                membershipId = uuidV7(),
                branchId = society.branch,
                email = "$person@deposits.test",
                fullName = "Deposit officer",
                permissions = codes.toSet(),
            ),
        )
    }

    /** Posts [body] and returns the id the route answers with. */
    private fun send(
        by: AppPrincipalAuthenticationToken,
        path: String,
        body: String,
        expected: Int = 200,
    ): String {
        val response =
            mockMvc
                .post(path) {
                    with(authentication(by))
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }.andReturn()
                .response
        assertEquals(expected, response.status, response.contentAsString)
        return apiJsonCodec.mapper
            .readTree(response.contentAsString)
            .required("id")
            .asString()
    }

    companion object {
        const val ACCOUNT_NAME = "Qzdepositfees"
        const val CHILD_NAME = "Qzdepositchild"
        const val CHILD_BORN = "17-03-2086"
        const val REQUEST_REASON = "Qzdepositorder"
        const val LEGAL_ORDER = "Qzdepositcourt"
        const val REQUEST_REFUSAL = "Qzdepositnoorder"
        const val OFFSET_REASON = "Qzdepositarrears"
        const val OFFSET_REFUSAL = "Qzdepositnooffset"
    }
}
