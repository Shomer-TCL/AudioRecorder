/*
 * Shomer Recorder: key-driven UI for a flip phone, built on the engine of
 * Dimowner's Audio Recorder (https://github.com/Dimowner/AudioRecorder, Apache-2.0).
 */
package com.dimowner.audiorecorder.shomer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dimowner.audiorecorder.v2.audio.RecordingState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ShomerScreen(vm: ShomerViewModel) {
    val st = vm.state.value
    val c = shomerColors(st.themeIndex, st.dark)
    Column(Modifier.fillMaxSize().background(c.background)) {
        TabBar(st, c)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (st.tab) {
                Tab.RECORD -> RecordScreen(st, c)
                Tab.PLAY -> PlayScreen(st, c)
            }
            st.topOverlay?.let { OverlayView(it, c, vm) }
            st.message?.let { msg ->
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(6.dp)
                        .background(Color(0xE6000000)).padding(horizontal = 8.dp, vertical = 4.dp),
                ) { Text(msg, color = Color.White, fontSize = 14.sp, maxLines = 2) }
            }
        }
        SoftKeys(softLeft(st), centreLabel(st), softRight(st), c)
    }
}

private fun softLeft(st: ShomerState): String = when (val o = st.topOverlay) {
    null -> "Menu"
    is Overlay.Rename -> "Save"
    is Overlay.Trash -> "Menu"
    is Overlay.Menu -> ""
    is Overlay.Info -> ""
}

private fun centreLabel(st: ShomerState): String = when (val o = st.topOverlay) {
    is Overlay.Menu -> "Select"
    is Overlay.Trash -> if (o.records.isEmpty()) "" else "Open"
    is Overlay.Rename -> "Save"
    is Overlay.Info -> "OK"
    null -> when (st.tab) {
        Tab.RECORD -> if (st.isRecording) "Stop" else "Record"
        Tab.PLAY -> when {
            st.records.isEmpty() -> ""
            st.selectMode -> "Mark"
            st.records.getOrNull(st.selected)?.id == st.playingId -> if (st.isPaused) "Play" else "Pause"
            else -> "Play"
        }
    }
}

private fun softRight(st: ShomerState): String = when (st.topOverlay) {
    is Overlay.Menu, is Overlay.Trash -> "Back"
    is Overlay.Rename -> "Cancel"
    is Overlay.Info -> "Back"
    null -> when (st.tab) {
        Tab.RECORD -> if (st.isRecording) (if (st.recState.isPaused()) "Resume" else "Pause") else ""
        Tab.PLAY -> when {
            st.undoIds.isNotEmpty() -> "Undo"
            st.selectMode -> "Delete (${st.checkedIds.size})"
            st.records.isNotEmpty() -> "Delete"
            else -> ""
        }
    }
}

