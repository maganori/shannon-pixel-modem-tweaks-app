package dev.davwheat.shannonmodemtweaks.safety

import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.AdditionalNrSaLocking
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.AdditionalNrSaLockingJP
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.NvItem
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.NvItemTweak
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.Rel16
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.Rel17
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** In-memory fake modem: id -> (index -> value). Ids in [invalidIds] reject reads. */
class FakeNvAccess(
  initial: Map<String, Map<Int, String>> = emptyMap(),
  private val invalidIds: Set<String> = emptySet(),
) : NvAccess {
  val store: MutableMap<String, MutableMap<Int, String>> =
    initial.mapValues { it.value.toMutableMap() }.toMutableMap()
  var writeCalls = 0

  override fun read(id: String): NvReadResult =
    if (id in invalidIds) {
      NvReadResult(emptyMap(), readable = false, rawOutput = "Invalid NV name")
    } else {
      NvReadResult(store[id]?.toMap() ?: emptyMap(), readable = true)
    }

  override fun write(items: List<NvItem>): Pair<Boolean, String> {
    writeCalls++
    for (item in items) {
      store.getOrPut(item.id) { mutableMapOf() }[item.index] = item.value
    }
    return Pair(true, "OK")
  }
}

private fun testTweak(name: String, vararg items: NvItem): NvItemTweak =
  object : NvItemTweak() {
    override val name = name
    override val description = ""
    override val nvItems = items.toList()
  }

class NvSafetyTest {
  private val tweak =
    testTweak(
      "Test tweak",
      NvItem("NV_A", "01", 0),
      NvItem("NV_A", "02", 1),
      NvItem("NV_B", "0A", 0),
    )

  @Test
  fun `full match when all values equal`() {
    val fake =
      FakeNvAccess(mapOf("NV_A" to mapOf(0 to "01", 1 to "02"), "NV_B" to mapOf(0 to "0a")))
    val state = evaluateTweak(tweak, fake)
    assertEquals(TweakMatchState.FULL, state.state)
    assertEquals(3, state.matchedCount)
  }

  @Test
  fun `partial match counts matched items`() {
    val fake = FakeNvAccess(mapOf("NV_A" to mapOf(0 to "01", 1 to "99"), "NV_B" to mapOf(0 to "00")))
    val state = evaluateTweak(tweak, fake)
    assertEquals(TweakMatchState.PARTIAL, state.state)
    assertEquals(1, state.matchedCount)
    assertEquals(3, state.totalCount)
  }

  @Test
  fun `none when nothing matches`() {
    val fake = FakeNvAccess(mapOf("NV_A" to mapOf(0 to "00", 1 to "00"), "NV_B" to mapOf(0 to "00")))
    assertEquals(TweakMatchState.NONE, evaluateTweak(tweak, fake).state)
  }

  @Test
  fun `invalid NV name is unreadable, not a match`() {
    val fake =
      FakeNvAccess(
        mapOf("NV_A" to mapOf(0 to "01", 1 to "02")),
        invalidIds = setOf("NV_B"),
      )
    val state = evaluateTweak(tweak, fake)
    assertEquals(1, state.unreadableCount)
    assertEquals(TweakMatchState.PARTIAL, state.state)
    assertEquals(null, state.items[2].currentValue)
  }

  @Test
  fun `apply captures snapshot then restore returns original values`() {
    val fake =
      FakeNvAccess(mapOf("NV_A" to mapOf(0 to "00", 1 to "00"), "NV_B" to mapOf(0 to "00")))
    val applied = applyWithSnapshot(tweak, fake, nowMs = 1234L)
    assertTrue(applied.success)
    assertEquals(3, applied.verifiedCount)
    assertEquals("00", applied.snapshot.items[0].currentValue)

    val restored = restoreSnapshot(applied.snapshot, fake)
    assertTrue(restored.success)
    assertEquals(3, restored.verifiedCount)
    assertEquals(0, restored.skippedUnreadable)
    assertEquals("00", fake.store["NV_A"]!![0])
    assertEquals("00", fake.store["NV_B"]!![0])
    assertEquals(TweakMatchState.NONE, evaluateTweak(tweak, fake).state)
  }

