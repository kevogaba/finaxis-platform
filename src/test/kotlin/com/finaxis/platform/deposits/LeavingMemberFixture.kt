package com.finaxis.platform.deposits

import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.declaration.DeclareInterimCommand
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationDecisions
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationService
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Members of a [DepositAccountFixture] society who leave it (#600). */
internal class LeavingMemberFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    private val deposits: DepositAccountFixture,
) {
    private val members = MemberSchemaFixture(dsl)

    /** Records that [member] leaves, as the exit's routes leave it once its notice has ended. */
    fun leaving(
        society: Society,
        member: UUID,
        kind: MemberExitKind = MemberExitKind.VOLUNTARY,
        on: LocalDate = society.today,
    ): MemberExitFacts {
        val now = OffsetDateTime.now()
        deposits.setMemberStatus(member, "EXITING")
        val exit =
            dsl
                .insertInto(MEMBER_EXIT)
                .set(MEMBER_EXIT.ORGANISATION_ID, society.id)
                .set(MEMBER_EXIT.MEMBER_ID, member)
                .set(MEMBER_EXIT.EXIT_KIND, kind.name)
                .set(MEMBER_EXIT.NOTICE_GIVEN_ON, on)
                .set(MEMBER_EXIT.EFFECTIVE_ON, on)
                .set(MEMBER_EXIT.PREVIOUS_STATUS, "ACTIVE")
                .set(MEMBER_EXIT.STATUS, "REQUESTED")
                .set(MEMBER_EXIT.REQUESTED_BY, society.cashier)
                .set(MEMBER_EXIT.CREATED_AT, now)
                .set(MEMBER_EXIT.UPDATED_AT, now)
                .returning(MEMBER_EXIT.ID)
                .fetchSingle()
                .id!!
        return MemberExitFacts(society.id, member, exit, society.branch, kind, on, on)
    }

    /** A nominee of [member] who is to get [percent] of what they leave. */
    fun nominee(
        society: Society,
        member: UUID,
        percent: String,
    ): UUID =
        members.relatedParty(
            society.id,
            member,
            MemberSchemaFixture.Party(kind = "NOMINEE", percent = BigDecimal(percent)),
        )

    /** Approves [rate] a year, from [on], for members who leave before the year is declared. */
    fun interimRate(
        society: Society,
        rate: String,
        on: LocalDate = society.today,
    ) {
        val maker = person(society, DepositPermissions.BOSA_INTEREST_PREPARE)
        val checker = person(society, DepositPermissions.BOSA_INTEREST_APPROVE)
        withRequestContext {
            val declared =
                context.getBean(InterestDeclarationService::class.java).declareInterim(
                    maker,
                    BosaPolicy,
                    DeclareInterimCommand(society.bosa, BigDecimal(rate), on),
                )
            context
                .getBean(InterestDeclarationDecisions::class.java)
                .approve(checker, declared.id)
        }
    }

    private fun person(
        society: Society,
        code: String,
    ) = DepositActor(deposits.officer(society.id, code), society.id)
}
