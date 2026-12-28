package app.booruhub

import androidx.compose.runtime.mutableIntStateOf
import androidx.core.content.edit

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun downloadSize(code: Int, range: String?, offset: Long, length: Long, expected: Long): Long {
    val total = if (code == 206) {
        val fields = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range.orEmpty())?.groupValues
        val end = fields?.get(2)?.toLongOrNull()
        val size = fields?.get(3)?.toLongOrNull()
        if (fields?.get(1)?.toLongOrNull() != offset || end == null || size == null || end < offset ||
            end >= size || length >= 0 && length != end - offset + 1) throw ApiError("неверный диапазон докачки")
        size
    } else length
    if (total == 0L || total > 0 && expected > 0 && expected != total) throw ApiError("размер ответа не совпадает с оригиналом")
    return if (total > 0) total else expected
}

internal fun poolFolder(title: String): String =
    title.map { if (it.isISOControl() || it in """/\:*?"<>|""") '_' else it }
        .joinToString("")
        .trim()
        .trimStart('.')
        .take(64)
        .trimEnd { it == '.' || it.isWhitespace() || it.isHighSurrogate() }
        .ifBlank { "Пул" }

enum class DlState { Queued, Running, Paused, Done, Failed }

/** One file in the queue; its numbers are state, so the screen follows them. */
class Dl(
    val postId: Long,
    val file: String,
    val url: String,
    val thumb: String?,
    val isVideo: Boolean,
    val site: String = "e621",
    val expected: Long = 0,
    val pool: String? = null,
    val folder: String? = null,
) {
    val key get() = if (pool == null) "$postId" else "$pool/$postId"
    val tempName = if (pool == null) file else java.util.UUID.randomUUID().toString()
    var state by mutableStateOf(DlState.Queued)
    var done by mutableLongStateOf(0L)
    var total by mutableLongStateOf(0L)
    var speed by mutableLongStateOf(0L)
    var error by mutableStateOf<String?>(null)
    var uri by mutableStateOf<String?>(null)
    var finishedAt = 0L
    /** Set while the finished file moves to the gallery, so it moves once. */
    var publishing by mutableStateOf(false)
    var readyToSave = false
    var transfer: Job? = null
    @Volatile var call: okhttp3.Call? = null
    val lock = Mutex()
    val direct get() = pool != null || site == "danbooru" || site == "konachan"
}

/**
 * Pool exports, Danbooru and Konachan use the viewer's HTTP client. Other downloads use the Rust queue.
 * Both write resumable cache files and hand finished downloads to
 * MediaStore under Pictures/BooruHub (videos under Movies/BooruHub) — no
 * permission needed on Android 10 and later.
 */
object Downloads {
    val items = mutableStateListOf<Dl>()
    var paused by mutableStateOf(false)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var polling: Job? = null

    /**
     * The app is on screen. In the background nobody watches the progress:
     * the core is asked every 5 seconds instead of twice a second, only to
     * put finished files in the gallery.
     */
    @Volatile var shown = true
    private lateinit var app: android.app.Application

    /** Where a file grows while it downloads, so a pause can resume it. */
    private fun part(d: Dl) = File(app.cacheDir, "dl/${d.tempName}.part")

