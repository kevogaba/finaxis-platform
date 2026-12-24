package com.finaxis.platform.notifications.domain

/**
 * The only thing done with template text: closed `{placeholder}` substitution. A tenant's text is
 * never handed to a template engine, and a substituted value is never read for placeholders again.
 */
object TemplateText {
    private val PLACEHOLDER = Regex("\\{([a-z_]+)}")

    /**
     * True when every `{` and `}` of [text] belongs to a placeholder named in [allowed].
     */
    fun usesOnly(
        text: String,
        allowed: Set<String>,
    ): Boolean {
        val rest =
            PLACEHOLDER.replace(text) { if (it.groupValues[1] in allowed) "" else it.value }
        return '{' !in rest && '}' !in rest
    }

    /** True when [text] holds the placeholder [name]. */
    fun holds(
        text: String,
        name: String,
    ): Boolean = "{$name}" in text

    /**
     * [text] with each placeholder replaced by its value. A placeholder with no value is refused,
     * naming the placeholder and never a value.
     */
    fun render(
        text: String,
        values: Map<String, String>,
    ): String =
        PLACEHOLDER.replace(text) {
            val name = it.groupValues[1]
            checkNotNull(values[name]) { "No value for the placeholder $name." }
        }
}
