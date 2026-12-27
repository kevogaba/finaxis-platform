package com.finaxis.platform.payments.domain

import com.finaxis.platform.common.payments.PayoutChannel
import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil

/** Where money for a member goes: personal data, so its text form is empty. */
data class PayoutBeneficiary(
    val holderName: String,
    /** The account number, or the phone number as E.164. */
    val account: String,
    val bankCode: String? = null,
    val branchCode: String? = null,
) {
    /** The account with its last characters shown. */
    fun masked(): String = SettlementAccountNumbers.mask(account)

    override fun toString(): String = "PayoutBeneficiary([redacted])"
}

/** What a [PayoutBeneficiary] must be before a file may name it. */
object PayoutBeneficiaryRules {
    private const val MAX_NAME = 100

    /** A letter first, so that no spreadsheet reads the name as a formula. */
    private val NAME = Regex("\\p{L}[\\p{L}\\p{M}0-9 .,&'/()-]*")
    private val CODE = Regex("[A-Za-z0-9]{1,20}")
    private val E164 = Regex("\\+[1-9][0-9]{6,14}")

    /** The first thing wrong with [beneficiary] for [channel], or null. It names no value. */
    fun problem(
        channel: PayoutChannel,
        beneficiary: PayoutBeneficiary,
    ): String? =
        if (!isName(beneficiary.holderName)) {
            "The holder's name is 1 to $MAX_NAME letters, digits and common marks, a letter first."
        } else {
            when (channel) {
                PayoutChannel.BANK -> bankProblem(beneficiary)
                PayoutChannel.MOBILE_MONEY -> phoneProblem(beneficiary)
                else -> "Only a bank or a mobile-money account is kept."
            }
        }

    private fun isName(name: String) = name.length <= MAX_NAME && NAME.matches(name)

    private fun bankProblem(beneficiary: PayoutBeneficiary): String? {
        val branch = beneficiary.branchCode
        return when {
            !SettlementAccountNumbers.isValid(beneficiary.account) -> {
                "An account number is 4 to 34 letters and digits, with spaces, - or / between."
            }

            beneficiary.bankCode?.matches(CODE) != true || branch?.matches(CODE) == false -> {
                "A bank needs its code, and a code is 1 to 20 letters and digits."
            }

            else -> {
                null
            }
        }
    }

    private fun phoneProblem(beneficiary: PayoutBeneficiary): String? =
        when {
            beneficiary.bankCode != null || beneficiary.branchCode != null -> {
                "A mobile-money account has no bank."
            }

            !isPhone(beneficiary.account) -> {
                "A mobile-money account is a phone number as E.164, such as +254712345678."
            }

            else -> {
                null
            }
        }

    private fun isPhone(text: String): Boolean =
        E164.matches(text) &&
            try {
                PhoneNumberUtil.getInstance().run { isValidNumber(parse(text, null)) }
            } catch (_: NumberParseException) {
                false
            }
}