    /** One thread for the queue's calls: a pause and a start tapped in a row reach the core in that order. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val queue = Dispatchers.IO.limitedParallelism(1)

    private val transfers = Semaphore(2)

    private fun core(m: String, vararg args: Pair<String, Any?>) = scope.launch(queue) {
        runCatching { Core.request(m, *args) }
    }

    fun init(application: android.app.Application) {
        app = application
        // The queue is not kept between launches, so neither are its half-done files.
        scope.launch(queue) { File(app.cacheDir, "dl").listFiles()?.forEach { it.delete() } }
        // Finished files are remembered between launches; the queue is not.
        val prefs = app.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        runCatching {
            val a = JSONArray(prefs.getString("done", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                items.add(Dl(o.getLong("id"), o.getString("file"), o.optString("url"), o.optString("thumb").ifBlank { null }, o.optBoolean("video"), o.optString("site", "e621").ifBlank { "e621" }, pool = o.str("pool"), folder = o.str("folder")).apply {
                    state = DlState.Done; total = o.optLong("size"); done = total
                    uri = o.optString("uri").ifBlank { null }; finishedAt = o.optLong("at")
                })
            }
        }
    }

    private fun persist() {
        val a = JSONArray(items.filter { it.state == DlState.Done }.take(500).map {
            JSONObject().put("id", it.postId).put("file", it.file).put("url", it.url).put("thumb", it.thumb ?: "")
                .put("video", it.isVideo).put("site", it.site).put("size", it.total).put("uri", it.uri ?: "").put("at", it.finishedAt)
                .putOpt("pool", it.pool).putOpt("folder", it.folder)
        })
        app.getSharedPreferences("downloads", Context.MODE_PRIVATE).edit { putString("done", a.toString()) }
    }

    /** Queues a post's original file; false when it is already there. */
    fun add(p: Post): Boolean {
        val url = p.fileUrl ?: return false
        // Ids repeat across sites: the queue keys files by site and id together.
        if (items.any { it.pool == null && it.postId == p.uid && it.state != DlState.Failed }) return false
        items.firstOrNull { it.pool == null && it.postId == p.uid && it.direct && it.url == url }?.let {
            if (paused) it.state = DlState.Paused else start(it)
            return true
        }
        items.removeAll { it.pool == null && it.postId == p.uid }
        val d = Dl(p.uid, "${p.site}_${p.id}.${p.ext}", url, p.previewUrl, p.isVideo, p.site, if (p.source == Site.Konachan || p.source == Site.Danbooru && !p.isVideo) p.size else 0)
        items.add(0, d)
        if (paused) d.state = DlState.Paused else start(d)
        return true
    }

    fun addPool(pool: String, title: String, total: Int, pages: List<Pair<Int, Post>>): Int {
        val existing = items.filter { it.pool == pool }.associateBy { it.postId }
        val folder = existing.values.firstNotNullOfOrNull { it.folder } ?: poolFolder(title)
        val digits = total.toString().length.coerceAtLeast(3)
        var count = 0
        val queued = mutableListOf<Dl>()
        for ((number, post) in pages) {
            val url = post.fileUrl ?: continue
            val previous = existing[post.uid]
            if (previous != null && previous.state != DlState.Failed) continue
            val entry = if (previous != null && previous.url == url) {
                previous
            } else {
                if (previous != null) {
                    items.remove(previous)
                    part(previous).delete()
                }
                val ext = post.ext.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "bin"
                val file = "${number.toString().padStart(digits, '0')}_${post.site}_${post.id}.$ext"
                Dl(post.uid, file, url, post.previewUrl, post.isVideo, post.site,
                    expected = if (post.isVideo) 0 else post.size, pool = pool, folder = folder).also(queued::add)
            }
            if (paused) entry.state = DlState.Paused else start(entry)
            count++
        }
        items.addAll(0, queued)
        return count
    }

    private fun start(d: Dl) {
        d.state = DlState.Queued
        d.error = null
        if (d.direct) {
            d.transfer = scope.launch {
                try {
                    d.lock.withLock {
                        transfers.withPermit { withContext(Dispatchers.IO) { receive(d) } }
                    }
                    finish(d)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    d.error = "${Site.of(d.site).title} · " + when (e) {
                        is java.net.UnknownHostException -> "не найден сервер файлов"
                        is java.net.SocketTimeoutException -> "истекло время ожидания файла"
                        is java.net.ConnectException -> "нет соединения с сервером файлов"
                        else -> humanError(e)
                    }
                    d.state = DlState.Failed
                } finally {
                    if (d.transfer == coroutineContext[Job]) d.speed = 0
                }
            }
            return
        }
        scope.launch {
            try {
                withContext(queue) { Core.request("dl_start", "id" to d.postId, "url" to d.url, "part" to part(d).path) }
            } catch (e: Exception) {
                if (d.state == DlState.Queued) {
                    d.error = "Запуск · ${humanError(e)}"
                    d.state = DlState.Failed
                }
            }
        }
        poll()
    }

