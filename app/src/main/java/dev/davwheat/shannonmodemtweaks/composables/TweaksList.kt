package dev.davwheat.shannonmodemtweaks.composables

import android.content.Intent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.davwheat.shannonmodemtweaks.R
import dev.davwheat.shannonmodemtweaks.safety.HistoryEntry
import dev.davwheat.shannonmodemtweaks.safety.RootNvAccess
import dev.davwheat.shannonmodemtweaks.safety.SafetyJson
import dev.davwheat.shannonmodemtweaks.safety.SafetyStore
import dev.davwheat.shannonmodemtweaks.safety.SlotClass
import dev.davwheat.shannonmodemtweaks.safety.SlotSelection
import dev.davwheat.shannonmodemtweaks.safety.slotClassOf
import dev.davwheat.shannonmodemtweaks.safety.filterBySlot
import dev.davwheat.shannonmodemtweaks.safety.isDsItem
import dev.davwheat.shannonmodemtweaks.safety.Snapshot
import dev.davwheat.shannonmodemtweaks.safety.TweakConflict
import dev.davwheat.shannonmodemtweaks.safety.TweakMatchState
import dev.davwheat.shannonmodemtweaks.safety.TweakState
import dev.davwheat.shannonmodemtweaks.safety.applyWithSnapshot
import dev.davwheat.shannonmodemtweaks.safety.conflictsFor
import dev.davwheat.shannonmodemtweaks.safety.evaluateTweak
import dev.davwheat.shannonmodemtweaks.safety.restoreSnapshot
import dev.davwheat.shannonmodemtweaks.tweaks.AllTweaks
import dev.davwheat.shannonmodemtweaks.tweaks.Tweak
import dev.davwheat.shannonmodemtweaks.tweaks.nvitems.NvItemTweak
import dev.davwheat.shannonmodemtweaks.ui.theme.ShannonModemTweaksTheme
import dev.davwheat.shannonmodemtweaks.utils.InferDevice
import dev.davwheat.shannonmodemtweaks.utils.Lang
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun stateLabelJa(state: TweakState?): String {
  if (state == null) return "確認中…"
  val base =
    when (state.state) {
      TweakMatchState.FULL -> "完全一致"
      TweakMatchState.PARTIAL -> "部分一致"
      TweakMatchState.NONE -> "未適用"
    }
  val allItems = state.items.map { it.item }
  fun group(cls: SlotClass) = state.items.filter { slotClassOf(it.item, allItems) == cls }
  val sim1 = group(SlotClass.SIM1)
  val sim2 = group(SlotClass.SIM2)
  val shared = group(SlotClass.SHARED)
  val counts =
    if (sim2.isEmpty()) {
      "（${state.matchedCount}/${state.totalCount}）"
    } else {
      val parts =
        listOf(
          "SIM1" to sim1,
          "SIM2" to sim2,
          "共通" to shared,
        ).filter { it.second.isNotEmpty() }
          .joinToString("・") { (label, g) -> "$label ${g.count { it.matches }}/${g.size}" }
      "（$parts）"
    }
  val unreadable =
    if (state.unreadableCount > 0) "・読めない項目 ${state.unreadableCount} 件" else ""
  return base + counts + unreadable
}

