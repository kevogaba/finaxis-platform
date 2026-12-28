package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.CheckoffRequests.Month
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Full-stack proof of how staff say who an employer did not pay for without a line id, and of what
 * a file adds up to while it is credited (#581).
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class CheckoffUnpaidApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val requests = PaymentRequests(mockMvc, codec)
        private val checkoff = CheckoffRequests(requests, context, dsl)

        @Test
        fun `who stays unpaid is named as the employer names them, or by difference`(): Unit =
            with(requests) {
                val at = checkoff.month()
                val asha = checkoff.employee(at, "0001", "100")
                checkoff.employee(at, "0002", "100")
                checkoff.employee(at, "0003", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100", "0002,60", "0003,150", "X9,30")
                val payment = checkoff.pay(at, "205")

                fun submit(
                    unpaid: List<Map<String, Any?>>,
                    vararg variances: String,
                ) = checkoff.act(
                    at.maker,
                    file.id(),
                    "submit",
                    mapOf(
                        "receipt_id" to payment,
                        "unpaid" to unpaid,
                        "unpaid_variances" to variances.toList(),
                    ),
                )
                val hers = mapOf("payroll_number" to "00 01", "amount" to "45")
                val line = checkoff.lines(at, file.id(), "?member_id=$asha").single().id()
                listOf(
                    mapOf("payroll_number" to "7777"),
                    mapOf("payroll_number" to "0001", "line_id" to line),
                    mapOf("amount" to "1"),
                    mapOf("line_id" to line),
                ).forEach { second ->
                    val refused = submit(listOf(hers, second)).expect(422)
                    assertEquals("payments.checkoff_unpaid_invalid", refused.text("code"))
                    assertTrue("unpaid[1]" in refused.toString(), "$refused")
                }
                val waits =
                    submit(listOf(hers, mapOf("payroll_number" to "x9")), "SHORT").expect(200)
                assertEquals("PENDING", waits.text("status"))
                assertEquals(listOf(payment), paidBy(at, at.employer))
                assertEquals(emptyList(), paidBy(at, UUID.randomUUID()))
                assertEquals("3", waits.text("unpaid_count"))
                assertEquals("135.00", waits.text("unpaid_amount"))
                assertEquals(
                    listOf(line),
                    checkoff.lines(at, file.id(), "?member_id=$asha&unpaid=true").map { it.id() },
                )
                assertEquals(1, checkoff.lines(at, file.id(), "?unpaid=false").size)

                checkoff.act(at.checker, file.id(), "approve").expect(200)
                assertEquals("2 to credit, 0 done", progress(at, file.id()))
                checkoff.credit(at, file.id())
                assertEquals("2 to credit, 2 done", progress(at, file.id()))
                assertEquals(
                    listOf(
                        "SHORT 1 100.00 100.00 45.00",
                        "EXCESS 1 100.00 150.00 0.00",
                        "STOPPED 1 100.00 60.00 60.00",
                        "UNKNOWN 1 0.00 30.00 30.00",
                    ),
                    summary(at, file.id()).required("totals").toList().map { row ->
                        listOf("variance", "people", "expected_amount", "amount", "unpaid_amount")
                            .joinToString(" ") { row.text(it) }
                    },
                )
            }

        @Test
        fun `a payroll number names whoever the file was read for`(): Unit =
            with(requests) {
                val at = checkoff.month()
                val asha = checkoff.employee(at, "0001", "100")
                val brian = checkoff.employee(at, "0002", "100")
                checkoff.schedule(at)
                val file = checkoff.remitted(at, "0001,100", "0002,100")
                checkoff.renumber(at, mapOf(asha to "0009", brian to "0001"))

                val submitted =
                    checkoff.act(
                        at.maker,
                        file.id(),
                        "submit",
                        mapOf(
                            "receipt_id" to checkoff.pay(at, "100"),
                            "unpaid" to listOf(mapOf("payroll_number" to "0001")),
                        ),
                    )
                submitted.expect(200)
                assertEquals(
                    listOf(asha.toString()),
                    checkoff.lines(at, file.id(), "?unpaid=true").map { it.text("member_id") },
                )
            }

        private fun summary(
            at: Month,
            id: UUID,
        ): JsonNode =
            with(requests) {
                get(at.maker, "${ApiPaths.CHECKOFF_REMITTANCES}/$id/summary").expect(200)
            }

        private fun progress(
            at: Month,
            id: UUID,
        ): String =
            summary(at, id).let {
                "${it.text("to_credit_count")} to credit, ${it.text("credited_count")} done"
            }

        /** The receipts listed for one employer. */
        private fun paidBy(
            at: Month,
            employer: UUID,
        ): List<UUID> =
            with(requests) {
                get(at.maker, "${ApiPaths.RECEIPTS}?employer_id=$employer")
                    .expect(200)
                    .required("items")
                    .toList()
                    .map { it.id() }
            }
    }
