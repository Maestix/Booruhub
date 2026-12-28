package app.booruhub

import androidx.core.net.toUri

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class SettingsSection(val title: String, val hint: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Accounts("Аккаунты", "Вход, API-ключи и Cloudflare", Icons.User),
    Appearance("Оформление", "Тема, цвет, панели и сетка ленты", Icons.Grid),
    Filters("Фильтры ленты", "Рейтинги и чёрный список", Icons.Shield),
    Media("Просмотрщик", "Оригиналы, жесты и перемотка видео", Icons.Play),
    Links("Открытие ссылок", "Домены Android и «Поделиться»", Icons.External),
    Alerts("Уведомления", "Новые посты по запросам", Icons.Comment),
    Storage("Данные и память", "История, резервная копия и кэш", Icons.Folder),
    About("О приложении", "Обновления, версия и лицензия", Icons.Refresh);

    fun matches(text: String): Boolean {
        val extra = when (this) {
            Accounts -> Site.entries.joinToString(" ") { it.title } + " логин пароль выход"
            Appearance -> "форма плиток amoled амолед чёрный фон акцент скрывать панели при прокрутке колонки столбцов в ленте лента"
            Filters -> "safe questionable explicit блокировка лента рейтинг"
            Media -> "переходы по тегам теги художники вкладки новая вкладка в фоне лайк избранное двойной тап фото зум масштаб перемотка двойным тапом"
            Links -> "ссылки браузер chrome хром по умолчанию открыть ссылку"
            Alerts -> "подписки слежение"
            Storage -> "файл импорт экспорт бэкап сохранить восстановить очистить историю кеш изображений хранить последние 100 постов"
            About -> "о программе скачать проверить github автор исходный код источники новые версии"
        }
        fun normalize(s: String) = s.lowercase().replace('ё', 'е')
        return normalize("$title $hint $extra").contains(normalize(text.trim()))
    }
}

@Composable
private fun SettingsIndex(hub: Hub, cache: Long, query: String, onQuery: (String) -> Unit) {
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    Field(query, onQuery, "Найти настройку", Modifier.fillMaxWidth(), onIme = { focus.clearFocus() }, leading = Icons.Search)
    val visible = SettingsSection.entries.filter { it.matches(query) }
    if (visible.isEmpty()) Text("Ничего не найдено. Попробуйте «кэш» или «лента».", style = T.small)
    Column(Modifier.fillMaxWidth().card()) {
        visible.forEachIndexed { index, item ->
            if (index > 0) Hairline()
            val tint = when (item) {
                SettingsSection.Accounts, SettingsSection.Alerts -> C.Violet300
                SettingsSection.Appearance, SettingsSection.Storage -> C.Accent
                else -> C.Sky
            }
            Row(Modifier.fillMaxWidth().clickable { hub.settingsSection = item }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(13.dp)).background(tint.copy(alpha = 0.13f)), contentAlignment = Alignment.Center) {
                    Ico(item.icon, tint, 21.dp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(item.title, style = T.card)
                    Text(when (item) {
                        SettingsSection.Accounts -> "Подключено ${hub.logins.size + (if (hub.user != null) 1 else 0)} из ${Site.entries.count { it != Site.Konachan }} · вход и доступ к сайтам"
                        SettingsSection.Storage -> item.hint + if (cache >= 0) " · ${bytes(cache)}" else ""
                        SettingsSection.About -> "Обновления и лицензия · ${BuildConfig.VERSION_NAME}"
                        else -> item.hint
                    }, style = T.small.copy(color = C.N300, fontSize = 13.sp))
                }
                Ico(Icons.Right, C.N500, 18.dp)
            }
        }
    }
}

@Composable
private fun TilePreview(hub: Hub) {
    Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(hub.columns) { column ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                repeat(if (hub.squareTiles) 1 else 2) { row ->
                    val tall = (column + row) % 2 == 0
                    val tile = if (hub.squareTiles) Modifier.aspectRatio(1f) else Modifier.height(if (tall) 55.dp else 29.dp)
                    Box(Modifier.fillMaxWidth().then(tile).clip(RoundedCornerShape(7.dp))
                        .background((if (tall) C.Violet else C.Accent).copy(alpha = 0.3f)))
                }
            }
        }
    }
}

@Composable
fun AccountScreen(hub: Hub) {
    val section = hub.settingsSection
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    androidx.activity.compose.BackHandler(section != null && hub.page == null && hub.web == null && hub.tab == Tab.Settings) {
        hub.settingsSection = null
    }
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars).abovePill().imePadding()) {
        PageHeader(section?.title ?: "Настройки", onBack = if (section == null) null else ({ hub.settingsSection = null }))
        androidx.compose.runtime.key(section) {
            SettingsContent(hub, section, query) { query = it }
        }
    }
}

