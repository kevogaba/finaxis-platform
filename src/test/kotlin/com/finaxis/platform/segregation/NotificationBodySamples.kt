package com.finaxis.platform.segregation

/** The segregation request bodies of the notification template routes (#536). */
object NotificationBodySamples {
    /** Keyed by request schema name, as [SegregationBodySamples] holds them. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "PutNotificationTemplateRequest" to
                """
                {
                  "body": "{society_name}: Dear {member_name}, welcome. Segregation probe.",
                  "active": true
                }
                """.trimIndent(),
            "PutDefaultNotificationTemplateRequest" to
                """
                {
                  "body": "{society_name}: Dear {member_name}, welcome. Segregation probe.",
                  "row_version": 0
                }
                """.trimIndent(),
        )
}
