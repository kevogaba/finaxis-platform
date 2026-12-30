package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The minute of the general meeting that declared the interest on member deposits is uploaded as
 * the body (#593), as a member document is ([MemberDocumentRouteConfiguration]).
 */
@Configuration(proxyBeanMethods = false)
class InterestMinuteRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun interestMinuteUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.BOSA_INTEREST_DECLARATIONS}" +
                    "/{interest_declaration_id}/meeting-minute",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )
}