@Composable
private fun SettingsContent(hub: Hub, section: SettingsSection?, query: String, onQuery: (String) -> Unit) {
    val ctx = LocalContext.current
    var cache by remember { mutableLongStateOf(-1L) }
    var cacheTick by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(cacheTick, section) {
        if (section == null || section == SettingsSection.Storage) cache = withContext(Dispatchers.IO) {
            runCatching { SingletonImageLoader.get(ctx).diskCache?.size ?: 0L }.getOrDefault(0L)
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        if (section == null) SettingsIndex(hub, cache, query, onQuery)

        val user = hub.user
        if (section == SettingsSection.Accounts) Group("E621") {
            if (user != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier.size(38.dp).clip(RoundedCornerShape(13.dp)).background(C.Glow),
                        contentAlignment = Alignment.Center,
                    ) { Text(user.take(1).uppercase(), style = T.card.copy(color = Color.White)) }
                    Column(Modifier.weight(1f)) {
                        Text(user, style = T.card.copy(fontSize = 14.5.sp))
                        Text("e621 · API-ключ", style = T.mono.copy(fontSize = 11.sp, color = C.N500))
                    }
                }
                SettingRow("Выйти", "", labelColor = C.Bad) { hub.logout() }
            } else {
                LoginForm(hub)
            }
        }

        if (section == SettingsSection.Accounts) Group("ДРУГИЕ ИСТОЧНИКИ") {
            listOf(Site.Danbooru, Site.Gelbooru, Site.Rule34).forEachIndexed { i, s -> SiteLogin(hub, s, hairline = i > 0) }
        }

        if (section == SettingsSection.Accounts) Group("ПРОВЕРКА CLOUDFLARE") {
            for (site in Site.entries) {
                SettingRow(site.title, if (WebCookies.has(site.base, "cf_clearance")) "Есть пропуск" else "Открыть",
                    valueColor = C.Violet300, hairline = site != Site.E621) { hub.openCloudflare(site.code) }
            }
        }
        if (section == SettingsSection.Appearance) Group("ТЕМА И ПАНЕЛИ") {
            ToggleRow("Чёрный фон AMOLED", C.amoled, hairline = false) { hub.chooseTheme(black = it) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Акцент", style = T.body, modifier = Modifier.weight(1f).padding(start = 14.dp))
                C.accents.forEachIndexed { i, color ->
                    Box(Modifier.size(46.dp).clip(S.pill).clickable(onClickLabel = listOf("Розовый", "Мятный", "Голубой", "Персиковый")[i]) {
                        hub.chooseTheme(accent = i)
                    }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(30.dp).clip(S.pill).background(color), contentAlignment = Alignment.Center) {
                            if (C.accentIndex == i) Ico(Icons.Check, C.Bg, 18.dp)
                        }
                    }
                }
            }
            ToggleRow("Скрывать панели при прокрутке", hub.autoHide, onChange = hub::chooseAutoHide)
        }
        if (section == SettingsSection.Filters) Group("РЕЙТИНГИ И БЛОКИРОВКИ") {
            listOf("s" to "Safe", "q" to "Questionable", "e" to "Explicit").forEachIndexed { i, (r, label) ->
                ToggleRow(label, r in hub.ratings, hairline = i > 0) { hub.setRating(r, it) }
            }
            SettingRow("Чёрный список", "${hub.blacklist.size} ${plural(hub.blacklist.size, "правило", "правила", "правил")}", valueColor = C.Violet300) {
                hub.page = Page.Blacklist
            }
        }
        if (section == SettingsSection.Appearance) Group("СЕТКА ЛЕНТЫ") {
            TilePreview(hub)
            SettingRow("Столбцов в ленте", "${hub.columns}", valueColor = C.Violet300) {
                hub.chooseColumns(if (hub.columns == 3) 2 else 3)
            }
            SettingRow("Форма плиток", if (hub.squareTiles) "Квадратные" else "По соотношению", valueColor = C.Violet300) {
                hub.chooseSquare(!hub.squareTiles)
            }
        }
        if (section == SettingsSection.Media) Group("ПРОСМОТР") {
            ToggleRow("Оригиналы в просмотре", hub.original, hairline = false) { hub.toggleOriginal(it) }
            SettingRow("Теги и художники", hub.tagTarget.title, C.Violet300) {
                val modes = TagTarget.entries
                hub.chooseTagTarget(modes[(hub.tagTarget.ordinal + 1) % modes.size])
            }
            Text("Удерживайте тег, чтобы посмотреть описание или открыть его в фоне.", style = T.small,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp))
            SettingRow("Перемотка двойным тапом", "${hub.seekStep} с", valueColor = C.Violet300) {
                hub.chooseSeekStep(when (hub.seekStep) { 5 -> 10; 10 -> 15; else -> 5 })
            }
        }

        if (section == SettingsSection.Media) Group("ЖЕСТЫ") {
            SettingRow("Двойной тап по фото", if (hub.doubleLike) "Лайк" else "Зум", C.Accent, hairline = false) {
                hub.chooseDoubleLike(!hub.doubleLike)
            }
            Text("Касание скрывает панели, свайп вниз закрывает просмотр. Для масштаба сведите или разведите пальцы.", style = T.small, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        }
        if (section == SettingsSection.Storage) Group("ИСТОРИЯ ПРОСМОТРОВ") {
            ToggleRow("Хранить последние 100 постов", hub.recording, hairline = false, onChange = hub::chooseRecording)
            var clearing by remember { mutableStateOf(false) }
            SettingRow("История на устройстве", "Очистить", C.Bad) { clearing = true }
            if (clearing) ConfirmDialog("Очистить историю?", "Просмотренные посты исчезнут из истории на этом устройстве.", "Очистить", { clearing = false }) {
                hub.clearViewed()
                clearing = false
            }
        }
        if (section == SettingsSection.Storage) Group("КЭШ ИЗОБРАЖЕНИЙ") {
            val limit = SingletonImageLoader.get(ctx).diskCache?.maxSize ?: 0L
            if (cache >= 0 && limit > 0) {
                SettingRow("Занято", "${bytes(cache)} из ${bytes(limit)}", hairline = false)
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { (cache.toFloat() / limit).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    color = C.Violet300, trackColor = C.Tint,
                )
            }
            SettingRow("Очистить кэш", if (cache > 0) "${bytes(cache)} занято" else "пусто", valueColor = C.Bad) {
                val loader = SingletonImageLoader.get(ctx)
                loader.memoryCache?.clear()
                // Thousands of files: delete them off the main thread.
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { loader.diskCache?.clear() } }
                    cacheTick++
                    hub.say(if (result.isSuccess) "Кэш очищен" else "Не удалось очистить кэш")
                }
            }
        }

        if (section == SettingsSection.Alerts) Group("СОХРАНЁННЫЕ ЗАПРОСЫ") {
            val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted) hub.chooseNotify(true) else hub.say("Без разрешения уведомлений не будет")
            }
            ToggleRow("Новые посты по запросам", hub.notify, hairline = false) { on ->
                if (on && !Watch.allowed(ctx)) ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                else hub.chooseNotify(on)
            }
            Text(
                "Раз в час приложение проверяет сохранённые запросы со слежкой и присылает уведомление, если появилось новое.",
                style = T.small.copy(fontSize = 12.sp, color = C.N500),
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            )
        }

        if (section == SettingsSection.Storage) Group("РЕЗЕРВНАЯ КОПИЯ") {
            var keys by remember { mutableStateOf(false) }
            var restoring by remember { mutableStateOf<android.net.Uri?>(null) }
            val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) scope.launch {
                    runCatching { Backup.write(ctx, uri, keys) }
                        .onSuccess { hub.say("Копия сохранена") }
                        .onFailure { hub.say("Не сохранилось: ${it.message}") }
                }
            }
            val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> restoring = uri }
            ToggleRow("Вместе с API-ключами", keys, hairline = false) { keys = it }
            SettingRow("Сохранить в файл", "", labelColor = C.Violet300) {
                save.launch("booruhub-${java.time.LocalDate.now()}.json")
            }
            SettingRow("Восстановить из файла", "", labelColor = C.Violet300) {
                open.launch(arrayOf("application/json", "application/octet-stream", "text/plain"))
            }
            restoring?.let { uri ->
                ConfirmDialog(
                    "Восстановить копию?",
                    "Настройки, вкладки, чёрный список, запросы и коллекции заменятся теми, что в файле. Приложение перезапустится.",
                    "Восстановить", { restoring = null },
                ) {
                    restoring = null
                    hub.restoreBackup(uri)
                }
            }
        }

        if (section == SettingsSection.About) Group("ОБНОВЛЕНИЯ") {
            // Скачивать → Только сообщать → Не проверять, по кругу.
            SettingRow("Новые версии", hub.updateMode.title, valueColor = C.Violet300, hairline = false) {
                val all = UpdateMode.entries
                hub.chooseUpdateMode(all[(all.indexOf(hub.updateMode) + 1) % all.size])
            }
            val u = hub.update
            SettingRow(
                "Проверить сейчас",
                when (u) {
                    UpdateState.Checking -> "проверяю…"
                    is UpdateState.Downloading -> "скачиваю ${u.release.version}: ${(u.progress * 100).toInt()}%"
                    is UpdateState.Ready -> "${u.release.version} готова — установить"
                    is UpdateState.Found -> "есть ${u.release.version}"
                    is UpdateState.Failed -> "ошибка, ещё раз"
                    null -> "версия ${BuildConfig.VERSION_NAME}"
                },
                labelColor = C.Violet300,
            ) {
                if (u?.release != null) hub.updateOpen = true else hub.checkUpdates(manual = true)
            }
            Text(
                when (hub.updateMode) {
                    UpdateMode.Download -> "Новая версия с GitHub скачивается сама, а установку Android попросит подтвердить."
                    UpdateMode.Notify -> "При запуске приложение проверяет GitHub и сообщает, если вышла новая версия."
                    UpdateMode.Off -> "Само ничего не проверяет — только по кнопке выше."
                },
                style = T.small.copy(fontSize = 12.sp, color = C.N500),
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            )
        }

        if (section == SettingsSection.Links) Group("ССЫЛКИ НА БУРУ") {
            SettingRow("Выбрать домены в Android", "", labelColor = C.Violet300, hairline = false) {
                val action = if (android.os.Build.VERSION.SDK_INT >= 31) {
                    android.provider.Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS
                } else {
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                }
                val settings = android.content.Intent(action, "package:${ctx.packageName}".toUri())
                runCatching { ctx.startActivity(settings) }.onFailure { hub.say("Не удалось открыть настройки Android") }
            }
            Text(
                "Выберите нужные домены в настройках Android. Если ссылка осталась в браузере, нажмите «Поделиться» → BooruHub.",
                style = T.small.copy(fontSize = 12.sp, color = C.N500),
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            )
        }
        if (section == SettingsSection.About) Group("О ПРОГРАММЕ") {
            SettingRow("Версия", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", hairline = false)
            Hairline()
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Источники", style = T.body.copy(fontSize = 14.sp, color = C.Text))
                Text(Site.entries.joinToString(" · ") { it.title },
                    style = T.mono.copy(fontSize = 12.sp, color = C.Violet300))
            }
            // GPL-3.0 section 7(b): versions passed on keep this line (see NOTICE).
            SettingRow("Автор", "Maestix", valueColor = C.Violet300)
            SettingRow("Лицензия", "GPL-3.0", valueColor = C.Violet300)
            SettingRow("Исходный код", "GitHub", valueColor = C.Violet300) {
                runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, "https://github.com/Maestix/Booruhub".toUri())) }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Kicker(title, Modifier.padding(start = 2.dp))
        Column(Modifier.fillMaxWidth().card(), content = content)
    }
}

