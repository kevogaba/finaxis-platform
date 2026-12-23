package com.finaxis.platform.notifications.adapter.outbound.email

import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.notifications.application.port.outbound.email.EmailDeliveryException
import freemarker.template.Configuration
import freemarker.template.TemplateException
import org.springframework.stereotype.Component
import org.springframework.ui.freemarker.FreeMarkerTemplateUtils
import java.io.IOException

/** Renders Finaxis email bodies from FreeMarker templates on the application classpath. */
@Component
class EmailTemplateRenderer(
    private val freemarkerConfig: Configuration,
) {
    /**
     * Renders [templateName] (a classpath-relative path under `templates/`) with [model].
     *
     * @throws EmailDeliveryException (`REJECTED`) if the template cannot be loaded or rendered
     */
    fun render(
        templateName: String,
        model: Map<String, Any?>,
    ): String =
        try {
            val template = freemarkerConfig.getTemplate(templateName)
            FreeMarkerTemplateUtils.processTemplateIntoString(template, model)
        } catch (ex: IOException) {
            throw failed("load", templateName, ex)
        } catch (ex: TemplateException) {
            throw failed("render", templateName, ex)
        }

    private fun failed(
        action: String,
        templateName: String,
        cause: Exception,
    ) = EmailDeliveryException(
        IntegrationFailureKind.REJECTED,
        "Failed to $action email template $templateName",
        cause,
    )
}
