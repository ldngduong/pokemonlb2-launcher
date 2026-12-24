package me.magnum.melonds.legend

import android.content.Context
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** The language chosen on the main screen, or the device language until the player chooses one. */
internal object Language {
    private fun prefs(context: Context) = context.getSharedPreferences("launcher_language", Context.MODE_PRIVATE)

    fun load(context: Context) {
        val saved = prefs(context).getString("language", null)
        val device = Resources.getSystem().configuration.locales[0].language
        val language = listOf(saved, device).firstOrNull { it in Translation.names } ?: "en"
        Translation.use(language, context.assets.open("launcher.json").bufferedReader().use { it.readText() })
    }

    fun choose(context: Context, language: String) {
        prefs(context).edit().putString("language", language).apply()
        load(context)
    }

    /** Translates the texts written in a layout. Call once, right after the layout is created. */
    fun apply(view: View) {
        if (view is TextView) view.text = tr(view.text.toString())
        if (view is ViewGroup) for (index in 0 until view.childCount) apply(view.getChildAt(index))
    }
}