@Composable
private fun SettingRow(
    label: String,
    value: String,
    valueColor: Color = C.N400,
    labelColor: Color = C.Text,
    hairline: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    if (hairline) Hairline()
    androidx.compose.foundation.layout.FlowRow(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(label, style = T.body.copy(fontSize = 14.sp, color = labelColor),
            modifier = if (value.isEmpty()) Modifier else Modifier.padding(end = 12.dp))
        if (value.isNotEmpty()) Text(value, style = T.body.copy(fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = valueColor))
    }
}

@Composable
private fun ToggleRow(label: String, on: Boolean, hairline: Boolean = true, onChange: (Boolean) -> Unit) {
    if (hairline) Hairline()
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!on) }
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = T.body.copy(fontSize = 14.sp), modifier = Modifier.weight(1f))
        Toggle(on, onChange = onChange)
    }
}

@Composable
private fun LoginForm(hub: Hub) {
    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "e621 пускает приложения по имени и API-ключу, не по паролю. Ключ — на сайте: Account → Manage API Access.",
            style = T.small.copy(fontSize = 12.5.sp),
        )
        Field(hub.draftUser, { hub.draftUser = it }, "Имя пользователя", Modifier.fillMaxWidth(), ime = ImeAction.Next, leading = Icons.User)
        Field(
            hub.draftKey, { hub.draftKey = it }, "API-ключ", Modifier.fillMaxWidth(),
            secret = true, ime = ImeAction.Done, onIme = { hub.login() }, leading = Icons.Key,
        )
        hub.loginError?.let { Text(it, style = T.small.copy(color = C.Bad)) }
        if (hub.signingIn) {
            Box(Modifier.fillMaxWidth().height(50.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = C.Accent, strokeWidth = 2.5.dp, modifier = Modifier.size(26.dp))
            }
        } else {
            PrimaryButton("Войти", { hub.login() }, Modifier.fillMaxWidth())
        }
        GhostButton("Найти ключ на сайте", { hub.openKeyPage() }, Modifier.fillMaxWidth(), color = C.Violet, icon = Icons.Key)
    }
}
