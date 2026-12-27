package com.finaxis.platform.payments.domain

import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/**
 * Reads an ISO 20022 `camt.053` statement (ADR 0067 M9). One entry is one line, a batched one too,
 * and only a booked entry counts. A finding's line is the number of the entry. No document type or
 * external entity is ever resolved: a file that has one is refused.
 */
internal class CamtStatementReader(
    private val currencyCode: String,
) {
    private val collector = LineCollector<StatementEntry>()
    private var entries = 0
    private var closing: BigDecimal? = null

    /** Everything [content] says. */
    fun read(content: ByteArray): StatementReading {
        try {
            val reader = factory().createXMLStreamReader(ByteArrayInputStream(content))
            var statements = 0
            while (reader.hasNext()) {
                val event = reader.next()
                if (event == XMLStreamConstants.DTD) StatementLines.unreadable()
                if (event != XMLStreamConstants.START_ELEMENT) continue
                if (reader.localName == "Stmt") statements++ else part(reader)
            }
            if (statements == 0) StatementLines.unreadable()
        } catch (_: XMLStreamException) {
            StatementLines.unreadable()
        }
        return collector.reading(closing)
    }

    private fun part(reader: XMLStreamReader) {
        when (reader.localName) {
            "Acct" -> collector.account(account(Element.read(reader)))
            "Bal" -> balance(Element.read(reader))
            "Ntry" -> entry(Element.read(reader))
        }
    }

    private fun entry(entry: Element) {
        entries++
        val line = entries
        collector.collect {
            val status = entry.text("Sts", "Cd") ?: entry.text("Sts")
            if (status != null && status != BOOKED) return@collect null
            val details = entry.all("NtryDtls").flatMap { it.all("TxDtls") }
            val amount = entry.first("Amt")
            if (amount?.currency != currencyCode) {
                StatementLines.refuse(line, StatementFindingCode.CURRENCY_OTHER)
            }
            val direction =
                direction(entry)
                    ?: StatementLines.refuse(line, StatementFindingCode.DIRECTION_INVALID)
            StatementLines.entry(
                line = line,
                bookedOn =
                    date(entry.first("BookgDt"), line)
                        ?: StatementLines.refuse(line, StatementFindingCode.DATE_INVALID),
                valueDate = date(entry.first("ValDt"), line),
                direction = direction,
                amount =
                    number(amount.text)
                        ?: StatementLines.refuse(line, StatementFindingCode.AMOUNT_INVALID),
                currencyCode = currencyCode,
                reference = entry.text("AcctSvcrRef") ?: endToEnd(details),
                text =
                    StatementText(
                        details = StatementLines.text(narrative(entry, details)),
                        counterparty = StatementLines.text(counterparty(details, direction)),
                    ),
            )
        }
    }

    private fun balance(balance: Element) {
        if (balance.text("Tp", "CdOrPrtry", "Cd") != CLOSING_BOOKED) return
        val amount = number(balance.text("Amt")) ?: return
        closing = if (direction(balance) == StatementDirection.OUT) amount.negate() else amount
    }

    private fun direction(element: Element): StatementDirection? =
        when (element.text("CdtDbtInd")) {
            "CRDT" -> StatementDirection.IN
            "DBIT" -> StatementDirection.OUT
            else -> null
        }

    private fun account(account: Element): String? =
        account.text("Id", "IBAN") ?: account.text("Id", "Othr", "Id")

    /** The day [element] states, null when there is no such element. */
    private fun date(
        element: Element?,
        line: Int,
    ): LocalDate? {
        if (element == null) return null
        val stated = element.text("Dt") ?: element.text("DtTm")
        return try {
            LocalDate.parse(stated.orEmpty().take(ISO_DATE_LENGTH))
        } catch (_: DateTimeException) {
            StatementLines.refuse(line, StatementFindingCode.DATE_INVALID)
        }
    }

    private fun number(text: String?): BigDecimal? =
        text?.takeIf { NUMBER.matches(it) }?.let(::BigDecimal)

    /** The payer's own reference, when the entry is one payment and its bank gave none. */
    private fun endToEnd(details: List<Element>): String? =
        details
            .singleOrNull()
            ?.text("Refs", "EndToEndId")
            ?.takeUnless { it == NOT_PROVIDED }

    private fun narrative(
        entry: Element,
        details: List<Element>,
    ): String? =
        (
            details.flatMap { it.all("RmtInf") }.flatMap { it.all("Ustrd") }.map { it.text } +
                listOfNotNull(entry.text("AddtlNtryInf"))
        ).filter { it.isNotEmpty() }
            .joinToString(" ")
            .takeIf { it.isNotEmpty() }

    /** The other side of a single payment: its debtor when received, its creditor when paid. */
    private fun counterparty(
        details: List<Element>,
        direction: StatementDirection,
    ): String? {
        val role = if (direction == StatementDirection.IN) "Dbtr" else "Cdtr"
        val party = details.singleOrNull()?.first("RltdPties")?.first(role)
        return party?.text("Nm") ?: party?.text("Pty", "Nm")
    }

    /** One element with its text and children; an entry is small, however long the file. */
    private class Element(
        val name: String,
        val currency: String?,
    ) {
        private val content = StringBuilder()
        private val children = ArrayList<Element>()

        val text: String
            get() = content.toString().trim()

        fun all(name: String): List<Element> = children.filter { it.name == name }

        fun first(name: String): Element? = children.firstOrNull { it.name == name }

        /** The text at the end of [path], null when there is none. */
        fun text(vararg path: String): String? =
            path
                .fold(this as Element?) { element, step -> element?.first(step) }
                ?.text
                ?.takeIf { it.isNotEmpty() }

        companion object {
            /** The element [reader] stands on, read to its end. */
            fun read(reader: XMLStreamReader): Element {
                val root = open(reader)
                val path = ArrayDeque(listOf(root))
                while (path.isNotEmpty()) {
                    when (reader.next()) {
                        XMLStreamConstants.START_ELEMENT -> {
                            val child = open(reader)
                            path.last().children += child
                            path.addLast(child)
                        }

                        XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                            path.last().content.append(reader.text)
                        }

                        XMLStreamConstants.END_ELEMENT -> {
                            path.removeLast()
                        }
                    }
                }
                return root
            }

            private fun open(reader: XMLStreamReader) =
                Element(reader.localName, reader.getAttributeValue(null, "Ccy"))
        }
    }

    private companion object {
        const val BOOKED = "BOOK"
        const val CLOSING_BOOKED = "CLBD"
        const val NOT_PROVIDED = "NOTPROVIDED"
        const val ISO_DATE_LENGTH = 10
        val NUMBER = Regex("[0-9]{1,17}(?:\\.[0-9]{1,6})?")

        fun factory(): XMLInputFactory =
            XMLInputFactory.newDefaultFactory().apply {
                setProperty(XMLInputFactory.SUPPORT_DTD, false)
                setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
                setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false)
            }
    }
}