private fun itemLinesJa(state: TweakState): String {
  val allItems = state.items.map { it.item }
  val groups =
    listOf(
      SlotClass.SIM1 to "SIM1用",
      SlotClass.SIM2 to "SIM2用",
      SlotClass.SHARED to "共通（両スロット）",
    )
  return groups
    .mapNotNull { (cls, label) ->
      val items = state.items.filter { slotClassOf(it.item, allItems) == cls }
      if (items.isEmpty()) {
        null
      } else {
        "■ $label\n" +
          items.joinToString("\n") { item ->
            val current = item.currentValue ?: "読めない"
            val mark = if (item.matches) "一致" else "不一致"
            "${item.item.id}[${item.item.index}]\n  $current → ${item.item.value}（$mark）"
          }
      }
    }
    .joinToString("\n\n")
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TweaksList() {
  val defaultTerminalText = stringResource(R.string.default_terminal_output)
  val context = LocalContext.current
  val store = remember { SafetyStore(context.filesDir) }
  remember { Lang.load(context) }
  val access = remember { RootNvAccess() }

  val listState = rememberLazyListState()
  var outputText by rememberSaveable { mutableStateOf(defaultTerminalText) }
  val allowTweaks = InferDevice.shouldAllowTweaks()
  var isLoadingTweaksState by rememberSaveable { mutableStateOf(allowTweaks) }
  var tweakStateLoadingProgress by rememberSaveable { mutableIntStateOf(0) }
  var tweaksState by remember { mutableStateOf<Map<String, TweakState>>(mapOf()) }
  var snapshots by remember { mutableStateOf<List<Snapshot>>(emptyList()) }

  // Dialog state
  var detailTweak by remember { mutableStateOf<NvItemTweak?>(null) }
  var applyTweak by remember { mutableStateOf<NvItemTweak?>(null) }
  var restoreTweak by remember { mutableStateOf<NvItemTweak?>(null) }
  var exportJson by remember { mutableStateOf<String?>(null) }
  var historyText by remember { mutableStateOf<String?>(null) }
  var busy by rememberSaveable { mutableStateOf(false) }

  val allTweaks = AllTweaks.entries
  val flatTweaks = remember { allTweaks.flatMap { it.value }.filterIsInstance<NvItemTweak>() }
  val tweaksCount = flatTweaks.size

  val outputVerticalScrollState = rememberScrollState()
  val outputHorizontalScrollState = rememberScrollState()
  val scope = rememberCoroutineScope()
  val device = remember { InferDevice.getDevice().first }

  fun appendToOutput(text: String) {
    scope.launch { outputText = outputText + text + "\n" }
  }

  fun refreshTweak(tweak: NvItemTweak) {
    scope.launch {
      val state = withContext(Dispatchers.IO) { evaluateTweak(tweak, access) }
      tweaksState = tweaksState + (tweak.name to state)
      snapshots = withContext(Dispatchers.IO) { store.loadSnapshots() }
    }
  }

  LaunchedEffect(isLoadingTweaksState) {
    if (!isLoadingTweaksState) return@LaunchedEffect
    val loaded =
      withContext(Dispatchers.IO) {
        flatTweaks.associate { tweak ->
          Thread.sleep(50L)
          tweakStateLoadingProgress += 1
          tweak.name to evaluateTweak(tweak, access)
        }
      }
    tweaksState = loaded
    snapshots = withContext(Dispatchers.IO) { store.loadSnapshots() }
    isLoadingTweaksState = false
  }

  LaunchedEffect(outputText) {
    withContext(Dispatchers.Main) {
      outputVerticalScrollState.animateScrollTo(outputVerticalScrollState.maxValue)
      outputHorizontalScrollState.animateScrollTo(0)
    }
  }

  if (isLoadingTweaksState) {
    Dialog(onDismissRequest = {}) {
      Surface(modifier = Modifier.clip(RoundedCornerShape(8.dp))) {
        Column(modifier = Modifier.padding(24.dp).fillMaxWidth()) {
          Text(
            stringResource(
              R.string.loading_tweak_states_dialog,
              tweakStateLoadingProgress,
              tweaksCount,
            ),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(bottom = 8.dp),
          )
          Text(
            "モデムの設定値（NV）を読み取っています。書き込みはしていません。",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 16.dp),
          )
          LinearProgressIndicator(
            progress = { tweakStateLoadingProgress.toFloat() / tweaksCount },
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }
    }
  }

  // --- Detail dialog (read-only) ---
  detailTweak?.let { tweak ->
    val state = tweaksState[tweak.name]
    AlertDialog(
      onDismissRequest = { detailTweak = null },
      title = { Text(Lang.tweakName(tweak)) },
      text = {
        Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
          Text(stateLabelJa(state), fontWeight = FontWeight.Bold)
          Text(
            "「現在」は今モデムに入っている値、「tweak値」はこの項目を適用すると書き込まれる値です。",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(vertical = 8.dp),
          )
          SelectionContainer {
            Text(
              state?.let { itemLinesJa(it) } ?: "読み取り中…",
              style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            )
          }
        }
      },
      confirmButton = { TextButton(onClick = { detailTweak = null }) { Text("閉じる") } },
    )
  }

  // --- Apply preview dialog ---
  applyTweak?.let { tweak ->
    val state = tweaksState[tweak.name]
    val conflicts = remember(tweak) { conflictsFor(tweak, flatTweaks) }
    var slotSelection by remember(tweak) { mutableStateOf(SlotSelection.BOTH) }
    val hasDsItems = tweak.nvItems.any { it.isDsItem() }
    val targetIds =
      remember(tweak, slotSelection) {
        filterBySlot(tweak.nvItems, slotSelection).map { it.id to it.index }.toSet()
      }
    AlertDialog(
      onDismissRequest = { if (!busy) applyTweak = null },
      title = { Text("適用前の確認") },
      text = {
        Column(modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
          Text(Lang.tweakName(tweak), fontWeight = FontWeight.Bold)
          Text(
            "適用すると、下の値がモデムに書き込まれます。適用前の値は自動で保存（スナップショット）され、あとから「元に戻す」で書き戻せます。",
            modifier = Modifier.padding(vertical = 8.dp),
          )
          if (conflicts.isNotEmpty()) {
            Text(
              "⚠ 競合警告: 次の項目と同じ場所を書き換えます。後から適用した方が勝ちます。\n" +
                conflicts.joinToString("\n") {
                  "・${if (it.firstName == tweak.name) it.secondName else it.firstName}（共通 ${it.sharedKeys.size} 件）"
                },
              color = MaterialTheme.colorScheme.error,
              modifier = Modifier.padding(bottom = 8.dp),
            )
          }
          if (hasDsItems) {
            Text("適用先スロット", fontWeight = FontWeight.Bold)
            Row(verticalAlignment = Alignment.CenterVertically) {
              listOf(
                SlotSelection.SLOT1 to "SIM1",
                SlotSelection.SLOT2 to "SIM2",
                SlotSelection.BOTH to "両方",
              ).forEach { (selection, label) ->
                RadioButton(
                  selected = slotSelection == selection,
                  onClick = { slotSelection = selection },
                  enabled = !busy,
                )
                Text(label, modifier = Modifier.padding(end = 8.dp))
              }
            }
            Text(
              "SIM1は無印の項目、SIM2は_DS付きの項目を書き換えます。" +
                "両スロット共通の項目はどちらを選んでも書き込まれます。",
              style = MaterialTheme.typography.bodySmall,
              modifier = Modifier.padding(bottom = 8.dp),
            )
          }
          SelectionContainer {
            Text(
              state?.let {
                itemLinesJa(it.copy(items = it.items.filter { i -> (i.item.id to i.item.index) in targetIds }))
              } ?: "読み取り中…",
              style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            )
          }
        }
      },
      confirmButton = {
        Button(
          enabled = !busy && state != null,
          onClick = {
            busy = true
            scope.launch {
              val result =
                withContext(Dispatchers.IO) { applyWithSnapshot(tweak, access, selection = slotSelection) }
              withContext(Dispatchers.IO) {
                store.saveSnapshot(result.snapshot)
                store.appendHistory(
                  HistoryEntry(
                    System.currentTimeMillis(),
                    "apply",
                    tweak.name,
                    result.success,
                    "${result.verifiedCount}/${result.totalCount} verified, slot=$slotSelection",
                  )
                )
              }
              appendToOutput(
                "${if (result.success) "Success" else "Failure"} - 適用 ${tweak.name}: " +
                  "読み返し確認 ${result.verifiedCount}/${result.totalCount}\n${result.output}\n${"-".repeat(32)}"
              )
              busy = false
              applyTweak = null
              refreshTweak(tweak)
            }
          },
        ) { Text(if (busy) "適用中…" else "保存して適用する") }
      },
      dismissButton = {
        TextButton(enabled = !busy, onClick = { applyTweak = null }) { Text("やめる") }
      },
    )
  }

  // --- Restore preview dialog ---
  restoreTweak?.let { tweak ->
    val snapshot = snapshots.lastOrNull { it.tweakName == tweak.name }
    AlertDialog(
      onDismissRequest = { if (!busy) restoreTweak = null },
      title = { Text("元に戻す前の確認") },
      text = {
        Column(modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
          Text(Lang.tweakName(tweak), fontWeight = FontWeight.Bold)
          if (snapshot == null) {
            Text("保存された適用前の値がありません。このアプリで適用したときに自動保存された分だけ戻せます。")
          } else {
            Text(
              "適用前に保存した値（${SafetyJson.isoTime(snapshot.timestampMs)}）を書き戻し、読み返して確認します。" +
                "保存時に読めなかった項目は戻せないので飛ばします。",
              modifier = Modifier.padding(vertical = 8.dp),
            )
            SelectionContainer {
              Text(
                snapshot.items.joinToString("\n") { item ->
                  "・${item.item.id}[${item.item.index}] → ${item.currentValue ?: "読めなかったため対象外"}"
                },
                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
              )
            }
          }
        }
      },
      confirmButton = {
        Button(
          enabled = !busy && snapshot != null,
          onClick = {
            if (snapshot == null) return@Button
            busy = true
            scope.launch {
              val result = withContext(Dispatchers.IO) { restoreSnapshot(snapshot, access) }
              withContext(Dispatchers.IO) {
                store.appendHistory(
                  HistoryEntry(
                    System.currentTimeMillis(),
                    "restore",
                    tweak.name,
                    result.success,
                    "${result.verifiedCount}/${result.restoredCount} verified, " +
                      "${result.skippedUnreadable} skipped",
                  )
                )
              }
              appendToOutput(
                "${if (result.success) "Success" else "Failure"} - 復元 ${tweak.name}: " +
                  "読み返し確認 ${result.verifiedCount}/${result.restoredCount}、対象外 ${result.skippedUnreadable} 件\n" +
                  "${result.output}\n${"-".repeat(32)}"
              )
              busy = false
              restoreTweak = null
              refreshTweak(tweak)
            }
          },
        ) { Text(if (busy) "復元中…" else "元に戻す") }
      },
      dismissButton = {
        TextButton(enabled = !busy, onClick = { restoreTweak = null }) { Text("やめる") }
      },
    )
  }

  // --- Export dialog ---
  exportJson?.let { json ->
    AlertDialog(
      onDismissRequest = { exportJson = null },
      title = { Text("NV状態JSON") },
      text = {
        Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
          Text(
            "全項目の現在値と一致状態です。キャプチャ前後に残すと、後から状態を証明できます。",
            modifier = Modifier.padding(bottom = 8.dp),
          )
          SelectionContainer {
            Text(json, style = TextStyle(fontFamily = FontFamily.Monospace))
          }
        }
      },
      confirmButton = {
        Button(
          onClick = {
            val intent =
              Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_TEXT, json)
                putExtra(Intent.EXTRA_SUBJECT, "nv-state.json")
              }
            context.startActivity(Intent.createChooser(intent, "NV状態JSONを共有"))
          }
        ) { Text("共有する") }
      },
      dismissButton = { TextButton(onClick = { exportJson = null }) { Text("閉じる") } },
    )
  }

  // --- History dialog ---
  historyText?.let { text ->
    AlertDialog(
      onDismissRequest = { historyText = null },
      title = { Text("適用・復元の履歴") },
      text = {
        Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
          SelectionContainer { Text(text) }
        }
      },
      confirmButton = { TextButton(onClick = { historyText = null }) { Text("閉じる") } },
    )
  }

  Column(modifier = Modifier.fillMaxSize()) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      OutlinedButton(
        enabled = !isLoadingTweaksState,
        onClick = {
          exportJson =
            SafetyJson.exportStatesJson(
              flatTweaks.mapNotNull { tweaksState[it.name] },
              System.currentTimeMillis(),
            )
        },
      ) { Text("NV状態JSON") }
      OutlinedButton(
        onClick = {
          scope.launch {
            val entries = withContext(Dispatchers.IO) { store.loadHistory() }
            historyText =
              if (entries.isEmpty()) "まだ履歴はありません。"
              else
                entries.reversed().joinToString("\n") { e ->
                  "${SafetyJson.isoTime(e.timestampMs)} ${if (e.action == "apply") "適用" else "復元"} " +
                    "${e.tweakName} ${if (e.success) "成功" else "失敗"} (${e.detail})"
                }
          }
        }
      ) { Text("履歴") }
    }

    LazyColumn(
      modifier = Modifier.fillMaxSize().weight(66f),
      state = listState,
      content = {
        if (!allowTweaks) {
          item {
            Surface(
              modifier =
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                  .clip(RoundedCornerShape(8.dp)),
              tonalElevation = 2.dp,
              shadowElevation = 2.dp,
            ) {
              Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.padding(16.dp),
              ) {
                Text(
                  stringResource(R.string.tweaks_disabled_main),
                  textAlign = TextAlign.Center,
                  fontWeight = FontWeight.Bold,
                )
                Text(
                  stringResource(R.string.tweaks_disabled_supporting_1),
                  textAlign = TextAlign.Center,
                  style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                  stringResource(R.string.tweaks_disabled_supporting_2),
                  textAlign = TextAlign.Center,
                  style = MaterialTheme.typography.bodyMedium,
                )
              }
            }
          }
        }

        allTweaks.forEach { (category, tweaks) ->
          stickyHeader(key = category) { TweaksCategoryHeader(category = Lang.category(category)) }
          items(tweaks.filter { it.isTweakCompatible(device) }) { tweak ->
            if (tweak is NvItemTweak) {
              TweaksListItem(
                tweak = tweak,
                enabled = allowTweaks && !busy,
                state = tweaksState[tweak.name],
                hasSnapshot = snapshots.any { it.tweakName == tweak.name },
                onDetail = { detailTweak = tweak },
                onApply = { applyTweak = tweak },
                onRestore = { restoreTweak = tweak },
              )
            }
          }
        }
      },
    )

    Box(
      modifier =
        Modifier.weight(34f)
          .background(Color.Black)
          .fillMaxSize()
          .verticalScroll(outputVerticalScrollState)
          .horizontalScroll(outputHorizontalScrollState),
    ) {
      SelectionContainer {
        Text(
          text = outputText,
          modifier = Modifier.padding(8.dp),
          color = Color.White,
          style =
            TextStyle(
              fontFamily = FontFamily.Monospace,
              fontWeight = FontWeight.Normal,
              fontSize = MaterialTheme.typography.bodyMedium.fontSize,
            ),
        )
      }
    }
  }
}

