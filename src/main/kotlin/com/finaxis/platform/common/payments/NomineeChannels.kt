package com.finaxis.platform.common.payments

/**
 * How a nominee of a member who died may be paid (ADR 0068 N11): only in person, because an
 * approved bank or mobile-money account is the member's own.
 */
val NOMINEE_CHANNELS: Set<PayoutChannel> = setOf(PayoutChannel.CASH, PayoutChannel.CHEQUE)
