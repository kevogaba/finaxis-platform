package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.jobrunr.MatchStatementJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.MatchStatementJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadStatementJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.ReadStatementJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.springframework.context.ApplicationContext
import org.springframework.test.web.servlet.ResultActionsDsl
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/** The statement and exception routes, and the jobs behind them (#579). */
internal class StatementRequests(
    private val requests: PaymentRequests,
    private val context: ApplicationContext,
) {
    private val receipts = ReceiptRequests(requests)

    /**
     * Gives [receiver] an approved bank account whose statements are read; its id.
     * [changes] replace the fields of the account.
     */
    fun bank(
        receiver: Receiver,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        with(requests) {
            val profile =
                send(receiver.payer.maker(), ApiPaths.PAYMENT_FILE_PROFILES, PROFILE)
                    .expect(201)
                    .id()
            receipts.bank(receiver, "statement_profile_id" to profile, *changes)
        }

    /**
     * Has the maker upload a statement of [day] (today) and the day after with [lines], each
     * `reference;amount;type;member number;balance`, and runs the jobs that read and match it; its
     * id.
     */
    fun import(
        receiver: Receiver,
        account: UUID,
        vararg lines: String,
        day: LocalDate = receiver.payer.society.today,
    ): UUID =
        with(requests) {
            val file =
                (listOf("Ref;Amount;Type;Account;Balance;Date") + lines.map { "$it;$day" })
                    .joinToString("\n")
            val next = day.plusDays(1)
            val period = "period_from=${API.format(day)}&period_to=${API.format(next)}"
            val path = "${ApiPaths.SETTLEMENT_ACCOUNTS}/$account/statement-imports?$period"
            val id = upload(receiver.payer.maker(), path, file.toByteArray()).expect(201).id()
            context
                .getBean(ReadStatementJobRequestHandler::class.java)
                .run(ReadStatementJobRequest(receiver.tenant.id, id))
            match(receiver, id)
            id
        }

    /** Runs the job that matches the statement [id]. */
    fun match(
        receiver: Receiver,
        id: UUID,
    ) = context
        .getBean(MatchStatementJobRequestHandler::class.java)
        .run(MatchStatementJobRequest(receiver.tenant.id, id))

    /** The match status of each line of the statement [id], by its reference. */
    fun statuses(
        caller: Caller,
        id: UUID,
    ): Map<String, String> =
        with(requests) {
            get(caller, "${ApiPaths.STATEMENT_IMPORTS}/$id/lines")
                .expect(200)
                .required("items")
                .associate { it.text("reference") to it.text("match_status") }
        }

    /** The status of the statement [id]. */
    fun status(
        caller: Caller,
        id: UUID,
    ): String =
        with(requests) {
            get(caller, "${ApiPaths.STATEMENT_IMPORTS}/$id").expect(200).text("status")
        }

    /** The exceptions a list with [query] shows. */
    fun exceptions(
        caller: Caller,
        query: String = "status=OPEN",
    ): List<JsonNode> =
        with(requests) {
            get(caller, "${ApiPaths.RECONCILIATION_EXCEPTIONS}?$query")
                .expect(200)
                .required("items")
                .toList()
        }

    /** Has [caller] settle the exception [id] as [resolution]; [changes] add its fields. */
    fun resolve(
        caller: Caller,
        id: UUID,
        resolution: String,
        vararg changes: Pair<String, Any?>,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.RECONCILIATION_EXCEPTIONS}/$id/resolve",
            mapOf<String, Any?>("resolution" to resolution, "note" to NOTE) + changes,
        )

    companion object {
        /** The note of [resolve]. */
        const val NOTE = "The bank confirmed it by letter"

        private val API: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

        private val PROFILE: Map<String, Any?> =
            mapOf(
                "code" to "BANK_CSV",
                "name" to "Bank statement",
                "kind" to "STATEMENT",
                "format" to "CSV",
                "layout" to
                    mapOf(
                        "columns" to
                            listOf(
                                "BOOKED_DATE" to "Date",
                                "REFERENCE" to "Ref",
                                "AMOUNT" to "Amount",
                                "DIRECTION" to "Type",
                                "MEMBER_NUMBER" to "Account",
                                "BALANCE" to "Balance",
                            ).map { mapOf("meaning" to it.first, "header" to it.second) },
                        "delimiter" to "SEMICOLON",
                        "date_format" to "uuuu-MM-dd",
                        "direction" to "CODE",
                        "in_codes" to listOf("CR"),
                        "out_codes" to listOf("DR"),
                    ),
            )
    }
}

/** A line of a statement; [balance] is what the account holds after it. */
internal fun line(
    reference: String,
    amount: String,
    type: String = "CR",
    member: String = "",
    balance: String = "",
): String = "$reference;$amount;$type;$member;$balance"
