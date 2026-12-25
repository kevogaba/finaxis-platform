package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The member document upload takes the file as its body (ADR 0062). Declared here, not in the web
 * adapter, which depends on no bean that is not a service.
 */
@Configuration(proxyBeanMethods = false)
class MemberDocumentRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun memberDocumentUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.MEMBERS}/{member_id}/documents/{document_type}",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )

    /** The same for a file attached to a change to an admitted member (#545). */
    @Bean
    fun memberChangeDocumentUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.MEMBERS}/{member_id}/changes/{change_id}" +
                    "/documents/{document_type}",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )

    /** The same for the evidence of a member's exit (#547). */
    @Bean
    fun memberExitDocumentUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.MEMBERS}/{member_id}/exits/{exit_id}" +
                    "/documents/{document_type}",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )

    /** The same for the signed form of a member's acknowledgement (#548). */
    @Bean
    fun memberSignedFormUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.MEMBERS}/{member_id}/acknowledgements" +
                    "/{acknowledgement_id}/signed-form",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )

    /** The legacy member file is its request's body (#549). */
    @Bean
    fun memberImportUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern = "/api/{version}${ApiPaths.Routes.MEMBER_IMPORTS}",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )
}
