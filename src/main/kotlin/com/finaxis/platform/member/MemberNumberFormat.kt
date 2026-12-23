package com.finaxis.platform.member

import com.finaxis.platform.common.application.InvalidOperationException

/**
 * How one tenant writes a member number (ADR 0062 P7): `prefix`, then `branchCode` and a hyphen
 * when the tenant includes the home branch, then the counter value padded with zeros to
 * [padding] digits.
 *
 * A number has at most [MAX_DIGITS] digits and the whole text at most [MAX_LENGTH] characters,
 * the bound `chk_member_number` holds.
 */
data class MemberNumberFormat(
    val prefix: String?,
    val branchCode: String?,
    val padding: Int,
) {
    private val head: String
        get() = prefix.orEmpty() + branchCode?.let { "$it-" }.orEmpty()

    /** The member number for counter value [number]; refused when it cannot be written. */
    fun render(number: Long): String {
        if (number !in 1..MAX_NUMBER) {
            throw InvalidOperationException(
                safeDetail = "The member number counter is outside the supported range.",
            )
        }
        val text = head + number.toString().padStart(padding, '0')
        if (text.length > MAX_LENGTH) {
            throw InvalidOperationException(
                safeDetail = "The member number would exceed $MAX_LENGTH characters.",
            )
        }
        return text
    }

    /**
     * The counter value [text] stands for under this format, or null. It counts only if rendering
     * that value gives back exactly [text], so another padding, prefix or branch code is not read.
     * A large legacy number therefore moves the counter far ahead.
     */
    fun parse(text: String): Long? {
        if (text.length > MAX_LENGTH || !text.startsWith(head)) return null
        val digits = text.substring(head.length)
        if (digits.length !in 1..MAX_DIGITS || !digits.all { it in '0'..'9' }) return null
        return digits.toLong().takeIf { it >= 1 && render(it) == text }
    }

    /** The bounds every format shares. */
    companion object {
        /** The most digits a number may have. */
        const val MAX_DIGITS = 12

        /** The longest member number, `chk_member_number`. */
        const val MAX_LENGTH = 40

        /** The highest counter value a number can stand for. */
        const val MAX_NUMBER = 999_999_999_999L
    }
}
