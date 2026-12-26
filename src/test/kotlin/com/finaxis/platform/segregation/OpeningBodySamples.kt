package com.finaxis.platform.segregation

/** The header of an opening batch CSV (ADR 0061 B3), as the import route reads it. */
private const val OPENING_CSV_HEADER =
    "account_code,branch_code,currency,direction,amount,exchange_rate,subledger_item_count"

/**
 * The request bodies of the opening-balance routes (#520, ADR 0061): one sample per request schema,
 * its uuid fields as `"{{KIND}}"` placeholders. Merged into [SegregationBodySamples.BODY_SAMPLES].
 */
internal object OpeningBodySamples {
    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateOpeningBatchRequest" to """{"description": "Segregation probe opening"}""",
            // The version read is optional, and a probe that states none reaches the lookup.
            "RecordVersionRequest" to "{}",
            "AmendOpeningBatchRequest" to
                """
                {
                  "row_version": 0,
                  "description": "Segregation probe opening"
                }
                """.trimIndent(),
            "ReplaceOpeningLinesRequest" to
                """
                {
                  "row_version": 0,
                  "lines": [
                    {
                      "branch_id": "{{BRANCH}}",
                      "account_id": "{{GL_ACCOUNT}}",
                      "currency": "KES",
                      "side": "DEBIT",
                      "amount": "1.00"
                    }
                  ]
                }
                """.trimIndent(),
            "ImportOpeningCsvRequest" to
                """
                {
                  "row_version": 0,
                  "csv": "$OPENING_CSV_HEADER\n1010,,KES,DEBIT,1.00,,\n"
                }
                """.trimIndent(),
            "OpeningBalanceReasonRequest" to """{"reason": "Segregation probe reason."}""",
        )
}
