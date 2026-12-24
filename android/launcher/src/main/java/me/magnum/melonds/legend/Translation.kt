package me.magnum.melonds.legend

import org.json.JSONObject

/**
 * Launcher texts in Vietnamese, English and Spanish. The source code and layouts hold the Vietnamese text;
 * assets/languages/launcher.json, shared with the Windows launcher, maps it to [English, Spanish]. {} marks
 * the values. A text without a translation stays Vietnamese.
 */
internal object Translation {
    val names = linkedMapOf("vi" to "Tiếng Việt", "en" to "English", "es" to "Español")

    @Volatile var language = "vi"
        private set
    @Volatile private var texts: Map<String, String> = emptyMap()

    fun use(language: String, table: String) {
        val column = when (language) { "en" -> 0; "es" -> 1; else -> -1 }
        texts = if (column < 0) emptyMap() else JSONObject(table).let { json ->
            json.keys().asSequence().associateWith { json.getJSONArray(it).getString(column) }
        }
        this.language = language
    }

    fun find(text: String) = texts[text] ?: text

    /** The part of the release notes in the current language. Spanish falls back to English. */
    fun releaseNotes(body: String): String {
        val sections = mutableMapOf<String, StringBuilder>()
        var current: StringBuilder? = null
        for (line in body.lines()) {
            val heading = if (line.startsWith("### ")) line.removePrefix("### ").trim() else null
            if (heading != null && heading in names.values) current = StringBuilder().also { sections[heading] = it }
            else current?.append(line)?.append('\n')
        }
        for (code in listOf(language, "en", "vi")) {
            val notes = sections[names.getValue(code)]?.trim()
            if (!notes.isNullOrEmpty()) return notes.toString()
        }
        return (if (sections.isEmpty()) body.trim() else "").ifEmpty { tr("Cập nhật tính năng và sửa lỗi.") }
    }
}

fun tr(text: String, vararg values: Any?): String {
    val remaining = values.iterator()
    return Regex("\\{\\}").replace(Translation.find(text)) {
        if (remaining.hasNext()) remaining.next().toString() else it.value
    }
}
