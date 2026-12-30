package com.finaxis.platform.segregation

/**
 * The request bodies of the surplus-appropriation routes (#524): one sample per request schema,
 * its uuid fields as `"{{KIND}}"` placeholders. Merged into [SegregationBodySamples.BODY_SAMPLES].
 */
internal object AppropriationBodySamples {
    private const val DRAFT =
        """
          "year_end_date": "31-12-2025",
          "agm_date": "15-03-2026",
          "posting_date": "20-03-2026",
          "surplus_source": "LEDGER",
          "statutory_reserve_amount": "1.00",
          "transfers": [{"gl_account_id": "{{GL_ACCOUNT}}", "amount": "1.00"}],
          "dividend": {"gl_account_id": "{{GL_ACCOUNT}}", "amount": "1.00"},
          "deposit_interest": {"gl_account_id": "{{GL_ACCOUNT}}", "amount": "1.00"}
        """

    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateSurplusAppropriationRequest" to "{$DRAFT}",
            "AmendSurplusAppropriationRequest" to "{\"row_version\": 0, $DRAFT}",
            "AppropriationReasonRequest" to """{"reason": "Segregation probe reason."}""",
            "ReverseSurplusAppropriationRequest" to
                """{"reason": "Segregation probe reason."}""",
        )
}