  @Test
  fun `restore skips items that were unreadable at snapshot time`() {
    val fake =
      FakeNvAccess(
        mapOf("NV_A" to mapOf(0 to "00", 1 to "00")),
        invalidIds = setOf("NV_B"),
      )
    val applied = applyWithSnapshot(tweak, fake, nowMs = 1L)
    // NV_B cannot be verified, so apply reports not-full.
    assertFalse(applied.success)
    val restored = restoreSnapshot(applied.snapshot, fake)
    assertEquals(1, restored.skippedUnreadable)
    assertEquals(2, restored.restoredCount)
    assertTrue(restored.success)
  }

  @Test
  fun `SA JP conflicts with global SA band list`() {
    val conflicts = findConflicts(listOf(AdditionalNrSaLockingJP(), AdditionalNrSaLocking()))
    assertEquals(1, conflicts.size)
    assertTrue(conflicts[0].sharedKeys.isNotEmpty())
  }

  @Test
  fun `Rel16 conflicts with Rel17`() {
    val conflicts = findConflicts(listOf(Rel16(), Rel17()))
    assertEquals(1, conflicts.size)
  }

  @Test
  fun `no conflict when values agree`() {
    val a = testTweak("A", NvItem("NV_X", "01"))
    val b = testTweak("B", NvItem("NV_X", "01"), NvItem("NV_Y", "02"))
    assertTrue(findConflicts(listOf(a, b)).isEmpty())
  }

  @Test
  fun `snapshot and history JSON round-trip`() {
    val snapshot =
      Snapshot(
        "Test \"tweak\"",
        987654321L,
        listOf(
          ItemState(NvItem("NV_A", "01", 0), "00"),
          ItemState(NvItem("NV_B", "0A", 0), null),
        ),
      )
    val parsed = SafetyJson.parseSnapshots(SafetyJson.snapshotsJson(listOf(snapshot)))
    assertEquals(1, parsed.size)
    assertEquals(snapshot.tweakName, parsed[0].tweakName)
    assertEquals(987654321L, parsed[0].timestampMs)
    assertEquals("00", parsed[0].items[0].currentValue)
    assertEquals(null, parsed[0].items[1].currentValue)

    val entry = HistoryEntry(111L, "apply", "Test tweak", true, "3/3 verified")
    val parsedHistory = SafetyJson.parseHistory(SafetyJson.historyJson(listOf(entry)))
    assertEquals(listOf(entry), parsedHistory)
  }

  @Test
  fun `export JSON contains state and values`() {
    val fake = FakeNvAccess(mapOf("NV_A" to mapOf(0 to "01", 1 to "00"), "NV_B" to mapOf(0 to "00")))
    val json = SafetyJson.exportStatesJson(listOf(evaluateTweak(tweak, fake)), 0L)
    assertTrue(json.contains("\"state\": \"PARTIAL\""))
    assertTrue(json.contains("\"matched\": 1"))
    assertTrue(json.contains("\"currentValue\": \"01\""))
  }

  @Test
  fun `parse GOOGGETNV output`() {
    val output =
      """
      +GOOGGETNV: "NV_A",0,"01"
      +GOOGGETNV: "NV_A",1,"02"
      +GOOGGETNV: "NV_B",8,"01,01"
      OK
      """.trimIndent()
    assertEquals(mapOf(0 to "01", 1 to "02", 8 to "01,01"), RootNvAccess.parseGetNvOutput(output))
  }

  @Test
  fun `filter by slot`() {
    val items =
      listOf(
        NvItem("NV_A", "01"),
        NvItem("NV_A_DS", "01"),
        NvItem("DS.NV_B", "01"),
        NvItem("NV_C", "01"),
      )
    // NV_C has no DS counterpart in the tweak, so it is shared: written either way.
    assertEquals(listOf("NV_A", "NV_C"), filterBySlot(items, SlotSelection.SLOT1).map { it.id })
    assertEquals(
      listOf("NV_A_DS", "DS.NV_B", "NV_C"),
      filterBySlot(items, SlotSelection.SLOT2).map { it.id },
    )
    assertEquals(4, filterBySlot(items, SlotSelection.BOTH).size)

    // UECAPA index carries the slot.
    val uecapa = listOf(NvItem("UECAPA_X", "01"), NvItem("UECAPA_X", "01", index = 1))
    assertEquals(SlotClass.SIM1, slotClassOf(uecapa[0], uecapa))
    assertEquals(SlotClass.SIM2, slotClassOf(uecapa[1], uecapa))
  }
}
