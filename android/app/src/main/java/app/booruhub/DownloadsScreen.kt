package app.booruhub

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage

/** The design's downloads: speed up top, three tabs, cards with a bar, two buttons below. */
@Composable
fun DownloadsScreen(hub: Hub) {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    val list = Downloads.items
    val speed = list.filter { it.state == DlState.Running }.sumOf { it.speed }
    val counts = (0..2).map { t -> list.count { inTab(it, t) } }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text("Загрузки", style = T.title.copy(fontSize = 22.sp), modifier = Modifier.weight(1f))
            Text(
                if (speed > 0) "${bytes(speed)}/s" else if (Downloads.paused) "пауза" else "",
                style = T.mono.copy(fontSize = 12.sp, color = if (speed > 0) C.Good else C.N500),
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Chip("Текущие · ${counts[0]}", tab == 0) { tab = 0 }
            Chip("Готовые · ${counts[1]}", tab == 1) { tab = 1 }
            Chip("Ошибки · ${counts[2]}", tab == 2, C.Bad) { tab = 2 }
        }
        Spacer(Modifier.height(12.dp))

        val shown = list.filter { inTab(it, tab) }
        Box(Modifier.weight(1f)) {
            if (shown.isEmpty()) {
                Text(
                    when (tab) {
                        0 -> "Откройте пост и нажмите «Скачать», чтобы добавить файл в очередь."
                        1 -> "Пока ничего не скачано"
                        else -> "Ошибок загрузки нет"
                    },
                    style = T.small, textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                items(shown, key = { it.key }) { d ->
                    DlCard(d) {
                        if (d.state == DlState.Done) {
                            Downloads.open(ctx, d, hub)
                        } else Downloads.toggle(d)
                    }
                }
            }
        }

        val canClear = shown.any { !it.publishing }
        val canPause = tab == 0 && shown.any {
            if (Downloads.paused) it.state == DlState.Paused else it.state in listOf(DlState.Running, DlState.Queued)
        }
        var confirmClear by remember(tab) { mutableStateOf(false) }
        if (confirmClear) ConfirmDialog(
            "Очистить очередь?",
            "Текущие загрузки будут отменены. Скачанные файлы останутся в галерее.",
            "Очистить",
            { confirmClear = false },
        ) {
            confirmClear = false
            Downloads.clear(tab)
        }
        if (canClear || canPause) Row(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, C.Bg)))
                .abovePill()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (canPause) BottomButton(if (Downloads.paused) "Продолжить" else "Пауза всех", C.Text, C.Tint, Modifier.weight(1f)) {
                if (Downloads.paused) Downloads.resumeAll() else Downloads.pauseAll()
            }
            if (canClear) BottomButton("Очистить", C.Bad, C.Bad.copy(alpha = 0.14f), Modifier.weight(1f)) {
                if (tab == 0) confirmClear = true else Downloads.clear(tab)
            }
        } else Spacer(Modifier.abovePill())
    }
}

@Composable
private fun BottomButton(text: String, fg: Color, bg: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(50.dp).clip(RoundedCornerShape(18.dp)).background(bg).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = T.card.copy(fontSize = 14.sp, color = fg)) }
}

@Composable
private fun DlCard(d: Dl, onClick: () -> Unit) {
    val frac = if (d.total > 0) (d.done.toFloat() / d.total).coerceIn(0f, 1f) else 0f
    val (pct, pctColor, barColor) = when (d.state) {
        DlState.Done -> Triple("100%", C.Good, C.Good)
        DlState.Failed -> Triple("—", C.Bad, C.Bad)
        DlState.Running -> Triple("${(frac * 100).toInt()}%", C.Violet300, C.Violet)
        else -> Triple("${(frac * 100).toInt()}%", C.N500, C.N600)
    }
    val stateText = when (d.state) {
        DlState.Queued -> "в очереди"
        DlState.Running -> if (d.publishing) "сохранение в галерею" else "загрузка"
        DlState.Paused -> "пауза · тап — продолжить"
        DlState.Done -> "готово · ${ago(d.finishedAt)}"
        DlState.Failed -> "тап — повторить"
    }
    val meta = when (d.state) {
        DlState.Failed -> d.error ?: "ошибка"
        DlState.Done -> bytes(d.total)
        else -> "${bytes(d.done)} / ${if (d.total > 0) bytes(d.total) else "?"}" + if (d.speed > 0) " · ${bytes(d.speed)}/s" else ""
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(S.card)
            .background(C.Surface)
            .border(1.dp, Color(0x0DFFFFFF), S.card)
            .clickable(onClick = onClick)
            .padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Box(Modifier.width(52.dp).height(66.dp).clip(RoundedCornerShape(11.dp)).background(C.Raised)) {
            if (d.thumb != null) AsyncImage(d.thumb, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(d.file, style = T.mono.copy(fontSize = 12.sp, color = C.Text), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(pct, style = T.mono.copy(fontSize = 10.5.sp, color = pctColor, fontWeight = FontWeight.SemiBold))
            }
            d.folder?.let { Text(it, style = T.tiny, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(meta, style = T.mono.copy(fontSize = 10.5.sp, color = if (d.error != null) C.Bad else C.N500), maxLines = if (d.error != null) 4 else 1, overflow = TextOverflow.Ellipsis)
            Box(Modifier.fillMaxWidth().height(4.dp).clip(S.pill).background(Color(0x14FFFFFF))) {
                Box(Modifier.fillMaxWidth(if (d.state == DlState.Done) 1f else frac.coerceAtLeast(0.02f)).height(4.dp).clip(S.pill).background(barColor))
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0x0FFFFFFF)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                    Text(Site.of(d.site).title, style = T.mono.copy(fontSize = 9.5.sp, color = Site.of(d.site).color, fontWeight = FontWeight.SemiBold))
                }
                Text(stateText, style = T.mono.copy(fontSize = 10.sp, color = C.N600))
            }
        }
    }
}
