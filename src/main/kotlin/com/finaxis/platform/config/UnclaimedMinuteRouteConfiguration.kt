package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The minute of the general meeting that agreed on unclaimed savings is uploaded as the body
 * (#599), as a member document is ([MemberDocumentRouteConfiguration]).
 */
@Configuration(proxyBeanMethods = false)
class UnclaimedMinuteRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun unclaimedMinuteUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.UNCLAIMED_SAVINGS}" +
                    "/{unclaimed_asset_case_id}/meeting-minute",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )
}
