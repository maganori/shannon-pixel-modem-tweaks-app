package dev.davwheat.shannonmodemtweaks.safety

import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.NvItem
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * JSON persistence for snapshots/history and NV-state export.
 * Hand-rolled (no extra dependency); format is stable and human-readable so it
 * can be shared with other tools (e.g. ModemLens capture notes) as plain JSON.
 */
object SafetyJson {
  fun escape(s: String): String =
    buildString {
      for (c in s) {
        when (c) {
          '"' -> append("\\\"")
          '\\' -> append("\\\\")
          '\n' -> append("\\n")
          '\r' -> append("\\r")
          '\t' -> append("\\t")
          else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
      }
    }

  private fun quoted(s: String) = "\"${escape(s)}\""

  fun itemStateJson(state: ItemState, indent: String): String =
    buildString {
      append(indent).append("{\n")
      append(indent).append("  \"id\": ").append(quoted(state.item.id)).append(",\n")
      append(indent).append("  \"index\": ").append(state.item.index).append(",\n")
      append(indent).append("  \"tweakValue\": ").append(quoted(state.item.value)).append(",\n")
      append(indent).append("  \"currentValue\": ")
      append(state.currentValue?.let { quoted(it) } ?: "null").append(",\n")
      append(indent).append("  \"matches\": ").append(state.matches).append("\n")
      append(indent).append("}")
    }

  /** Full NV-state export: every tweak, its match state and per-item values. */
  fun exportStatesJson(states: List<TweakState>, timestampMs: Long): String =
    buildString {
      append("{\n")
      append("  \"format\": \"shannon-modem-tweaks/nv-state\",\n")
      append("  \"version\": 1,\n")
      append("  \"exportedAt\": ").append(quoted(isoTime(timestampMs))).append(",\n")
      append("  \"tweaks\": [\n")
      states.forEachIndexed { i, state ->
        append("    {\n")
        append("      \"name\": ").append(quoted(state.tweakName)).append(",\n")
        append("      \"state\": ").append(quoted(state.state.name)).append(",\n")
        append("      \"matched\": ").append(state.matchedCount).append(",\n")
        append("      \"total\": ").append(state.totalCount).append(",\n")
        append("      \"unreadable\": ").append(state.unreadableCount).append(",\n")
        append("      \"items\": [\n")
        state.items.forEachIndexed { j, item ->
          append(itemStateJson(item, "        "))
          if (j < state.items.lastIndex) append(",")
          append("\n")
        }
        append("      ]\n")
        append("    }")
        if (i < states.lastIndex) append(",")
        append("\n")
      }
      append("  ]\n")
      append("}\n")
    }

  fun snapshotsJson(snapshots: List<Snapshot>): String =
    buildString {
      append("{\n  \"format\": \"shannon-modem-tweaks/snapshots\",\n  \"version\": 1,\n")
      append("  \"snapshots\": [\n")
      snapshots.forEachIndexed { i, snap ->
        append("    {\n")
        append("      \"tweakName\": ").append(quoted(snap.tweakName)).append(",\n")
        append("      \"timestampMs\": ").append(snap.timestampMs).append(",\n")
        append("      \"items\": [\n")
        snap.items.forEachIndexed { j, item ->
          append(itemStateJson(item, "        "))
          if (j < snap.items.lastIndex) append(",")
          append("\n")
        }
        append("      ]\n    }")
        if (i < snapshots.lastIndex) append(",")
        append("\n")
      }
      append("  ]\n}\n")
    }

  fun historyJson(entries: List<HistoryEntry>): String =
    buildString {
      append("{\n  \"format\": \"shannon-modem-tweaks/history\",\n  \"version\": 1,\n")
      append("  \"entries\": [\n")
      entries.forEachIndexed { i, e ->
        append("    {")
        append("\"timestampMs\": ").append(e.timestampMs).append(", ")
        append("\"action\": ").append(quoted(e.action)).append(", ")
        append("\"tweakName\": ").append(quoted(e.tweakName)).append(", ")
        append("\"success\": ").append(e.success).append(", ")
        append("\"detail\": ").append(quoted(e.detail))
        append("}")
        if (i < entries.lastIndex) append(",")
        append("\n")
      }
      append("  ]\n}\n")
    }

  fun isoTime(timestampMs: Long): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    fmt.timeZone = TimeZone.getDefault()
    return fmt.format(Date(timestampMs))
  }

  // --- Minimal parsing for our own snapshot/history files ---