    // Use the viewer's proxy, DNS and cookie handling for originals.
    private suspend fun receive(d: Dl) {
        val file = part(d)
        file.parentFile?.mkdirs()
        val start = file.length()
        if (start > 0 && start == d.total && start == d.done && d.readyToSave) {
            return
        }
        val request = Request.Builder().url(d.url).header("Accept-Encoding", "identity")
        if (start > 0) request.header("Range", "bytes=$start-")
        val call = Net.client.newCall(request.build())
        d.call = call
        try {
            kotlin.coroutines.coroutineContext.ensureActive()
            withContext(Dispatchers.Main) { d.state = DlState.Running; d.done = start; d.total = d.expected }
            call.execute().use { response ->
                val body = response.body ?: throw ApiError("сервер не вернул файл")
                if (response.header("cf-mitigated") == "challenge") throw ApiError("Cloudflare не отдал файл")
                if (response.code == 416 && start > 0) {
                    file.delete()
                    throw ApiError("докачка недоступна, повторите с начала")
                }
                if (!response.isSuccessful) throw ApiError("сервер файлов вернул HTTP ${response.code}")
                val type = body.contentType()
                if (type?.type == "text" || type?.subtype == "json") throw ApiError("вместо файла пришла страница или текст ошибки")
                val offset = if (response.code == 206) start else 0L
                val total = downloadSize(response.code, response.header("Content-Range"), offset, body.contentLength(), d.expected)
                withContext(Dispatchers.Main) { d.done = offset; d.total = total }
                var done = offset
                var last = done
                var tick = android.os.SystemClock.elapsedRealtime()
                body.byteStream().use { input ->
                    java.io.FileOutputStream(file, offset > 0).use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            kotlin.coroutines.coroutineContext.ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            done += n
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - tick >= 350) {
                                withContext(Dispatchers.Main) {
                                    d.done = done; d.total = total; d.speed = (done - last) * 1000 / (now - tick)
                                }
                                tick = now
                                last = done
                            }
                        }
                    }
                }
                if (done == 0L || total > 0 && done != total) {
                    if (done > total) file.delete()
                    throw ApiError("получено $done из $total байт")
                }
                withContext(Dispatchers.Main) { d.done = done; d.total = done; d.readyToSave = true }
            }
        } finally {
            d.call = null
        }
    }

    private fun stopDirect(d: Dl) {
        d.transfer?.cancel()
        d.call?.cancel()
    }

    private fun pause(d: Dl) {
        if (d.publishing) return
        d.state = DlState.Paused
        d.speed = 0
        if (d.direct) stopDirect(d) else core("dl_pause", "id" to d.postId)
    }

    /** Follows the core's progress while anything is queued or running. */
    private fun poll() {
        if (polling?.isActive == true) return
        polling = scope.launch {
            while (items.any { !it.direct && (it.state == DlState.Queued || it.state == DlState.Running) }) {
                delay(if (shown) 500 else 5_000)
                val list = withContext(Dispatchers.IO) { runCatching { Core.request("dl_status") as? JSONArray }.getOrNull() } ?: continue
                for (i in 0 until list.length()) {
                    val st = list.getJSONObject(i)
                    val d = items.firstOrNull { !it.direct && it.postId == st.optLong("id") } ?: continue
                    if (d.direct || d.state == DlState.Paused || d.state == DlState.Done || d.state == DlState.Failed || d.publishing) continue
                    d.done = st.optLong("done"); d.total = st.optLong("total"); d.speed = st.optLong("speed")
                    when (st.optString("state")) {
                        "queued" -> d.state = DlState.Queued
                        "running" -> d.state = DlState.Running
                        "failed" -> { d.state = DlState.Failed; d.error = st.optString("error", "ошибка") }
                        // The core stopped a file the app still waits for: start it again.
                        "paused" -> start(d)
                        "done" -> finish(d)
                    }
                }
            }
        }
    }

    /** A finished file goes to the gallery; its ".part" and the core's entry go away. */
    private fun finish(d: Dl) {
        d.publishing = true
        d.state = DlState.Running
        d.speed = 0
        scope.launch {
            try {
                d.uri = withContext(Dispatchers.IO) { publish(d) }
                d.finishedAt = System.currentTimeMillis()
                d.done = d.total
                d.state = DlState.Done
                persist()
            } catch (e: Exception) {
                d.error = "Сохранение · ${humanError(e)}"
                d.state = DlState.Failed
            }
            d.publishing = false
            if (d.direct) {
                if (d.state == DlState.Done) part(d).delete()
            } else core("dl_remove", "id" to d.postId, "part" to part(d).path)
        }
    }

    private fun publish(d: Dl): String {
        val part = part(d)
        if (part.length() == 0L || d.total > 0 && part.length() != d.total) throw ApiError("файл неполный")
        val ext = d.file.substringAfterLast('.').lowercase()
        val mime = when (ext) {
            "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
            "webm" -> "video/webm"; "mp4" -> "video/mp4"
            else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
        val video = mime.startsWith("video/")
        val image = mime.startsWith("image/")
        // A file that is neither (a flash game, an archive) goes to Downloads:
        // the gallery takes only pictures and videos.
        val (collection, dir) = when {
            d.folder != null -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
            video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
            image -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, d.file)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH,
                if (d.folder == null) "$dir/BooruHub" else "$dir/BooruHub/${poolFolder(d.folder)}")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = app.contentResolver
        val uri = resolver.insert(collection, values) ?: throw ApiError("галерея не приняла файл")
        try {
            val out = resolver.openOutputStream(uri) ?: throw ApiError("галерея не открыла файл на запись")
            out.use { o -> part.inputStream().use { it.copyTo(o) } }
            val updated = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            if (updated != 1) throw ApiError("Android не опубликовал файл")
            val size = resolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            if (size == null || size >= 0 && size != part.length()) throw ApiError("не удалось проверить сохранённый файл")
        } catch (e: Exception) {
            // No empty entry left behind in the gallery.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri.toString()
    }

    fun open(ctx: Context, d: Dl, hub: Hub) {
        scope.launch {
            val uri = d.uri?.let(Uri::parse)
            val exists = uri != null && withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize != 0L } == true }.getOrDefault(false)
            }
            if (!exists) {
                d.state = DlState.Failed
                d.error = "Файл недоступен. Скачайте его заново"
                persist()
                hub.say(d.error.orEmpty())
            } else runCatching {
                ctx.startActivity(Intent(Intent.ACTION_VIEW).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }.onFailure { hub.say("Нечем открыть файл") }
        }
    }

    fun pauseAll() {
        paused = true
        items.filter { it.state == DlState.Running || it.state == DlState.Queued }.forEach(::pause)
    }

    fun resumeAll() {
        paused = false
        items.filter { it.state == DlState.Paused }.forEach(::start)
    }

    fun toggle(d: Dl) = when (d.state) {
        DlState.Running, DlState.Queued -> pause(d)
        DlState.Paused, DlState.Failed -> start(d)
        DlState.Done -> Unit
    }

    /** Clears what the chosen tab shows; files already saved stay in the gallery. */
    fun clear(tab: Int) {
        val drop = items.filter { !it.publishing && inTab(it, tab) }
        drop.filter { it.state != DlState.Done }.forEach {
            if (it.direct) {
                stopDirect(it)
                part(it).delete()
            } else core("dl_remove", "id" to it.postId, "part" to part(it).path)
        }
        items.removeAll(drop)
        persist()
    }
}

internal fun inTab(d: Dl, tab: Int) = when (tab) {
    0 -> d.state == DlState.Queued || d.state == DlState.Running || d.state == DlState.Paused
    1 -> d.state == DlState.Done
    else -> d.state == DlState.Failed
}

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
fun BottomButton(text: String, fg: Color, bg: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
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

