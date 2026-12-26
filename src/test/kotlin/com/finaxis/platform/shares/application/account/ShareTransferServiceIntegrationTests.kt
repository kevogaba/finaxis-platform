package com.finaxis.platform.shares.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_TRANSFER
import com.finaxis.platform.member.MemberExits
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.MemberIndebtedness
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.application.product.ShareProductVersionStore
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The approval of a share transfer as a financial write (#556, ADR 0064 S12, S20): the journal,
 * both movements, both balances, the decision and the audit rows commit together or not at all.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // Everything the approval touches.
class ShareTransferServiceIntegrationTests(
    private val dsl: DSLContext,
    private val transfers: ShareTransferService,
    private val transactions: PostingTransactionBoundary,
    private val transactionManager: PlatformTransactionManager,
    private val regulations: RegulatoryPolicy,
    private val bylaws: SocietyPolicy,
    private val reader: ShareAccountReader,
    private val versions: ShareProductVersionStore,
    private val exits: MemberExits,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = ShareAccountFixture(context, dsl, database)

    @Test
    fun `an approval commits whole or leaves nothing, and moves the shares once`() {
        val society = society()
        val giver = fixture.member(society, "M-0001")
        val receiver = fixture.member(society, "M-0002")
        fixture.contribute(society, giver, "1500")
        val (asker, checker) = officer(society) to officer(society)
        val asked = request(society, asker, giver, receiver)

        fixture.asOfficer(society, checker, society.branch) {
            atomicity(society).assertRollsBackAtomically(IllegalStateException::class) {
                transfers.approve(ShareActor(checker, society.id), asked.id, MINUTE)
                error("injected")
            }
        }
        assertEquals(0, moved(receiver).signum())

        fixture.asOfficer(society, checker, society.branch) {
            transactions.execute("share transfer test") {
                transfers.approve(ShareActor(checker, society.id), asked.id, MINUTE)
            }
        }
        val again =
            assertFailsWith<ConflictException> {
                fixture.asOfficer(society, checker, society.branch) {
                    transactions.execute("share transfer test") {
                        transfers.approve(ShareActor(checker, society.id), asked.id, MINUTE)
                    }
                }
            }
        assertEquals("shares.transfer_not_pending", again.code)
        assertEquals(0, moved(receiver).compareTo(AMOUNT))
        assertEquals(0, moved(giver).compareTo(BigDecimal("1000")))
    }

    @Test
    fun `a member who owes the society transfers nothing`() {
        val society = society()
        val giver = fixture.member(society, "M-0001")
        fixture.contribute(society, giver, "1500")
        val today = society.tenant.today
        val id = dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(giver)).id!!
        val account = checkNotNull(reader.account(society.id, id, null))
        val terms =
            versions
                .inForce(society.id, setOf(society.product), today)
                .values
                .single()
                .terms

        fun rules(vararg lenders: MemberIndebtedness) =
            ShareTransferRules(regulations, bylaws, exits, lenders.toList())
        val refusal =
            assertFailsWith<ConflictException> {
                rules({ _, _ -> false }, { _, member -> member == giver })
                    .requireAllowed(account, terms, today)
            }

        assertEquals("shares.member_indebted", refusal.code)
        assertEquals(0L, rules({ _, _ -> false }).requireAllowed(account, terms, today))
    }

    private fun society() =
        fixture.society(
            PackFlags(maxOwnership = "100", transferAllowed = true, minHoldingMonths = 0),
        )

    private fun officer(society: Society): UUID =
        fixture.officer(
            society.id,
            SharePermissions.TRANSFER_REQUEST,
            SharePermissions.TRANSFER_APPROVE,
        )

    private fun request(
        society: Society,
        asker: UUID,
        giver: UUID,
        receiver: UUID,
    ): ShareTransfer {
        val command =
            RequestShareTransferCommand(
                actor = ShareActor(asker, society.id),
                fromAccountId =
                    dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(giver)).id!!,
                toMemberId = receiver,
                amount = AMOUNT,
                reason = "Asked in writing",
            )
        return fixture.asOfficer(society, asker, society.branch) {
            transactions.execute("share transfer test") { transfers.request(command) }
        }
    }

    private fun moved(member: UUID): BigDecimal =
        dsl
            .select(DSL.coalesce(DSL.sum(SHARE_BALANCE.PAID_AMOUNT), BigDecimal.ZERO))
            .from(SHARE_BALANCE)
            .join(SHARE_ACCOUNT)
            .on(SHARE_ACCOUNT.ID.eq(SHARE_BALANCE.SHARE_ACCOUNT_ID))
            .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
            .fetchSingle()
            .value1()

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("share_account") {
                    val own = SHARE_ACCOUNT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(SHARE_ACCOUNT, own).toLong()
                },
                AtomicityProbe("share_movement") {
                    val own = SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(SHARE_MOVEMENT, own).toLong()
                },
                AtomicityProbe("share_transfer") {
                    val approved =
                        SHARE_TRANSFER.ORGANISATION_ID
                            .eq(society.id)
                            .and(SHARE_TRANSFER.STATUS.eq("APPROVED"))
                    it.fetchCount(SHARE_TRANSFER, approved).toLong()
                },
                AtomicityProbe("audit_event") {
                    val own =
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society.id)
                            .and(AUDIT_EVENT.ACTION.eq("share_transfer.approve"))
                    it.fetchCount(AUDIT_EVENT, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private companion object {
        val AMOUNT = BigDecimal("500")
        val MINUTE = CommitteeMinute("MC/2026/11", LocalDate.parse("2093-05-30"))
    }
}