  private fun stringField(obj: String, field: String): String? {
    val regex = Regex("\"$field\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    val raw = regex.find(obj)?.groupValues?.get(1) ?: return null
    return raw
      .replace("\\\"", "\"")
      .replace("\\\\", "\\")
      .replace("\\n", "\n")
      .replace("\\r", "\r")
      .replace("\\t", "\t")
  }

  private fun longField(obj: String, field: String): Long? =
    Regex("\"$field\"\\s*:\\s*(-?\\d+)").find(obj)?.groupValues?.get(1)?.toLongOrNull()

  private fun boolField(obj: String, field: String): Boolean =
    Regex("\"$field\"\\s*:\\s*(true|false)").find(obj)?.groupValues?.get(1) == "true"

  /** Splits top-level objects of a JSON array body by brace matching. */
  private fun splitObjects(body: String): List<String> {
    val out = mutableListOf<String>()
    var depth = 0
    var start = -1
    var inString = false
    var escaped = false
    for (i in body.indices) {
      val c = body[i]
      if (inString) {
        if (escaped) escaped = false
        else if (c == '\\') escaped = true
        else if (c == '"') inString = false
        continue
      }
      when (c) {
        '"' -> inString = true
        '{' -> {
          if (depth == 0) start = i
          depth++
        }
        '}' -> {
          depth--
          if (depth == 0 && start >= 0) {
            out.add(body.substring(start, i + 1))
            start = -1
          }
        }
      }
    }
    return out
  }

  private fun arrayBody(json: String, field: String): String {
    val idx = json.indexOf("\"$field\"")
    if (idx < 0) return ""
    val open = json.indexOf('[', idx)
    if (open < 0) return ""
    var depth = 0
    var inString = false
    var escaped = false
    for (i in open until json.length) {
      val c = json[i]
      if (inString) {
        if (escaped) escaped = false
        else if (c == '\\') escaped = true
        else if (c == '"') inString = false
        continue
      }
      when (c) {
        '"' -> inString = true
        '[' -> depth++
        ']' -> {
          depth--
          if (depth == 0) return json.substring(open + 1, i)
        }
      }
    }
    return ""
  }

  fun parseSnapshots(json: String): List<Snapshot> =
    splitObjects(arrayBody(json, "snapshots")).mapNotNull { obj ->
      val name = stringField(obj, "tweakName") ?: return@mapNotNull null
      val ts = longField(obj, "timestampMs") ?: 0L
      val items =
        splitObjects(arrayBody(obj, "items")).mapNotNull { itemObj ->
          val id = stringField(itemObj, "id") ?: return@mapNotNull null
          val index = longField(itemObj, "index")?.toInt() ?: 0
          val tweakValue = stringField(itemObj, "tweakValue") ?: ""
          val current = stringField(itemObj, "currentValue")
          ItemState(NvItem(id, tweakValue, index), current)
        }
      Snapshot(name, ts, items)
    }

  fun parseHistory(json: String): List<HistoryEntry> =
    splitObjects(arrayBody(json, "entries")).mapNotNull { obj ->
      val name = stringField(obj, "tweakName") ?: return@mapNotNull null
      HistoryEntry(
        timestampMs = longField(obj, "timestampMs") ?: 0L,
        action = stringField(obj, "action") ?: "",
        tweakName = name,
        success = boolField(obj, "success"),
        detail = stringField(obj, "detail") ?: "",
      )
    }
}

/** File-backed store in the app's private files directory. */
class SafetyStore(private val dir: File) {
  private val snapshotsFile get() = File(dir, "snapshots.json")
  private val historyFile get() = File(dir, "history.json")

  fun loadSnapshots(): List<Snapshot> =
    if (snapshotsFile.exists()) SafetyJson.parseSnapshots(snapshotsFile.readText()) else emptyList()

  fun saveSnapshot(snapshot: Snapshot) {
    val all = loadSnapshots().filter { it.tweakName != snapshot.tweakName } + snapshot
    dir.mkdirs()
    snapshotsFile.writeText(SafetyJson.snapshotsJson(all))
  }

  fun snapshotFor(tweakName: String): Snapshot? =
    loadSnapshots().lastOrNull { it.tweakName == tweakName }

  fun loadHistory(): List<HistoryEntry> =
    if (historyFile.exists()) SafetyJson.parseHistory(historyFile.readText()) else emptyList()

  fun appendHistory(entry: HistoryEntry) {
    dir.mkdirs()
    historyFile.writeText(SafetyJson.historyJson(loadHistory() + entry))
  }
}
