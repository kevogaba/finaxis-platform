package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareOffsetRequest
import com.finaxis.platform.shares.ShareOffsets
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.adapter.outbound.persistence.JooqSharePersonalData
import com.finaxis.platform.shares.domain.ShareOffsetKind
import com.finaxis.platform.shares.domain.SharePermissions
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
 * The share part of [MemberPrivacySweepIntegrationTests]: in a society of its own, a reversal, a
 * transfer and an offset of a member's shares, each with what a person typed about it.
 */
internal class PrivacySweepShares(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    private val mockMvc: MockMvc,
    private val apiJsonCodec: ApiJsonCodec,
) {
    private val fixture = ShareAccountFixture(context, dsl, database)

    /** Drives the flows and returns what erases the two members' shares afterwards. */
    fun drive(): () -> Unit {
        val society =
            fixture.society(
                PackFlags(
                    maxOwnership = "100",
                    transferAllowed = true,
                    minHoldingMonths = 0,
                    offsetNoticeDays = 0,
                ),
            )
        val product = fixture.product(society.tenant, "SEZ", seizable = true)
        val member = fixture.member(society, "M-0001")
        val receiver = fixture.member(society, "M-0002")
        fixture.switchReversals(society, on = true)
        val movements =
            List(2) {
                val receipt = fixture.contribute(society, member, "1500", product = product)
                dsl
                    .fetchSingle(
                        SHARE_MOVEMENT,
                        SHARE_MOVEMENT.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId),
                    ).id!!
            }
        val account = dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member)).id!!
        reversals(society, movements)
        transfers(society, account, receiver)
        offsets(society, account)
        return { erase(society.id, listOf(member, receiver), society.poster) }
    }

    private fun erase(
        organisation: UUID,
        members: List<UUID>,
        actor: UUID,
    ) {
        val data = context.getBean(JooqSharePersonalData::class.java)
        val transactions = context.getBean(PlatformTransactionManager::class.java)
        TransactionTemplate(transactions).executeWithoutResult {
            members.forEach { member -> data.erase(organisation, member, actor) }
        }
    }

    private fun reversals(
        society: ShareAccountFixture.Society,
        movements: List<UUID>,
    ) {
        val codes = arrayOf(SharePermissions.MOVEMENT_REVERSE, "journal.reverse")
        val (asker, checker) = officer(society, codes) to officer(society, codes)
        val ask = { movement: UUID, reason: String ->
            send(
                asker,
                "${ApiPaths.SHARE_MOVEMENTS}/$movement/reversals",
                """{"reason":"$reason"}""",
                expected = 201,
            )
        }
        val refused = ask(movements[0], SHARE_REVERSAL_REASON)
        send(
            checker,
            "${ApiPaths.SHARE_REVERSALS}/$refused/reject",
            """{"reason":"$SHARE_REVERSAL_REFUSAL"}""",
        )
        val approved = ask(movements[1], SHARE_REVERSED_REASON)
        send(checker, "${ApiPaths.SHARE_REVERSALS}/$approved/approve", "{}")
    }

    private fun transfers(
        society: ShareAccountFixture.Society,
        account: UUID,
        receiver: UUID,
    ) {
        val codes = arrayOf(SharePermissions.TRANSFER_REQUEST, SharePermissions.TRANSFER_APPROVE)
        val asked =
            send(
                officer(society, codes),
                ApiPaths.SHARE_TRANSFERS,
                """{"from_account_id":"$account","to_member_id":"$receiver",
                    "amount":"500","reason":"$SHARE_TRANSFER_REASON"}""",
                expected = 201,
            )
        send(
            officer(society, codes),
            "${ApiPaths.SHARE_TRANSFERS}/$asked/reject",
            """{"reason":"$SHARE_TRANSFER_REFUSAL"}""",
        )
    }

    private fun offsets(
        society: ShareAccountFixture.Society,
        account: UUID,
    ) {
        val codes = arrayOf(SharePermissions.OFFSET_REQUEST, SharePermissions.OFFSET_APPROVE)
        val asker = officer(society, codes).principal.userId
        val request =
            ShareOffsetRequest(
                organisationId = society.id,
                actorId = asker,
                shareAccountId = account,
                kind = ShareOffsetKind.DEFAULT_SEIZURE,
                loanReference = "LOAN-1",
                amount = BigDecimal("500"),
                noticeGivenOn = society.tenant.today,
                approvingOfficers = setOf(asker),
                reason = SHARE_OFFSET_REASON,
            )
        val offset =
            fixture.asOfficer(society, asker, society.branch) {
                context
                    .getBean(PostingTransactionBoundary::class.java)
                    .execute("privacy sweep offset") {
                        context.getBean(ShareOffsets::class.java).request(request)
                    }
            }
        send(
            officer(society, codes),
            "${ApiPaths.SHARE_OFFSETS}/$offset/reject",
            """{"reason":"$SHARE_OFFSET_REFUSAL"}""",
        )
    }

    private fun officer(
        society: ShareAccountFixture.Society,
        codes: Array<String>,
    ): AppPrincipalAuthenticationToken {
        val person = fixture.officer(society.id, *codes)
        return AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = person,
                keycloakSubject = "subject-$person",
                organisationId = society.id,
                membershipId = uuidV7(),
                branchId = society.branch,
                email = "$person@shares.test",
                fullName = "Share officer",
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
        const val SHARE_REVERSAL_REASON = "Qzsharewrongpayment"
        const val SHARE_REVERSAL_REFUSAL = "Qzsharekeepit"
        const val SHARE_REVERSED_REASON = "Qzsharetwice"
        const val SHARE_TRANSFER_REASON = "Qzsharegift"
        const val SHARE_TRANSFER_REFUSAL = "Qzsharenominute"
        const val SHARE_OFFSET_REASON = "Qzsharearrears"
        const val SHARE_OFFSET_REFUSAL = "Qzsharealreadypaid"
    }
}
