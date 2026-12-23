package com.finaxis.platform.common.jobs

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Whether the JobRunr dashboard may be served without a login. The `production` profile requires
 * one, because the dashboard shows job inputs, can delete and requeue jobs, and JobRunr serves it
 * openly when either the username or the password is missing.
 */
@ConfigurationProperties(prefix = "finaxis.jobs.dashboard")
data class JobDashboardProperties(
    val loginRequired: Boolean = false,
)
