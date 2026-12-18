package com.finaxis.platform.regulatory.application.catalog

import com.fasterxml.jackson.databind.JsonNode
import java.time.DateTimeException
import java.time.MonthDay

/**
 * The MONTH_DAY rule (#506 decision I): a real day and month written `dd-MM`, never
 * `29-02`, so a fiscal year start cannot name a day that some years lack. Its dispatch lives in
 * [ParameterValueRules]; the other code and set types are in [IdentifierRules] and
 * [EnumValueRules].
 */
internal object CodeValueRules {
    private val MONTH_DAY_TEXT = Regex("[0-9]{2}-[0-9]{2}")
    private const val FEBRUARY = 2
    private const val LEAP_DAY = 29

    /** The canonical text of a MONTH_DAY value, or null when it is refused. */
    fun monthDay(value: JsonNode): String? {
        val text = value.textOrNull()?.takeIf { MONTH_DAY_TEXT.matches(it) } ?: return null
        val day = text.take(2).toInt()
        val month = text.substring(3).toInt()
        return text.takeIf { isRealMonthDay(month, day) }?.let { quotedText(it) }
    }

    /** The refusal text of a MONTH_DAY key. */
    const val MONTH_DAY_DESCRIPTION = "a real day and month written dd-MM, not 29-02"

    private fun isRealMonthDay(
        month: Int,
        day: Int,
    ): Boolean =
        try {
            MonthDay.of(month, day)
            !(month == FEBRUARY && day == LEAP_DAY)
        } catch (_: DateTimeException) {
            false
        }
}
