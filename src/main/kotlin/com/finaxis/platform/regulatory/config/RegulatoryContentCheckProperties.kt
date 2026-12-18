package com.finaxis.platform.regulatory.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * The daily content check's switch (#510, ADR 0060 Q1). The schedule is
 * `finaxis.regulatory.content-check.schedule`, read by the recurring job's annotation.
 *
 * On by default, as the accounting proof sweep is: it writes no row, moves no date and publishes
 * only meters and logs, and a detective control that is off until somebody remembers to switch it
 * on is the gap it exists to close.
 */
@ConfigurationProperties(prefix = "finaxis.regulatory.content-check")
data class RegulatoryContentCheckProperties(
    /** `false`: a run reads nothing and publishes nothing. */
    val enabled: Boolean = true,
)
