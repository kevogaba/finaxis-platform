package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.application.dayend.PaymentsDayEndChecks
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.time.measureTimedValue

/**
 * Month-end check-off at twice the average volume (#584, SASRA 4.2.j): one employer's schedule,
 * its file and the crediting of every member, each step timed and the money added up at the end.
 *
 * **Not part of `test`, `check` or `qualityGate`.** `./gradlew checkoffPeak` runs it alone;
 * `docs/development/checkoff-peak-test.md` says how to choose the volume and read the result.
 */
@Tag("peak")
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class CheckoffPeakTest(
    mockMvc: MockMvc,
    codec: ApiJsonCodec,
    context: ApplicationContext,
    private val dsl: DSLContext,
    private val dayEnd: PaymentsDayEndChecks,
) {
    private val requests = PaymentRequests(mockMvc, codec)
    private val checkoff = CheckoffRequests(requests, context, dsl)

    @Test
    fun `twice the average month is credited to the last member, once`() {
        val members =
            Integer.getInteger("peak.members")
                ?: (2 * Integer.getInteger("peak.average-members", AVERAGE_MEMBERS))
        val at = checkoff.month()
        repeat(members) { checkoff.employee(at, payroll(it), OWED) }

        timed("schedule", members) { checkoff.schedule(at) }
        val lines = Array(members) { "${payroll(it)},$OWED" }
        val file = timed("file", members) { checkoff.remitted(at, *lines) }.id()
        val total = OWED.toBigDecimal() * members.toBigDecimal()
        val payment = checkoff.pay(at, total.toPlainString())
        timed("submitting", members) {
            with(requests) { checkoff.submit(at, file, payment).expect(200) }
        }
        val credited = timed("crediting", members) { checkoff.credit(at, file) }

        assertEquals("CREDITED", credited.text("status"))
        assertCredited(members, total, payment)
        checkoff.credit(at, file)
        assertCredited(members, total, payment)
        val open = timed("day-end", members) { dayEnd.of(at.receiver.tenant.id, at.today) }
        assertEquals(emptyList(), open.filter { it.blocking && it.open > 0 })
    }

    private fun assertCredited(
        members: Int,
        total: BigDecimal,
        payment: UUID,
    ) {
        val (count, amount) =
            dsl
                .select(DSL.count(), DSL.sum(RECEIPT.AMOUNT))
                .from(RECEIPT)
                .where(RECEIPT.PARENT_RECEIPT_ID.eq(payment))
                .and(RECEIPT.STATUS.eq("ALLOCATED"))
                .fetchSingle()
        assertEquals(members, count)
        assertEquals(0, amount.compareTo(total))
    }

    /** Runs [step] and prints how long it took for [members] members. */
    private fun <T> timed(
        name: String,
        members: Int,
        step: () -> T,
    ): T {
        val (value, spent) = measureTimedValue(step)
        val rate = members * MILLIS_PER_SECOND / spent.inWholeMilliseconds.coerceAtLeast(1)
        println("checkoff-peak $name: $members members in $spent, $rate a second")
        return value
    }

    private fun payroll(number: Int): String = "P" + number.toString().padStart(6, '0')

    private companion object {
        /** Members one employer pays for in an average month, unless the run says otherwise. */
        const val AVERAGE_MEMBERS = 2_500
        const val OWED = "100"
        const val MILLIS_PER_SECOND = 1_000L
    }
}