@Composable
fun TweaksCategoryHeader(modifier: Modifier = Modifier, category: String) {
  Surface(modifier = modifier.fillMaxWidth()) {
    Row(modifier = modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
      Text(text = category, style = MaterialTheme.typography.titleMedium)
    }
  }
}

@Composable
fun TweaksListItem(
  modifier: Modifier = Modifier,
  tweak: NvItemTweak,
  enabled: Boolean,
  state: TweakState?,
  hasSnapshot: Boolean,
  onDetail: () -> Unit,
  onApply: () -> Unit,
  onRestore: () -> Unit,
) {
  Surface {
    Column(modifier = modifier.padding(vertical = 12.dp, horizontal = 16.dp)) {
      Text(
        text = Lang.tweakName(tweak),
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(bottom = 4.dp),
      )
      Text(text = Lang.tweakDescription(tweak), style = MaterialTheme.typography.bodyMedium)
      Text(
        text = stateLabelJa(state),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(vertical = 6.dp),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onDetail) { Text("詳細") }
        Button(
          enabled = enabled && state?.state != TweakMatchState.FULL,
          onClick = onApply,
        ) { Text("適用…") }
        OutlinedButton(enabled = enabled && hasSnapshot, onClick = onRestore) {
          Text("元に戻す…")
        }
      }
      if (!hasSnapshot) {
        Text(
          "適用前の保存が無いため「元に戻す」は使えません（このアプリで適用すると自動保存されます）。",
          style = MaterialTheme.typography.bodySmall,
          modifier = Modifier.padding(top = 4.dp),
        )
      }
    }
  }
}

@Composable
@Preview
private fun TweaksListPreview() {
  ShannonModemTweaksTheme { TweaksList() }
}
