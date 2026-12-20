package dev.davwheat.shannonmodemtweaks.utils

import android.content.Context
import dev.davwheat.shannonmodemtweaks.tweaks.Tweak
import org.json.JSONObject

/**
 * Optional language file (assets/lang/<code>.json) for localized tweak
 * names/descriptions and category names. Internal tweak names stay as keys
 * (snapshots/history), only display text is localized. Missing entries
 * fall back to the built-in English text.
 */
object Lang {
  private var categories: Map<String, String> = emptyMap()
  private var tweaks: Map<String, Pair<String?, String?>> = emptyMap()
  private var loaded = false

  fun load(context: Context, code: String = "ja") {
    if (loaded) return
    loaded = true
    try {
      val text =
        context.assets.open("lang/$code.json").bufferedReader().use { it.readText() }
      val root = JSONObject(text)
      val cats = root.optJSONObject("categories")
      categories =
        if (cats == null) {
          emptyMap()
        } else {
          cats.keys().asSequence().associateWith { cats.optString(it) }
        }
      val tw = root.optJSONObject("tweaks")
      tweaks =
        if (tw == null) {
          emptyMap()
        } else {
          tw.keys().asSequence().associateWith { key ->
            val obj = tw.optJSONObject(key)
            obj?.optString("name")?.ifEmpty { null } to
              obj?.optString("description")?.ifEmpty { null }
          }
        }
    } catch (e: Exception) {
      categories = emptyMap()
      tweaks = emptyMap()
    }
  }

  fun category(name: String): String = categories[name] ?: name

  fun tweakName(tweak: Tweak): String = tweaks[tweak.name]?.first ?: tweak.name

  fun tweakDescription(tweak: Tweak): String =
    tweaks[tweak.name]?.second ?: tweak.description
}
