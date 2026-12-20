package dev.davwheat.shannonmodemtweaks.safety

import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.NvItem
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.NvItemTweak
import dev.davwheat.shannonmodemtweaks.utils.ExecuteAsRoot

/**
 * Safety layer (phases 0+1): read-only state evaluation, conflict detection,
 * pre-apply snapshots, per-tweak restore with readback verification, and a
 * history log. All modem access goes through [NvAccess] so unit tests can
 * substitute a fake.
 */

/** Result of reading one NV id (all indexes the modem returns). */
data class NvReadResult(
  /** index -> value, empty when unreadable */
  val values: Map<Int, String>,
  /** false when the modem rejected the name (e.g. Invalid NV name on this FW) */
  val readable: Boolean,
  val rawOutput: String = "",
)

interface NvAccess {
  fun read(id: String): NvReadResult

  /** Writes items; returns success flag and raw modem output. */
  fun write(items: List<NvItem>): Pair<Boolean, String>
}

/** Real access via root shell + AT commands on /dev/umts_router (as upstream). */
class RootNvAccess : NvAccess {
  override fun read(id: String): NvReadResult {
    require(!id.contains(Regex("""[\\"]"""))) { "nv id cannot contain backslashes or quotes" }
    var lastOutput = ""
    repeat(3) { attempt ->
      val cmd = "echo 'AT+GOOGGETNV=\"$id\"\\r' > /dev/umts_router & cat /dev/umts_router"
      val result = ExecuteAsRoot.executeAsRoot(listOf(cmd))
      val output = result?.firstOrNull()?.second ?: ""
      lastOutput = output
      val parsed = parseGetNvOutput(output)
      val invalid = output.contains("Invalid", ignoreCase = true)
      if (parsed.isNotEmpty() || invalid) {
        return NvReadResult(parsed, readable = !invalid, rawOutput = output)
      }
      if (output.lowercase().contains("ok")) {
        // OK but no items: treat as readable with no values.
        return NvReadResult(emptyMap(), readable = true, rawOutput = output)
      }
      if (attempt < 2) Thread.sleep((attempt + 1) * 500L)
    }
    return NvReadResult(emptyMap(), readable = false, rawOutput = lastOutput)
  }

  override fun write(items: List<NvItem>): Pair<Boolean, String> {
    if (items.isEmpty()) return Pair(true, "")
    val at = items.joinToString("\n") { it.toString() }
    val cmd = "echo '$at' > /dev/umts_router & cat /dev/umts_router"
    val result =
      ExecuteAsRoot.executeAsRoot(listOf(cmd)) ?: return Pair(false, "Failed to execute command")
    val output = result.firstOrNull()?.second ?: return Pair(false, "**No output**")
    return Pair(output.lowercase().contains("ok"), output)
  }

  companion object {
    fun parseGetNvOutput(output: String): Map<Int, String> {
      val values = mutableMapOf<Int, String>()
      // Values can contain commas (e.g. "01,00" for a 2-byte band), so
      // splitting on "," breaks; match the quoted fields instead.
      val regex = Regex("""^\+GOOGGETNV: "([^"]+)",(\d+),"([^"]*)"$""")
      for (rawLine in output.split("\n")) {
        val match = regex.matchEntire(rawLine.trim()) ?: continue
        val index = match.groupValues[2].toIntOrNull() ?: continue
        values[index] = match.groupValues[3]
      }
      return values
    }
  }
}

enum class TweakMatchState {
  /** Every item equals the tweak value. */
  FULL,

  /** Some items match, some do not (or are unreadable). */
  PARTIAL,

  /** No item matches. */
  NONE,
}

data class ItemState(
  val item: NvItem,
  /** Current modem value, null when unreadable on this FW / no response. */
  val currentValue: String?,
) {
  val matches: Boolean get() = currentValue != null && currentValue.equals(item.value, ignoreCase = true)
}

data class TweakState(
  val tweakName: String,
  val items: List<ItemState>,
) {
  val matchedCount: Int get() = items.count { it.matches }
  val totalCount: Int get() = items.size
  val unreadableCount: Int get() = items.count { it.currentValue == null }
  val state: TweakMatchState
    get() =
      when {
        matchedCount == totalCount -> TweakMatchState.FULL
        matchedCount == 0 -> TweakMatchState.NONE
        else -> TweakMatchState.PARTIAL
      }
}

/**
 * Which SIM slot's NV items to apply. Items whose id ends with "_DS" or
 * starts with "DS." belong to slot 2. Items with no DS counterpart in the
 * same tweak are shared between slots and written for either selection.
 */
enum class SlotSelection { SLOT1, SLOT2, BOTH }

fun NvItem.isDsItem(): Boolean = id.endsWith("_DS") || id.startsWith("DS.")

enum class SlotClass { SIM1, SIM2, SHARED }

/**
 * Classifies [item] within its tweak's [items]: DS items are SIM2; a non-DS
 * item is SIM1 only when its DS counterpart is also in the tweak, otherwise
 * it has no per-slot variant and is SHARED (written for either selection).
 */