@Composable
private fun TabBar(st: ShomerState, c: ShomerColors) {
    Row(Modifier.fillMaxWidth().background(c.bar)) {
        listOf(Tab.RECORD to "Record", Tab.PLAY to "Play").forEach { (tab, label) ->
            val on = st.tab == tab
            Box(
                Modifier.weight(1f).background(if (on) c.highlight else c.bar).padding(vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, color = if (on) c.highlightText else c.subText, fontSize = 16.sp,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun SoftKeys(left: String, centre: String, right: String, c: ShomerColors) {
    Row(
        Modifier.fillMaxWidth().background(c.bar).padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(left, Modifier.weight(1f), color = c.barText, fontSize = 15.sp, maxLines = 1)
        Text(centre, Modifier.weight(1f), color = c.barText, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 1)
        Text(right, Modifier.weight(1f), color = c.barText, fontSize = 15.sp, textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun RecordScreen(st: ShomerState, c: ShomerColors) {
    val rs = st.recState
    val status = when {
        rs.recordingState == RecordingState.PAUSED || rs.isPaused() -> "Paused"
        st.isRecording -> "Recording"
        st.lastSaved != null -> "Saved"
        else -> "Ready"
    }
    Column(
        Modifier.fillMaxSize().padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        Text(
            status, fontSize = 18.sp, fontWeight = FontWeight.Bold,
            color = if (st.isRecording && !rs.isPaused()) Color(0xFFFF5252) else c.text,
        )
        Text(
            formatTime(if (st.isRecording) rs.durationMills else 0), fontSize = 40.sp,
            fontFamily = FontFamily.Monospace, color = c.text,
        )
        Meter(if (st.isRecording && !rs.isPaused()) st.level else 0f, c)
        if (!st.isRecording && st.lastSaved != null) {
            Text(st.lastSaved, color = c.subText, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(st.formatLine, color = c.subText, fontSize = 14.sp, maxLines = 1)
        Text("Time left: " + formatTimeLeft(st.timeLeftSec), color = c.subText, fontSize = 14.sp)
    }
}

@Composable
private fun Meter(level: Float, c: ShomerColors) {
    Box(Modifier.fillMaxWidth().height(12.dp).background(c.track)) {
        Box(
            Modifier.fillMaxWidth(level.coerceIn(0f, 1f)).height(12.dp)
                .background(if (level > 0.9f) Color(0xFFFF5252) else c.accent),
        )
    }
}

@Composable
private fun PlayScreen(st: ShomerState, c: ShomerColors) {
    Column(Modifier.fillMaxSize()) {
        if (st.isPlaybackActive) {
            val r = st.records.firstOrNull { it.id == st.playingId }
            Column(Modifier.fillMaxWidth().background(c.bar).padding(horizontal = 6.dp, vertical = 4.dp)) {
                Text(
                    (if (st.isPaused) "❚❚ " else "▶ ") + (r?.name ?: ""), color = c.barText, fontSize = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                val frac = if (st.durationMs > 0) st.positionMs.toFloat() / st.durationMs else 0f
                Box(Modifier.fillMaxWidth().height(6.dp).background(c.track)) {
                    Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f)).height(6.dp).background(c.accent))
                }
                Row(Modifier.fillMaxWidth()) {
                    Text(formatTime(st.positionMs) + " / " + formatTime(st.durationMs), color = c.barText, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("${st.speed.value}x".replace(".0x", "x"), color = c.barText, fontSize = 13.sp)
                }
            }
        }
        if (st.records.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No recordings yet", color = c.subText, fontSize = 16.sp)
            }
            return
        }
        val listState = rememberLazyListState()
        LaunchedEffect(st.selected, st.records.size) {
            val first = listState.firstVisibleItemIndex
            val visible = listState.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
            if (st.selected < first || st.selected >= first + visible - 1) {
                listState.scrollToItem((st.selected - (visible - 2).coerceAtLeast(0)).coerceAtLeast(0).coerceAtMost(st.selected))
            }
        }
        val df = remember { SimpleDateFormat("d MMM HH:mm", Locale.getDefault()) }
        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            itemsIndexed(st.records, key = { _, r -> r.id }) { i, r ->
                val on = i == st.selected
                val fg = if (on) c.highlightText else c.text
                Row(
                    Modifier.fillMaxWidth().background(if (on) c.highlight else Color.Transparent)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val mark = when {
                        st.selectMode -> if (r.id in st.checkedIds) "☑ " else "☐ "
                        r.id == st.playingId -> if (st.isPaused) "❚❚ " else "▶ "
                        else -> ""
                    }
                    Column(Modifier.weight(1f)) {
                        Text(mark + r.name, color = fg, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            formatTime(r.durationMills) + "  ·  " + df.format(Date(r.created)),
                            color = if (on) fg else c.subText, fontSize = 13.sp, maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayView(o: Overlay, c: ShomerColors, vm: ShomerViewModel) {
    Column(Modifier.fillMaxSize().background(c.background)) {
        val title = when (o) {
            is Overlay.Menu -> o.title
            is Overlay.Info -> o.title
            is Overlay.Rename -> "Rename"
            is Overlay.Trash -> "Trash"
        }
        Text(
            title, color = c.barText, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().background(c.bar).padding(horizontal = 6.dp, vertical = 3.dp),
        )
        when (o) {
            is Overlay.Menu -> SelectList(o.items.size, o.selected, c) { i, on ->
                val it = o.items[i]
                val fg = if (on) c.highlightText else c.text
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (it.checked) Text("● ", color = c.accent, fontSize = 16.sp)
                    Column(Modifier.weight(1f)) {
                        Text(it.label, color = fg, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        it.value?.let { v ->
                            Text(v, color = if (on) fg else c.subText, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (it.opensSub) Text(" ›", color = fg, fontSize = 16.sp)
                }
            }
            is Overlay.Trash -> if (o.records.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Trash is empty", color = c.subText, fontSize = 16.sp)
                }
            } else SelectList(o.records.size, o.selected, c) { i, on ->
                val r = o.records[i]
                val fg = if (on) c.highlightText else c.text
                Column {
                    Text(r.name, color = fg, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(formatTime(r.durationMills), color = if (on) fg else c.subText, fontSize = 13.sp)
                }
            }
            is Overlay.Info -> {
                val listState = rememberLazyListState()
                LaunchedEffect(o.top) { listState.scrollToItem(o.top) }
                LazyColumn(Modifier.fillMaxSize().padding(6.dp), state = listState) {
                    itemsIndexed(o.lines) { _, line ->
                        Text(line, color = c.text, fontSize = 14.sp, modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
            is Overlay.Rename -> {
                val fr = remember { FocusRequester() }
                LaunchedEffect(Unit) { fr.requestFocus() }
                Column(Modifier.padding(8.dp)) {
                    BasicTextField(
                        value = o.text,
                        onValueChange = { vm.setRenameText(it) },
                        singleLine = true,
                        textStyle = TextStyle(color = c.text, fontSize = 16.sp),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier.fillMaxWidth().background(c.highlight).padding(6.dp).focusRequester(fr),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("Back deletes a letter.", color = c.subText, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun SelectList(count: Int, selected: Int, c: ShomerColors, row: @Composable (Int, Boolean) -> Unit) {
    val listState = rememberLazyListState()
    LaunchedEffect(selected) {
        val first = listState.firstVisibleItemIndex
        val visible = listState.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
        if (selected < first || selected >= first + visible - 1) {
            listState.scrollToItem((selected - (visible - 2).coerceAtLeast(0)).coerceAtLeast(0).coerceAtMost(selected))
        }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        items(count) { i ->
            val on = i == selected
            Box(
                Modifier.fillMaxWidth().background(if (on) c.highlight else Color.Transparent)
                    .padding(horizontal = 6.dp, vertical = 5.dp),
            ) { row(i, on) }
        }
    }
}

@Suppress("unused")
private val keepWidth = Modifier.width(0.dp)
