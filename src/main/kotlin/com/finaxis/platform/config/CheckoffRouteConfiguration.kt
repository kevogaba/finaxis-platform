package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Declares the upload of what an employer deducted as a raw-body route (#581). */
@Configuration(proxyBeanMethods = false)
class CheckoffRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun checkoffRemittanceUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern = "/api/{version}${ApiPaths.Routes.CHECKOFF_REMITTANCES}",
            maxBytes = DocumentContentType.DATA_FILE.maximumSizeBytes,
        )
}