fun slotClassOf(item: NvItem, items: List<NvItem>): SlotClass {
  if (item.isDsItem()) return SlotClass.SIM2
  // Items with no DS counterpart but exactly indexes [0]/[1] carry the
  // slot in the index: [0]=SIM1, [1]=SIM2 (UECAPA_*, !LTEL3.*).
  // Verified 2026-12-20 by swapping the SIM1 card: only [0] values reset.
  val ids = items.map { it.id }.toSet()
  if ((item.id + "_DS") !in ids && ("DS." + item.id) !in ids) {
    val indexes = items.filter { it.id == item.id }.map { it.index }.toSet()
    if (indexes == setOf(0, 1)) {
      return if (item.index == 1) SlotClass.SIM2 else SlotClass.SIM1
    }
  }
  return if ((item.id + "_DS") in ids || ("DS." + item.id) in ids) {
    SlotClass.SIM1
  } else {
    SlotClass.SHARED
  }
}

fun filterBySlot(items: List<NvItem>, selection: SlotSelection): List<NvItem> =
  when (selection) {
    SlotSelection.BOTH -> items
    SlotSelection.SLOT1 ->
      items.filter { slotClassOf(it, items) != SlotClass.SIM2 }
    SlotSelection.SLOT2 ->
      items.filter { slotClassOf(it, items) != SlotClass.SIM1 }
  }

/** Reads current values for every item of [tweak] (one read per distinct id). */
fun evaluateTweak(
  tweak: NvItemTweak,
  access: NvAccess,
  items: List<NvItem> = tweak.nvItems,
): TweakState {
  val cache = mutableMapOf<String, NvReadResult>()
  val itemStates =
    items.map { item ->
      val result = cache.getOrPut(item.id) { access.read(item.id) }
      ItemState(item, if (result.readable) result.values[item.index] else null)
    }
  return TweakState(tweak.name, itemStates)
}

/** A pair of tweaks that write the same (id, index) with different values. */
data class TweakConflict(
  val firstName: String,
  val secondName: String,
  val sharedKeys: List<Pair<String, Int>>,
)

/**
 * Finds all tweak pairs that overwrite each other (same NV id+index, different
 * value), e.g. SA JP vs global SA band list, Rel16 vs Rel17.
 */
fun findConflicts(tweaks: List<NvItemTweak>): List<TweakConflict> {
  val conflicts = mutableListOf<TweakConflict>()
  for (i in tweaks.indices) {
    for (j in i + 1 until tweaks.size) {
      val a = tweaks[i]
      val b = tweaks[j]
      val bByKey = b.nvItems.associateBy { it.id to it.index }
      val shared =
        a.nvItems
          .filter { item ->
            val other = bByKey[item.id to item.index]
            other != null && !other.value.equals(item.value, ignoreCase = true)
          }
          .map { it.id to it.index }
      if (shared.isNotEmpty()) conflicts.add(TweakConflict(a.name, b.name, shared))
    }
  }
  return conflicts
}

fun conflictsFor(tweak: NvItemTweak, all: List<NvItemTweak>): List<TweakConflict> =
  findConflicts(all).filter { it.firstName == tweak.name || it.secondName == tweak.name }

/** Pre-apply snapshot of one tweak's items. Null value = was unreadable. */
data class Snapshot(
  val tweakName: String,
  val timestampMs: Long,
  val items: List<ItemState>,
)

data class HistoryEntry(
  val timestampMs: Long,
  val action: String, // "apply" or "restore"
  val tweakName: String,
  val success: Boolean,
  val detail: String,
)

data class ApplyResult(
  val success: Boolean,
  val snapshot: Snapshot,
  val verifiedCount: Int,
  val totalCount: Int,
  val output: String,
)

/**
 * Applies [tweak] after capturing a snapshot of current values, then reads
 * back to verify. The caller persists [ApplyResult.snapshot] and history.
 */
fun applyWithSnapshot(
  tweak: NvItemTweak,
  access: NvAccess,
  nowMs: Long = System.currentTimeMillis(),
  selection: SlotSelection = SlotSelection.BOTH,
): ApplyResult {
  val targetItems = filterBySlot(tweak.nvItems, selection)
  val before = evaluateTweak(tweak, access, targetItems)
  val snapshot = Snapshot(tweak.name, nowMs, before.items)
  val (ok, output) = access.write(targetItems)
  val after = evaluateTweak(tweak, access, targetItems)
  return ApplyResult(
    success = ok && after.state == TweakMatchState.FULL,
    snapshot = snapshot,
    verifiedCount = after.matchedCount,
    totalCount = after.totalCount,
    output = output,
  )
}

data class RestoreResult(
  val success: Boolean,
  val restoredCount: Int,
  val skippedUnreadable: Int,
  val verifiedCount: Int,
  val output: String,
)

/**
 * Writes snapshot values back (per-tweak disable equivalent) and verifies by
 * reading back. Items that were unreadable at snapshot time are skipped and
 * reported, since there is no known value to restore.
 */
fun restoreSnapshot(snapshot: Snapshot, access: NvAccess): RestoreResult {
  val toWrite =
    snapshot.items.mapNotNull { state ->
      state.currentValue?.let { NvItem(state.item.id, it, state.item.index) }
    }
  val skipped = snapshot.items.size - toWrite.size
  val (ok, output) = access.write(toWrite)
  // Verify: re-read and compare against snapshot values.
  val cache = mutableMapOf<String, NvReadResult>()
  var verified = 0
  for (item in toWrite) {
    val result = cache.getOrPut(item.id) { access.read(item.id) }
    if (result.readable && result.values[item.index]?.equals(item.value, true) == true) {
      verified++
    }
  }
  return RestoreResult(
    success = ok && verified == toWrite.size,
    restoredCount = toWrite.size,
    skippedUnreadable = skipped,
    verifiedCount = verified,
    output = output,
  )
}
