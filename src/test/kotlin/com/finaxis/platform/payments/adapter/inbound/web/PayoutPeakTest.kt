package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.payments.PayoutFixture
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequestHandler
import org.jooq.DSLContext
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import kotlin.test.assertEquals
import kotlin.time.measureTimedValue

/**
 * The largest payment file (#584): one batch of 2,000 payouts from its preparation to settled, each
 * step timed. All but the posting run inside a person's request, so they bound the size of a batch.
 *
 * The request limit is raised because the set-up saves each member's account through its route.
 *
 * **Not part of `test`, `check` or `qualityGate`**, as [CheckoffPeakTest].
 */
@Tag("peak")
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest(
    properties = [
        "finaxis.rate-limit.policies.tenant-command.capacity=100000",
        "finaxis.rate-limit.policies.tenant-command.refill-tokens=100000",
    ],
)
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PayoutPeakTest(
    mockMvc: MockMvc,
    codec: ApiJsonCodec,
    context: ApplicationContext,
    dsl: DSLContext,
    private val issuing: IssuePayoutBatchJobRequestHandler,
) {
    private val fixture = PayoutFixture(context, dsl)
    private val requests = PaymentRequests(mockMvc, codec)
    private val payouts = PayoutRequests(requests)

    @Test
    fun `the largest batch is paid in one file`(): Unit =
        with(requests) {
            val payer = fixture.payer()
            val bank = payouts.bank(payer)
            val tickets =
                List(PAYOUTS + 1) {
                    val member = fixture.member(payer, "M-$it")
                    payouts.account(payer, member)
                    fixture.owe(payer, member, "loan-$it", "10").payoutId
                }

            payouts.prepare(payer, bank, tickets).expect(400)
            val prepared = timed("prepare") { payouts.prepare(payer, bank).expect(201) }
            assertEquals(PAYOUTS.toString(), prepared.text("payout_count"))
            val batch = prepared.id()
            timed("approve") { payouts.batch(payer.checker(), batch, "approve").expect(200) }
            timed("posting") { issuing.run(IssuePayoutBatchJobRequest(payer.tenant.id, batch)) }
            timed("export") { payouts.batch(payer.maker(), batch, "export").expect(200) }
            val settled =
                timed("settle") { payouts.batch(payer.maker(), batch, "settle").expect(200) }
            assertEquals("SETTLED", settled.text("status"))
        }

    private fun <T> timed(
        name: String,
        step: () -> T,
    ): T {
        val (value, spent) = measureTimedValue(step)
        println("payout-peak $name: $PAYOUTS payouts in $spent")
        return value
    }

    private companion object {
        const val PAYOUTS = 2_000
    }
}
