package com.korenskoy.yandexmusic.legacy

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceResponse
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.Switch
import android.util.LruCache
import com.korenskoy.yandexmusic.data.crash.CrashLog
import com.korenskoy.yandexmusic.data.dto.AlbumDto
import com.korenskoy.yandexmusic.data.dto.ArtistDto
import com.korenskoy.yandexmusic.data.dto.TrackDetailsDto
import com.korenskoy.yandexmusic.data.dto.UserPlaylistDto
import com.korenskoy.yandexmusic.data.lyrics.Lyrics
import com.korenskoy.yandexmusic.data.lyrics.LyricsParser
import com.korenskoy.yandexmusic.data.player.PlaylistSource
import com.korenskoy.yandexmusic.domain.model.WaveDiversity
import com.korenskoy.yandexmusic.domain.model.WaveLanguage
import com.korenskoy.yandexmusic.domain.model.WaveMood
import com.korenskoy.yandexmusic.domain.model.WaveTuning
import com.korenskoy.yandexmusic.utils.toCoverUrl
import com.korenskoy.yandexmusic.utils.russianTrackCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import java.util.Locale

internal class LegacyActivity : Activity() {
    private val app get() = application as LegacyApp
    private val player get() = app.playback
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var page: Job? = null
    private var pageId = 0
    private var active: LegacyAccount? = null
    private val history = ArrayDeque<() -> Unit>()
    private var currentPage: (() -> Unit)? = null
    private var web: WebView? = null

    private lateinit var root: LinearLayout
    private lateinit var body: LinearLayout
    private lateinit var headerTools: LinearLayout
    private enum class Section { WAVE, SEARCH, MUSIC, CAR }
    private var section = Section.WAVE
    private var miniTitle: TextView? = null
    private var miniSubtitle: TextView? = null
    private var miniCover: HiFiArtwork? = null
    private var miniPlay: ImageView? = null
    private var miniPlaying: Boolean? = null
    private var details: TextView? = null
    private var performer: TextView? = null
    private var elapsed: TextView? = null
    private var remaining: TextView? = null
    private var seek: SeekBar? = null
    private var cover: HiFiArtwork? = null
    private var lyricsPanel: View? = null
    private var dial: HiFiDial? = null
    private var waveScreen = false
    private var nowPlayingNext: LinearLayout? = null
    private var shownNextIds = emptyList<String>()
    private var miniTrackId: String? = null
    private val coverCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val coverRequests = Semaphore(3)
    private val coverJobs = mutableSetOf<Job>()
    private var lyricsText: TextView? = null
    private var lyrics: Lyrics? = null
    private var lyricTrackId: String? = null
    private var playerTrackId: String? = null
    private var lyricsJob: Job? = null
    private var userSeeking = false
    private var playbackError: String? = null
    private var forcedLyrics = false
    private var downloadStatus: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        frame("YML Авто", navigation = false)
        message("Загрузка…")
        task {
            active = withContext(Dispatchers.IO) { app.accounts.active() }
            if (active == null) signIn() else {
                home()
                active?.let(::downloadLikedIfEnabled)
            }
        }
        scope.launch { player.state.collect(::showPlayback) }
        scope.launch { app.downloads.progress.collect { showDownloads(it) } }
    }

    override fun onDestroy() {
        web?.destroy()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (history.isEmpty()) super.onBackPressed() else history.removeLast().invoke()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (web == null) currentPage?.invoke()
    }

    private fun go(screen: () -> Unit) {
        currentPage?.let(history::addLast)
        screen()
    }

    private fun top(screen: () -> Unit) {
        history.clear()
        screen()
    }

    private fun home(car: Boolean = app.settings.getBoolean("start_car", false)) {
        if (active == null) { signIn(); return }
        if (car) { nowPlaying(car = true); return }
        currentPage = { home(false) }
        frame("Моя волна", tab = Section.WAVE)
        headerButton(HiFiGlyph.TUNE, "Настроить Мою волну", ::tuneWave)
        headerButton(HiFiGlyph.SETTINGS, "Настройки") { go(::settings) }
        waveScreen = true
        val wide = wide()
        val stage = if (wide) horizontal() else vertical()
        stage.gravity = Gravity.CENTER_VERTICAL
        val disc = HiFiDial(this, ring = true).apply {
            contentDescription = "Включить Мою волну"
            setOnClickListener {
                val state = player.state.value
                if (player.isWaveSession()) player.toggle()
                else if (!state.loading || state.source != PlaylistSource.VIBE) active?.let(player::wave)
            }
        }
        dial = disc
        val diameter = if (wide) (logicalHeight() * .60f).toInt().coerceIn(126, 238)
            else (logicalWidth() * .56f).toInt().coerceIn(148, 244)
        stage.addView(disc, LinearLayout.LayoutParams(dp(diameter), dp(diameter)).apply {
            gravity = Gravity.CENTER
            if (wide) rightMargin = dp(18) else topMargin = dp(8)
        })
        val information = vertical()
        val metadata = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        metadata.addView(iconButton(HiFiGlyph.DISLIKE, "Не нравится", action = { reactOnWave(like = false) }), square(48))
        val names = vertical()
        details = trackTitle(size = if (wide) 25 else 23, centered = true).also(names::addView)
        performer = trackSubtitle(centered = true).also(names::addView)
        metadata.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        metadata.addView(iconButton(HiFiGlyph.HEART, "Мне нравится", action = { reactOnWave(like = true) }), square(48))
        information.addView(metadata, margins(top = 12))
        val next = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        next.addView(sectionTitle("Дальше в волне"), LinearLayout.LayoutParams(0, -2, 1f))
        next.addView(button("Очередь", Color.TRANSPARENT, ::queue))
        information.addView(next, margins(top = 14))
        nowPlayingNext = horizontal().also(information::addView)
        stage.addView(information, if (wide) LinearLayout.LayoutParams(0, -2, 1f) else margins())
        body.addView(stage)
        showPlayback(player.state.value)
    }

    private fun signIn(replace: Boolean = true) {
        currentPage = { signIn(replace) }
        frame("Вход в Яндекс", navigation = !replace)
        val brand = ImageView(this).apply {
            setImageResource(com.korenskoy.yandexmusic.R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        body.addView(brand, square(88).apply { gravity = Gravity.CENTER; topMargin = dp(28); bottomMargin = dp(22) })
        body.addView(text("YML Авто", 28).apply { gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD) }, margins(bottom = 24))
        largeButton("Войти в Яндекс", tone = HiFi.AccentFill, action = ::openLogin)
        largeButton("Ввести токен") {
            input("Токен Яндекс Музыки", secret = true) { token -> addAccount(token) }
        }
    }

    private fun reactOnWave(like: Boolean, waveOnly: Boolean = true) {
        val account = active ?: return
        val track = player.state.value.track?.takeIf { !waveOnly || player.isWaveSession() } ?: return
        task {
            if (like) {
                app.catalog(account).like(track, true)
                if (app.settings.getBoolean("download_liked", false)) app.downloads.start(account, listOf(track))
                toast("Добавлено в «Мне нравится»")
            } else {
                app.catalog(account).dislike(track, true)
            if (player.state.value.track?.idString == track.idString) player.next()
            }
        }
    }

    private fun openLogin() {
        go {
            currentPage = ::openLogin
            frame("Вход в Яндекс", navigation = false, scroll = false)
            val browser = WebView(this)
            web = browser
            browser.settings.javaScriptEnabled = true
            browser.settings.domStorageEnabled = true
            browser.settings.allowFileAccess = false
            browser.settings.allowContentAccess = false
            browser.settings.allowFileAccessFromFileURLs = false
            browser.settings.allowUniversalAccessFromFileURLs = false
            browser.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? {
                    if (Uri.parse(url).scheme.equals("http", true)) {
                        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }

                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    val address = Uri.parse(url)
                    if (!trustedLogin(address)) return true
                    val token = address.fragment?.split('&')?.firstOrNull { it.startsWith("access_token=") }
                        ?.substringAfter('=')?.takeIf(String::isNotBlank) ?: return false
                    view.stopLoading()
                    frame("Вход в Яндекс", navigation = false)
                    message("Проверяем аккаунт…")
                    addAccount(token)
                    return true
                }
            }
            body.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
            browser.loadUrl(AUTH_URL)
        }
    }

    private fun trustedLogin(uri: Uri): Boolean {
        val domain = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && (domain == "yandex.ru" || domain.endsWith(".yandex.ru") ||
            domain == "yandex.com" || domain.endsWith(".yandex.com"))
    }

    private fun addAccount(raw: String) {
        val token = raw.trim()
        if (token.isEmpty() || token.any(Char::isWhitespace)) { toast("Введите токен без пробелов"); return }
        task {
            val result = app.transport.api(token).getAccountStatus().result ?: error("Яндекс не принял токен")
            check(result.uidString.isNotBlank()) { "Яндекс не вернул идентификатор аккаунта" }
            val account = LegacyAccount(result.uidString, result.displayUserName, token)
            withContext(Dispatchers.IO) { app.accounts.add(account) }
            player.stop()
            active = account
            top { home() }
        }
    }

    private fun accounts() {
        currentPage = ::accounts
        frame("Аккаунты")
        largeButton("Добавить аккаунт") { go { signIn(replace = false) } }
        load {
            val entries = withContext(Dispatchers.IO) { app.accounts.all() }
            for (account in entries) {
                val name = account.name + if (account.id == active?.id) " · активный" else ""
                row(name, "Аккаунт") {
                    options(name, listOf("Переключиться", "Удалить")) { action ->
                        if (action == 0) changeAccount(account, false)
                        else confirm("Удалить аккаунт ${account.name}?") { changeAccount(account, true) }
                    }
                }
            }
        }
    }

    private fun changeAccount(account: LegacyAccount, remove: Boolean) = task {
        val previous = active?.id
        active = withContext(Dispatchers.IO) {
            if (remove) app.accounts.remove(account.id) else app.accounts.switch(account.id)
            app.accounts.active()
        }
        if (previous != active?.id) {
            player.stop()
            app.downloads.stop()
        }
        top { if (active == null) signIn() else home() }
    }

    private fun search(query: String = "", index: Int = 0) {
        val account = active ?: return
        currentPage = { search(query, index) }
        frame("Поиск", tab = Section.SEARCH)
        val tools = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        val capsule = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = HiFi.shape(HiFi.Surface, dp(25).toFloat(), HiFi.Line)
            setPadding(dp(3), 0, dp(4), 0)
        }
        val field = EditText(this).apply {
            setSingleLine(true)
            hint = "Песня, альбом, исполнитель"
            setText(query)
            textSize = 15 * scale()
            setTextColor(HiFi.Primary)
            setHintTextColor(HiFi.Secondary)
            background = null
            setPadding(0, 0, dp(2), 0)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val submit = {
            field.text.toString().trim().takeIf(String::isNotEmpty)?.let {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(field.windowToken, 0)
                search(it)
            }
            Unit
        }
        capsule.addView(iconButton(HiFiGlyph.SEARCH, "Найти", submit, Color.TRANSPARENT, HiFi.Secondary), square(42))
        capsule.addView(field, LinearLayout.LayoutParams(0, -1, 1f))
        tools.addView(capsule, LinearLayout.LayoutParams(0, dp(49), 1f))
        tools.addView(iconButton(HiFiGlyph.MIC, "Голосовой поиск", ::voiceSearch), square(48).apply { leftMargin = dp(8) })
        body.addView(tools, margins(bottom = 10))
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false
        }
        if (query.isBlank()) {
            load {
                val recent = withContext(Dispatchers.IO) { app.library(account).history() }
                if (recent.isNotEmpty()) body.addView(sectionTitle("Недавние запросы"))
                recent.forEach { old -> row(old, glyph = HiFiGlyph.SEARCH) { search(old) } }
            }
            return
        }
        load {
            withContext(Dispatchers.IO) { app.library(account).rememberSearch(query) }
            val result = app.catalog(account).search(query, index)
            val artists = result?.artists?.results.orEmpty()
            val albums = result?.albums?.results.orEmpty()
            val tracks = result?.tracks?.results.orEmpty()
            if (artists.isEmpty() && albums.isEmpty() && tracks.isEmpty()) message("Ничего не найдено")
            if (artists.isNotEmpty()) {
                val best = artists.first()
                body.addView(sectionTitle("Лучший результат"))
                val highlight = makeRow(best.name ?: "Исполнитель", "Исполнитель", { go { artist(best) } },
                    artwork = artworkView(best.coverUri, 22, HiFiGlyph.PERSON), arrow = true)
                highlight.background = HiFi.control(HiFi.Selected, dp(18).toFloat())
                body.addView(highlight, LinearLayout.LayoutParams(-1, dp(72)))
                if (artists.size > 1) body.addView(sectionTitle("Исполнители"))
                artists.drop(1).take(7).forEach { artist ->
                    body.addView(makeRow(artist.name ?: "Исполнитель", "Исполнитель", { go { artist(artist) } },
                        artwork = artworkView(artist.coverUri, 22, HiFiGlyph.PERSON), arrow = true))
                }
            }
            if (tracks.isNotEmpty()) {
                body.addView(sectionTitle("Треки"))
                trackList(tracks, PlaylistSource.SEARCH)
            }
            if (albums.isNotEmpty()) body.addView(sectionTitle("Альбомы"))
            albums.take(8).forEach { album ->
                body.addView(makeRow(album.title ?: "Альбом", album.artists.mapNotNull { it.name }.joinToString(", "),
                    { go { album(album) } }, artwork = artworkView(album.coverUri, 8), arrow = true))
            }
            if (index > 0) largeButton("Предыдущая страница") { search(query, index - 1) }
            if (tracks.isNotEmpty() || artists.isNotEmpty() || albums.isNotEmpty()) largeButton("Следующая страница") { search(query, index + 1) }
        }
    }

    private fun voiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
        runCatching { startActivityForResult(intent, VOICE_REQUEST) }.onFailure { toast("На устройстве нет распознавания речи") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE_REQUEST && resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { top { search(it) } }
        }
    }

    private fun artist(artist: ArtistDto) {
        val account = active ?: return
        val id = artist.idString ?: return
        currentPage = { artist(artist) }
        frame(artist.name ?: "Исполнитель")
        load {
            val result = app.catalog(account).artist(id) ?: return@load message("Исполнитель недоступен")
            trackList(result.popularTracks, PlaylistSource.SEARCH)
            result.albums.forEach { album -> row(album.title ?: "Альбом", album.year?.toString()) { go { album(album) } } }
        }
    }

    private fun album(album: AlbumDto) {
        val account = active ?: return
        val id = album.idString ?: return
        currentPage = { album(album) }
        frame(album.title ?: "Альбом")
        load { trackList(app.catalog(account).album(id)?.tracks.orEmpty(), PlaylistSource.SEARCH) }
    }

    private fun music() {
        val account = active ?: return
        currentPage = ::music
        frame("Моя музыка", tab = Section.MUSIC)
        headerButton(HiFiGlyph.SETTINGS, "Настройки") { go(::settings) }
        val play = horizontal()
        play.addView(button("Слушать", HiFi.AccentFill) {
            task {
                val tracks = app.catalog(account).liked()
                if (tracks.isEmpty()) toast("Список «Мне нравится» пуст")
                else {
                    player.play(account, tracks, 0, PlaylistSource.LIBRARY)
                    go { nowPlaying(false) }
                }
            }
        }.withIcon(HiFiGlyph.PLAY), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        play.addView(button("Перемешать") {
            task {
                val tracks = app.catalog(account).liked()
                if (tracks.isEmpty()) toast("Список «Мне нравится» пуст")
                else {
                    if (!app.settings.getBoolean("shuffle", false)) app.settings.edit().putBoolean("shuffle", true).apply()
                    player.play(account, tracks, tracks.indices.random(), PlaylistSource.LIBRARY)
                    go { nowPlaying(false) }
                }
            }
        }.withIcon(HiFiGlyph.SHUFFLE), LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(play, margins(bottom = 12))
        row("Мне нравится", glyph = HiFiGlyph.HEART) { go(::liked) }
        row("Скачанные", glyph = HiFiGlyph.DOWNLOAD) { go(::downloads) }
        row("Плейлисты", glyph = HiFiGlyph.QUEUE) { go(::playlists) }
        load {
            val recent = attempt { app.catalog(account).liked() }.orEmpty().take(6)
            if (recent.isNotEmpty()) {
                body.addView(sectionTitle("Недавно понравились"))
                addArtworkGrid(recent) { at -> player.play(account, recent, at, PlaylistSource.LIBRARY) }
            }
        }
    }

    private fun addArtworkGrid(tracks: List<TrackDetailsDto>, play: (Int) -> Unit) {
        val columns = if (wide()) 3 else 2
        val size = ((logicalWidth() - if (wide()) 142 else 52) / columns).coerceIn(72, 158)
        tracks.chunked(columns).forEachIndexed { rowIndex, group ->
            val shelf = horizontal()
            for ((column, track) in group.withIndex()) {
                val card = artworkCard(track, size) { play(rowIndex * columns + column) }
                shelf.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            }
            repeat(columns - group.size) { shelf.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
            body.addView(shelf, margins(bottom = 14))
        }
    }

    private fun liked() {
        val account = active ?: return
        currentPage = ::liked
        frame("Мне нравится", tab = Section.MUSIC)
        load {
            val tracks = app.catalog(account).liked()
            if (tracks.isNotEmpty()) largeButton("Скачать все") { saveTracks(account, tracks) }
            trackList(tracks, PlaylistSource.LIBRARY)
        }
    }

    private fun playlists() {
        val account = active ?: return
        currentPage = ::playlists
        frame("Плейлисты", tab = Section.MUSIC)
        largeButton("Создать плейлист") {
            input("Название плейлиста") { title -> task { app.catalog(account).createPlaylist(title); playlists() } }
        }
        load {
            val lists = app.catalog(account).playlists()
            if (lists.isEmpty()) message("Плейлистов пока нет")
            for (list in lists) row(list.title ?: "Плейлист", russianTrackCount(list.trackCount)) { go { playlist(list) } }
        }
    }

    private fun playlist(list: UserPlaylistDto) {
        val account = active ?: return
        currentPage = { playlist(list) }
        frame(list.title ?: "Плейлист", tab = Section.MUSIC)
        load {
            val (fresh, tracks) = app.catalog(account).playlist(list)
            if (tracks.isNotEmpty()) largeButton("Скачать плейлист") { saveTracks(account, tracks) }
            if (!fresh.isLikedByUser) largeButton("Настроить плейлист") { managePlaylist(account, fresh) }
            trackList(tracks, PlaylistSource.PLAYLIST, fresh)
        }
    }

    private fun managePlaylist(account: LegacyAccount, list: UserPlaylistDto) {
        options(list.title ?: "Плейлист", listOf("Переименовать", if (list.isPublic) "Сделать приватным" else "Сделать публичным", "Удалить")) {
            when (it) {
                0 -> input("Название плейлиста", list.title.orEmpty()) { name ->
                    task { app.catalog(account).renamePlaylist(list, name); playlist(list.copy(title = name)) }
                }
                1 -> task { app.catalog(account).visibility(list, !list.isPublic); playlist(list) }
                2 -> confirm("Удалить плейлист?") { task { app.catalog(account).deletePlaylist(list); onBackPressed() } }
            }
        }
    }

    private fun downloads() {
        val account = active ?: return
        currentPage = ::downloads
        frame("Скачанные", tab = Section.MUSIC)
        downloadStatus = text("", 15).also(body::addView)
        showDownloads(app.downloads.progress.value)
        largeButton("Обновить список", ::downloads)
        load {
            val tracks = withContext(Dispatchers.IO) { app.library(account).downloads().map { it.track } }
            trackList(tracks, PlaylistSource.OFFLINE)
        }
    }

    private fun saveTracks(account: LegacyAccount, tracks: List<TrackDetailsDto>) {
        if (app.downloads.start(account, tracks)) toast("Загрузка началась")
        else toast("Уже выполняется загрузка")
    }

    private fun downloadLikedIfEnabled(account: LegacyAccount) {
        if (!app.settings.getBoolean("download_liked", false)) return
        task {
            val liked = app.catalog(account).liked()
            val known = withContext(Dispatchers.IO) { app.library(account).downloads().map { it.track.idString }.toSet() }
            val pending = liked.filterNot { it.idString in known }
            if (pending.isNotEmpty() && active?.id == account.id) app.downloads.start(account, pending)
        }
    }

    private fun showDownloads(state: LegacyDownloadProgress) {
        downloadStatus?.text = when {
            state.running -> "${state.done} из ${state.total} · ${state.title}"
            state.failed > 0 -> "Не удалось скачать треков: ${state.failed}"
            state.total > 0 && state.done == state.total -> "Скачивание завершено"
            else -> ""
        }
    }

    private fun trackList(tracks: List<TrackDetailsDto>, source: PlaylistSource, list: UserPlaylistDto? = null) {
        val account = active ?: return
        if (tracks.isEmpty()) { message("Треков нет"); return }
        val holder = vertical()
        body.addView(holder)
        fun show(start: Int) {
            holder.removeAllViews()
            if (start > 0) holder.addView(button("Предыдущие треки") { show((start - PAGE_SIZE).coerceAtLeast(0)) })
            for (i in start until (start + PAGE_SIZE).coerceAtMost(tracks.size)) {
                val track = tracks[i]
                val item = makeRow(track.title ?: "Трек", artistNames(track),
                    { player.play(account, tracks, i, source) }, artwork = artworkView(track.coverUri, 9))
                item.setOnLongClickListener { trackMenu(track, source, list); true }
                val line = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
                line.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
                line.addView(iconButton(HiFiGlyph.MORE, "Действия с треком",
                    { trackMenu(track, source, list) }, Color.TRANSPARENT, HiFi.Secondary), square(44))
                holder.addView(line)
            }
            if (start + PAGE_SIZE < tracks.size) holder.addView(button("Следующие треки") { show(start + PAGE_SIZE) })
        }
        show(0)
    }

    private fun trackMenu(track: TrackDetailsDto, source: PlaylistSource, playlist: UserPlaylistDto?) {
        val account = active ?: return
        val catalog = app.catalog(account)
        val actions = linkedMapOf<String, () -> Unit>(
            "Воспроизвести следующим" to { player.enqueue(track, immediately = true) },
            "В конец очереди" to { player.enqueue(track, immediately = false) },
            "Мне нравится" to {
                task {
                    catalog.like(track, true)
                    if (app.settings.getBoolean("download_liked", false)) app.downloads.start(account, listOf(track))
                    toast("Добавлено в «Мне нравится»")
                }
            },
            "Убрать из «Мне нравится»" to { task { catalog.like(track, false); if (source == PlaylistSource.LIBRARY) liked() } },
            "Не нравится" to { task { catalog.dislike(track, true) } },
            "Убрать дизлайк" to { task { catalog.dislike(track, false) } },
            "Добавить в плейлист" to {
                task {
                    val choices = catalog.playlists().filterNot { it.isLikedByUser }
                    if (choices.isEmpty()) toast("Сначала создайте плейлист") else
                        options("Добавить в плейлист", choices.map { it.title ?: "Плейлист" }) { i ->
                            task { catalog.insert(choices[i], track); toast("Трек добавлен") }
                        }
                }
            },
            "Скачать" to { saveTracks(account, listOf(track)) },
            "Текст песни" to { go { standaloneLyrics(track) } }
        )
        if (source == PlaylistSource.OFFLINE) actions["Удалить скачанный трек"] = {
            task { withContext(Dispatchers.IO) { app.library(account).deleteDownload(track) }; downloads() }
        }
        track.artists.firstOrNull { it.idString != null }?.let { artist -> actions["Об исполнителе"] = { go { artist(artist) } } }
        track.albums.firstOrNull()?.let { album ->
            track.albumId?.let { id ->
                actions["Открыть альбом"] = {
                    go { album(AlbumDto(id = kotlinx.serialization.json.JsonPrimitive(id), title = album.title)) }
                }
            }
        }
        if (playlist != null && !playlist.isLikedByUser) {
            val position = playlist.tracks.indexOfFirst { it.trackId?.substringBefore(':') == track.idString.substringBefore(':') }
            if (position >= 0) {
                actions["Удалить из плейлиста"] = { task { catalog.remove(playlist, position); playlist(playlist) } }
                if (position > 0) actions["Выше в плейлисте"] = { task { catalog.move(playlist, position, -1); playlist(playlist) } }
                if (position < playlist.tracks.lastIndex) actions["Ниже в плейлисте"] = {
                    task { catalog.move(playlist, position, 1); playlist(playlist) }
                }
            }
        }
        options(track.title ?: "Трек", actions.keys.toList()) { actions.values.elementAt(it).invoke() }
    }

    private fun nowPlaying(car: Boolean) {
        currentPage = { nowPlaying(car) }
        val wide = wide()
        val mirrored = car && wide && app.settings.getBoolean("right_wheel", false)
        frame(if (car) "В авто" else "Сейчас играет", navigation = false, playerHeader = true,
            tab = if (car) Section.CAR else null, mirroredBackdrop = mirrored)
        if (car && history.isEmpty()) headerButton(HiFiGlyph.BACK, "Вернуться к Музыке") { top { home(false) } }
        headerButton(HiFiGlyph.LYRICS, "Показать или скрыть текст песни") {
            forcedLyrics = !forcedLyrics
            lyricTrackId = null
            showPlayback(player.state.value)
        }
        headerButton(HiFiGlyph.TIMER, "Таймер сна", ::sleep)
        headerButton(HiFiGlyph.QUEUE, "Очередь и перемешивание", ::queue)
        val panel = if (wide) horizontal() else vertical()
        panel.gravity = Gravity.CENTER_VERTICAL
        val artwork = FrameLayout(this)
        cover = HiFiArtwork(this, dp(22).toFloat()).apply {
            contentDescription = "Обложка трека"
            artwork.addView(this, FrameLayout.LayoutParams(-1, -1))
        }
        val overlay = ScrollView(this).apply {
            background = HiFi.shape(HiFi.Surface, dp(22).toFloat())
            isFillViewport = true
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
        }
        lyricsText = text("", if (car) 23 else 19).apply {
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(12), dp(13), dp(12))
            setLineSpacing(dp(6).toFloat(), 1f)
            overlay.addView(this, FrameLayout.LayoutParams(-1, -2))
        }
        artwork.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        lyricsPanel = overlay
        val size = if (wide) {
            minOf(logicalWidth() * .43f, (logicalHeight() - if (car) 132 else 72).toFloat())
                .toInt().coerceIn(102, 310)
        } else {
            minOf(logicalWidth() - 48, (logicalHeight() * if (car) .48f else .49f).toInt()).coerceIn(132, 340)
        }
        val playerDetails = vertical()
        val artLayout = square(size).apply {
            gravity = Gravity.CENTER
            if (wide) {
                if (car && !mirrored) leftMargin = dp(18) else rightMargin = dp(18)
            } else bottomMargin = dp(if (car) 12 else 18)
        }
        val detailsLayout = if (wide) LinearLayout.LayoutParams(0, -2, 1f) else margins()
        if (wide && car && !mirrored) {
            panel.addView(playerDetails, detailsLayout)
            panel.addView(artwork, artLayout)
        } else {
            panel.addView(artwork, artLayout)
            panel.addView(playerDetails, detailsLayout)
        }
        body.addView(panel)
        val names = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
        val titleBlock = vertical().apply {
            details = trackTitle(size = if (car) 26 else 22, centered = !car && !wide).also(::addView)
            performer = trackSubtitle(centered = !car && !wide).also(::addView)
        }
        if (!car && !wide) names.addView(View(this), square(42))
        names.addView(titleBlock, LinearLayout.LayoutParams(0, -2, 1f))
        names.addView(iconButton(HiFiGlyph.MORE, "Действия с треком", {
            player.state.value.track?.let { trackMenu(it, player.state.value.source, null) } ?: toast("Трек не выбран")
        }), square(42))
        playerDetails.addView(names)
        if (!car) nowPlayingNext = vertical().also { playerDetails.addView(it, margins(top = 8)) }
        seek = makeSeekBar().also { playerDetails.addView(it, LinearLayout.LayoutParams(-1, dp(32))) }
        val timeRow = horizontal()
        elapsed = text("0:00", 12, HiFi.Secondary).also { timeRow.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        remaining = text("0:00", 12, HiFi.Secondary).also(timeRow::addView)
        playerDetails.addView(timeRow, margins(bottom = 8))
        val controls = horizontal().apply { gravity = Gravity.CENTER }
        val compactCar = car && wide && logicalWidth() < 560
        val small = if (compactCar) 40 else 46
        val dialSize = if (car && !compactCar) 86 else 64
        controls.addView(iconButton(HiFiGlyph.DISLIKE, "Не нравится", { reactOnWave(like = false, waveOnly = false) }), square(small))
        controls.addView(iconButton(HiFiGlyph.PREVIOUS, "Предыдущий трек", player::previous), square(small).apply { leftMargin = dp(4) })
        dial = HiFiDial(this, ring = car && !compactCar).apply {
            contentDescription = "Воспроизвести"
            setOnClickListener {
                if (car && player.state.value.track == null && !player.state.value.loading) active?.let(player::wave) else player.toggle()
            }
        }.also { controls.addView(it, square(dialSize).apply { leftMargin = dp(3); rightMargin = dp(3) }) }
        controls.addView(iconButton(HiFiGlyph.NEXT, "Следующий трек", player::next), square(small).apply { rightMargin = dp(4) })
        controls.addView(iconButton(HiFiGlyph.HEART, "Мне нравится", { reactOnWave(like = true, waveOnly = false) }, tint = HiFi.Accent), square(small))
        playerDetails.addView(controls, margins(top = 4))
        forcedLyrics = car || app.settings.getBoolean("auto_lyrics", true)
        if (car) {
            val tiles = horizontal()
            val actions = listOf(
                Triple(HiFiGlyph.WAVE, "Волна") { if (!player.isWaveSession()) active?.let(player::wave); Unit },
                Triple(HiFiGlyph.HEART, "Любимое") { go(::liked) },
                Triple(HiFiGlyph.QUEUE, "Плейлисты") { go(::playlists) },
                Triple(HiFiGlyph.DOWNLOAD, "Скачанные") { go(::downloads) },
                Triple(HiFiGlyph.MIC, "Поиск", ::voiceSearch),
                Triple(HiFiGlyph.TUNE, "Настроить", ::tuneWave)
            )
            for ((glyph, label, action) in actions) {
                tiles.addView(tile(glyph, label, HiFi.Surface, action = action),
                    LinearLayout.LayoutParams(0, dp(53), 1f).apply { rightMargin = dp(4) })
            }
            body.addView(tiles, margins(top = 12))
        }
        showPlayback(player.state.value)
    }

    private fun makeSeekBar() = SeekBar(this).apply {
        val track = LayerDrawable(arrayOf(
            HiFi.shape(HiFi.Line, dp(3).toFloat()),
            ClipDrawable(HiFi.shape(HiFi.Primary, dp(3).toFloat()), Gravity.LEFT, ClipDrawable.HORIZONTAL)
        ))
        track.setId(0, android.R.id.background)
        track.setId(1, android.R.id.progress)
        progressDrawable = track
        thumb = object : android.graphics.drawable.GradientDrawable() {
            override fun getIntrinsicWidth() = dp(13)
            override fun getIntrinsicHeight() = dp(13)
        }.apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(HiFi.Primary)
            setStroke(dp(2), HiFi.Surface)
        }
        setPadding(dp(7), 0, dp(7), 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) splitTrack = false
        contentDescription = "Позиция воспроизведения"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { userSeeking = true }
            override fun onStopTrackingTouch(bar: SeekBar) { userSeeking = false; player.seek(bar.progress) }
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) = Unit
        })
    }

    private fun queue() {
        val tracks = player.queueSnapshot()
        val names = listOf(if (app.settings.getBoolean("shuffle", false)) "Отключить перемешивание" else "Перемешать") +
            tracks.map { it.title ?: "Трек" }
        options("Очередь", names) { if (it == 0) player.shuffle() else player.playQueued(it - 1) }
    }

    private fun sleep() {
        options("Таймер сна", listOf("Выключить", "Через 15 минут", "Через 30 минут", "Через час", "В конце трека")) {
            when (it) {
                0 -> player.sleep(null)
                1 -> player.sleep(15)
                2 -> player.sleep(30)
                3 -> player.sleep(60)
                else -> player.sleep(null, atEnd = true)
            }
        }
    }

    private fun showPlayback(state: LegacyPlaybackState) {
        val track = state.track
        miniTitle?.updateText(track?.title ?: "Сейчас играет")
        miniSubtitle?.updateText(track?.let(::artistNames).orEmpty())
        if (miniPlaying != state.playing) {
            miniPlaying = state.playing
            miniPlay?.setImageDrawable(hifiIcon(if (state.playing) HiFiGlyph.PAUSE else HiFiGlyph.PLAY))
            miniPlay?.contentDescription = if (state.playing) "Пауза" else "Воспроизвести"
        }
        if (miniTrackId != track?.idString) {
            miniTrackId = track?.idString
            miniCover?.let { bindCover(it, track?.coverUri, "100x100") }
        }
        if (state.problem != null && state.problem != playbackError) toast(state.problem)
        playbackError = state.problem
        val current = if (waveScreen && !player.isWaveSession()) null else track
        val loading = state.loading && (!waveScreen || current != null || state.source == PlaylistSource.VIBE)
        val fraction = if (state.duration > 0) state.position.toFloat() / state.duration else 0f
        dial?.update(state.playing && current != null, loading, if (current != null) fraction else 0f)
        details?.updateText(current?.title ?: if (waveScreen) "Включить Мою волну" else if (loading) "Загрузка…" else "Сейчас играет")
        performer?.updateText(
            if (loading && current != null) "Загрузка…"
            else listOfNotNull(current?.let(::artistNames), state.quality?.takeIf { current != null && !waveScreen })
                .filter(String::isNotBlank).joinToString("  ·  ")
        )
        elapsed?.updateText(time(state.position))
        remaining?.updateText(if (state.duration > 0) "−" + time((state.duration - state.position).coerceAtLeast(0)) else "0:00")
        if (!userSeeking) {
            seek?.let { bar ->
                if (bar.max != state.duration) bar.max = state.duration
                if (bar.progress != state.position) bar.progress = state.position
            }
        }
        showUpcoming()
        if (cover != null && track?.idString != playerTrackId) {
            playerTrackId = track?.idString
            cover?.let { bindCover(it, track?.coverUri, "400x400") }
        }
        val output = lyricsText ?: return
        if (track == null || !forcedLyrics) {
            lyricsJob?.cancel()
            output.updateText("")
            lyricsPanel?.visibility = View.GONE
            lyricTrackId = null
            lyrics = null
            return
        }
        if (lyricTrackId != track.idString) {
            lyricTrackId = track.idString
            lyrics = null
            lyricsPanel?.visibility = View.GONE
            lyricsJob?.cancel()
            val account = active ?: return
            lyricsJob = scope.launch {
                val loaded = attempt { app.catalog(account).lyrics(track) }
                if (lyricsText === output && lyricTrackId == track.idString) {
                    lyrics = loaded
                    lyricsPanel?.visibility = if (loaded == null) View.GONE else View.VISIBLE
                    renderLyrics(output, player.state.value.position)
                }
            }
        }
        renderLyrics(output, state.position)
    }

    private fun renderLyrics(output: TextView, position: Int) {
        output.updateText(when (val lyrics = lyrics) {
            is Lyrics.Plain -> lyrics.text
            is Lyrics.Synced -> {
                val line = LyricsParser.currentIndex(lyrics.lines, position.toLong())
                if (line < 0) lyrics.lines.firstOrNull()?.text.orEmpty()
                else lyrics.lines.drop(line).take(3).joinToString("\n") { it.text }
            }
            null -> ""
        })
    }

    private fun TextView.updateText(value: String) {
        if (!TextUtils.equals(text, value)) text = value
    }

    private fun showUpcoming() {
        val holder = nowPlayingNext ?: return
        val items = if (waveScreen && !player.isWaveSession()) emptyList() else player.upcoming(if (waveScreen) 2 else 1)
        val ids = items.map { it.idString }
        if (ids == shownNextIds) return
        shownNextIds = ids
        holder.removeAllViews()
        if (waveScreen) {
            val size = if (wide()) ((logicalWidth() - 300) / 3).coerceIn(62, 104) else 102
            for ((i, track) in items.withIndex()) {
                holder.addView(artworkCard(track, size) { player.playUpcoming(i) },
                    LinearLayout.LayoutParams(dp(size), -2).apply { rightMargin = dp(12) })
            }
        } else {
            val next = items.firstOrNull() ?: return
            val card = makeRow(next.title ?: "Трек", "Далее · " + artistNames(next), { player.next() },
                artwork = artworkView(next.coverUri, 8), arrow = true)
            card.background = HiFi.control(HiFi.Surface, dp(13).toFloat())
            holder.addView(card)
        }
    }

    private fun artworkCard(track: TrackDetailsDto, size: Int, action: () -> Unit) = vertical().apply {
        background = HiFi.control(Color.TRANSPARENT, dp(12).toFloat())
        isFocusable = true
        setOnClickListener { action() }
        addView(artworkView(track.coverUri, 13), square(size))
        addView(text(track.title ?: "Трек", 13).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, margins(top = 7))
        addView(text(artistNames(track), 12, HiFi.Secondary).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, margins(top = 3))
    }

    private fun artworkView(uri: String?, radius: Int, glyph: HiFiGlyph = HiFiGlyph.NOTE) =
        HiFiArtwork(this, dp(radius).toFloat(), glyph).apply {
            bindCover(this, uri, "200x200")
        }

    private fun bindCover(view: HiFiArtwork, uri: String?, dimensions: String) {
        val url = uri.toCoverUrl(dimensions)?.takeIf { it.startsWith("https://", ignoreCase = true) }
        view.tag = url
        view.setBitmap(null)
        if (url == null) return
        coverCache.get(url)?.let { view.setBitmap(it); return }
        val imageJob = scope.launch {
            val bitmap = attempt {
                coverRequests.withPermit { coverCache.get(url) ?: withContext(Dispatchers.IO) { artwork(url) } }
            } ?: return@launch
            coverCache.put(url, bitmap)
            if (view.tag == url) view.setBitmap(bitmap)
        }
        coverJobs.add(imageJob)
        imageJob.invokeOnCompletion { coverJobs.remove(imageJob) }
    }

    private fun standaloneLyrics(track: TrackDetailsDto) {
        val account = active ?: return
        currentPage = { standaloneLyrics(track) }
        frame(track.title ?: "Текст песни")
        load {
            val lines = when (val found = app.catalog(account).lyrics(track)) {
                is Lyrics.Plain -> found.text
                is Lyrics.Synced -> found.lines.joinToString("\n") { it.text }
                null -> "Текст песни недоступен"
            }
            message(lines)
        }
    }

    private fun artwork(url: String): Bitmap? {
        val request = Request.Builder().url(app.transport.httpsUrl(url)).build()
        return app.transport.files.newCall(request).execute().use { response ->
            val input = response.body()?.source() ?: return@use null
            if (!response.isSuccessful || input.request(512L * 1024 + 1)) return@use null
            val bytes = input.readByteArray()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val sample = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 300) }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample)
        }
    }

    private fun tuneWave() {
        val account = active ?: return
        task {
            val catalog = app.catalog(account)
            val saved = catalog.waveTuning()
            val panel = vertical().apply { setPadding(dp(18), 0, dp(18), 0) }
            val diversity = choices(panel, "Характер", listOf("Любимое", "Незнакомое", "Популярное", "Любой"), saved.diversity.ordinal)
            val mood = choices(panel, "Настроение", listOf("Бодрое", "Весёлое", "Спокойное", "Грустное", "Любое"), saved.mood.ordinal)
            val language = choices(panel, "Язык", listOf("Русский", "Иностранный", "Без слов", "Любой"), saved.language.ordinal)
            AlertDialog.Builder(this).setTitle("Моя волна").setView(panel).setNegativeButton("Отмена", null)
                .setPositiveButton("Применить") { _, _ ->
                    task {
                        catalog.tuneWave(WaveTuning(WaveDiversity.entries[diversity.selectedItemPosition],
                            WaveMood.entries[mood.selectedItemPosition], WaveLanguage.entries[language.selectedItemPosition]))
                        player.wave(account)
                    }
                }.show()
        }
    }

    private fun choices(parent: LinearLayout, title: String, values: List<String>, index: Int): android.widget.Spinner {
        parent.addView(text(title, 14))
        return android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@LegacyActivity, android.R.layout.simple_spinner_dropdown_item, values)
            setSelection(index)
        }.also(parent::addView)
    }

    private fun settings() {
        val account = active ?: return
        currentPage = ::settings
        frame("Настройки")
        row(account.name, "Управление аккаунтами", HiFiGlyph.PERSON, settingsGroup("Аккаунт")) { go(::accounts) }
        val playback = settingsGroup("Воспроизведение")
        val fade = app.settings.getInt("crossfade", 0)
        row("Кроссфейд", "$fade с", HiFiGlyph.TUNE, playback) {
            val seconds = listOf(0, 2, 4, 6, 8, 10, 12)
            options("Кроссфейд", seconds.map { "$it с" }) {
                app.settings.edit().putInt("crossfade", seconds[it]).apply()
                settings()
            }
        }
        check(playback, "Показывать текст вместо обложки", "auto_lyrics", true)
        check(playback, "Пропускать треки с отметкой об ИИ", "skip_ai", false)
        check(playback, "Предпочитать FLAC и MP3 320", "lossless", false)
        val downloads = settingsGroup("Загрузки")
        check(downloads, "Офлайн-кэш Моей волны", "offline_wave", true)
        check(downloads, "Автоскачивание «Мне нравится»", "download_liked", false)
        val cache = app.settings.getInt("wave_mb", 512)
        row("Лимит офлайн-волны", "$cache МБ", HiFiGlyph.DOWNLOAD, downloads) {
            val sizes = listOf(512, 1024, 2048, 4096)
            options("Офлайн-волна", sizes.map { "$it МБ" }) {
                app.settings.edit().putInt("wave_mb", sizes[it]).apply()
                settings()
            }
        }
        row("Очистить кэш", "Загруженные вручную треки сохранятся", into = downloads) {
            confirm("Очистить кэш?") { task { app.library(account).clearCache(); settings() } }
        }
        val interfaceOptions = settingsGroup("Интерфейс и режим «В авто»")
        check(interfaceOptions, "Открывать режим «В авто»", "start_car", false)
        check(interfaceOptions, "Руль справа", "right_wheel", false)
        row("Масштаб интерфейса", "${app.settings.getInt("scale_percent", 100)}%", into = interfaceOptions) {
            val sizes = listOf(85, 100, 115, 130, 150)
            options("Масштаб интерфейса", sizes.map { "$it%" }) {
                app.settings.edit().putInt("scale_percent", sizes[it]).apply()
                settings()
            }
        }
        val system = settingsGroup("Приложение")
        row("Журнал сбоев", into = system) { go(::crashReports) }
    }

    private fun settingsGroup(label: String): LinearLayout {
        body.addView(sectionTitle(label))
        return vertical().apply {
            background = HiFi.shape(HiFi.Surface, dp(18).toFloat(), HiFi.Line)
            setPadding(dp(7), dp(3), dp(7), dp(3))
        }.also { body.addView(it, margins(bottom = 8)) }
    }

    private fun check(group: LinearLayout, label: String, key: String, default: Boolean) {
        group.addView(Switch(this).apply {
            text = label
            setTextColor(HiFi.Primary)
            textSize = 15 * scale()
            minHeight = dp(52)
            setPadding(dp(7), dp(4), dp(5), dp(4))
            switchMinWidth = dp(40)
            switchPadding = dp(12)
            background = HiFi.control(Color.TRANSPARENT, dp(11).toFloat())
            trackDrawable = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked),
                    HiFi.shape(HiFi.AccentFill, dp(12).toFloat()).apply { setSize(dp(38), dp(21)) })
                addState(intArrayOf(),
                    HiFi.shape(HiFi.Raised, dp(12).toFloat()).apply { setSize(dp(38), dp(21)) })
            }
            thumbDrawable = HiFi.shape(HiFi.Primary, dp(10).toFloat(), HiFi.Line).apply { setSize(dp(19), dp(19)) }
            isChecked = app.settings.getBoolean(key, default)
            setOnCheckedChangeListener { _, value -> app.settings.edit().putBoolean(key, value).apply() }
        })
    }

    private fun frame(
        title: String, navigation: Boolean = true, mini: Boolean = true, scroll: Boolean = true,
        tab: Section? = null, playerHeader: Boolean = false, mirroredBackdrop: Boolean = false
    ) {
        pageId++
        page?.cancel()
        web?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        web = null
        coverJobs.toList().forEach(Job::cancel)
        coverJobs.clear()
        lyricsJob?.cancel()
        miniTitle = null
        miniSubtitle = null
        miniCover = null
        miniTrackId = null
        miniPlay = null
        miniPlaying = null
        details = null
        performer = null
        elapsed = null
        remaining = null
        seek = null
        cover = null
        lyricsPanel = null
        dial = null
        waveScreen = false
        nowPlayingNext = null
        shownNextIds = emptyList()
        downloadStatus = null
        lyricsText = null
        playerTrackId = null
        lyricTrackId = null
        userSeeking = false
        lyrics = null

        if (tab != null) section = tab
        val wide = wide()
        val showNav = navigation && active != null
        root = vertical().apply { background = HiFi.backdrop(wide, mirroredBackdrop) }
        val shell = if (wide && showNav) horizontal() else vertical()
        if (wide && showNav) {
            shell.addView(navigationBar(rail = true), LinearLayout.LayoutParams(dp(78), -2).apply {
                gravity = Gravity.CENTER_VERTICAL
                leftMargin = dp(10)
            })
        }
        val content = vertical()
        shell.addView(content, if (wide && showNav) LinearLayout.LayoutParams(0, -1, 1f)
            else LinearLayout.LayoutParams(-1, -1))
        root.addView(shell, LinearLayout.LayoutParams(-1, -1))
        val header = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (playerHeader) 48 else 64)
            setPadding(dp(16), 0, dp(12), 0)
        }
        if (history.isNotEmpty()) header.addView(
            iconButton(if (playerHeader) HiFiGlyph.DOWN else HiFiGlyph.BACK, "Назад", ::onBackPressed),
            square(42).apply { rightMargin = dp(10) }
        )
        header.addView(text(title, if (playerHeader) 14 else 29, if (playerHeader) HiFi.Secondary else HiFi.Primary).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        headerTools = horizontal()
        header.addView(headerTools)
        content.addView(header)
        body = vertical().apply { setPadding(dp(16), dp(4), dp(16), dp(12)) }
        if (scroll) {
            val viewport = ScrollView(this).apply {
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                addView(body)
            }
            content.addView(viewport, LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        if (showNav && mini) content.addView(miniPlayer(), footerMargin())
        if (showNav && !wide) content.addView(navigationBar(rail = false), footerMargin())
        if (Build.VERSION.SDK_INT >= 20) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
        }
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 20) root.requestApplyInsets()
        if (miniTitle != null) showPlayback(player.state.value)
    }

    private fun headerButton(glyph: HiFiGlyph, description: String, action: () -> Unit) {
        headerTools.addView(iconButton(glyph, description, action), square(42).apply { leftMargin = dp(6) })
    }

    private fun navigationBar(rail: Boolean) = (if (rail) vertical() else horizontal()).apply {
        background = HiFi.shape(HiFi.Surface, dp(29).toFloat(), HiFi.Line)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        val destinations = listOf(
            Triple(Section.WAVE, HiFiGlyph.WAVE, "Волна"), Triple(Section.SEARCH, HiFiGlyph.SEARCH, "Поиск"),
            Triple(Section.MUSIC, HiFiGlyph.LIBRARY, "Музыка"), Triple(Section.CAR, HiFiGlyph.CAR, "В авто")
        )
        for ((target, glyph, label) in destinations) {
            val selected = target == section
            val nav = tile(glyph, label, if (selected) HiFi.Selected else Color.TRANSPARENT,
                if (selected) HiFi.Accent else HiFi.Secondary, radius = 23) {
                when (target) {
                    Section.WAVE -> top { home(false) }
                    Section.SEARCH -> top { search() }
                    Section.MUSIC -> top(::music)
                    Section.CAR -> if (section != Section.CAR) go { nowPlaying(true) }
                }
            }
            nav.isSelected = selected
            addView(nav, if (rail) LinearLayout.LayoutParams(-1, dp(55))
                else LinearLayout.LayoutParams(0, dp(53), 1f))
        }
    }

    private fun miniPlayer() = horizontal().apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(55)
        background = HiFi.shape(HiFi.Surface, dp(20).toFloat(), HiFi.Line)
        setPadding(dp(6), dp(4), dp(4), dp(4))
        val openPlayer = { go { nowPlaying(false) } }
        val track = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { openPlayer() }
            isFocusable = true
            background = HiFi.control(Color.TRANSPARENT, dp(12).toFloat())
        }
        miniCover = HiFiArtwork(this@LegacyActivity, dp(11).toFloat()).also { track.addView(it, square(42)) }
        val names = vertical().apply { setPadding(dp(10), 0, dp(6), 0) }
        miniTitle = text("Сейчас играет", 15).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }.also(names::addView)
        miniSubtitle = text("", 12, HiFi.Secondary).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            .also(names::addView)
        track.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        addView(track, LinearLayout.LayoutParams(0, -2, 1f))
        miniPlay = iconButton(HiFiGlyph.PLAY, "Воспроизвести", player::toggle, HiFi.Selected).also { addView(it, square(44)) }
        addView(iconButton(HiFiGlyph.NEXT, "Следующий трек", player::next, Color.TRANSPARENT), square(44))
    }

    private fun load(block: suspend () -> Unit) {
        val loading = text("Загрузка…", 16)
        val container = body
        val token = pageId
        container.addView(loading)
        page = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (pageId == token) message(failure.message ?: "Не удалось загрузить данные")
            } finally {
                container.removeView(loading)
            }
        }
    }

    private fun task(block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            toast(failure.message ?: "Операция не выполнена")
        }
    }

    private fun options(title: String, labels: List<String>, choose: (Int) -> Unit) =
        AlertDialog.Builder(this).setTitle(title).setItems(labels.toTypedArray()) { _, i -> choose(i) }
            .setNegativeButton("Закрыть", null).show()

    private fun input(title: String, value: String = "", secret: Boolean = false, submit: (String) -> Unit) {
        val field = EditText(this).apply {
            setText(value)
            setSingleLine(true)
            if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle(title).setView(field).setNegativeButton("Отмена", null)
            .setPositiveButton("OK") { _, _ -> field.text.toString().trim().takeIf(String::isNotBlank)?.let(submit) }
            .show()
    }

    private fun confirm(title: String, action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(title).setNegativeButton("Отмена", null)
            .setPositiveButton("OK") { _, _ -> action() }.show()
    }

    private fun crashReports() {
        currentPage = ::crashReports
        frame("Журнал сбоев")
        load {
            val reports = withContext(Dispatchers.IO) { CrashLog.reports(this@LegacyActivity) }
            if (reports.isEmpty()) {
                message("Сбоев пока нет")
                return@load
            }
            largeButton("Поделиться журналом") {
                task {
                    val content = withContext(Dispatchers.IO) { CrashLog.fullText(this@LegacyActivity) }
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, content), "Поделиться журналом"))
                }
            }
            largeButton("Очистить журнал") {
                confirm("Очистить журнал?") {
                    task { withContext(Dispatchers.IO) { CrashLog.clear(this@LegacyActivity) }; crashReports() }
                }
            }
            reports.forEach { report ->
                row(report.time.toString(), report.summary) {
                    task {
                        val detail = withContext(Dispatchers.IO) { report.file.readText() }
                        AlertDialog.Builder(this@LegacyActivity).setTitle("Отчёт").setMessage(detail).setPositiveButton("Закрыть", null).show()
                    }
                }
            }
        }
    }

    private fun artistNames(track: TrackDetailsDto) = track.artists.mapNotNull { it.name }.joinToString(", ")
    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_SHORT).show()
    private fun time(ms: Int) = String.format(Locale.ROOT, "%d:%02d", ms / 60_000, ms / 1000 % 60)
    private fun scale() = app.settings.getInt("scale_percent", 100) / 100f
    private fun dp(value: Int) = (value * resources.displayMetrics.density * scale() + 0.5f).toInt()
    private fun logicalWidth() = (resources.configuration.screenWidthDp / scale()).toInt()
    private fun logicalHeight() = (resources.configuration.screenHeightDp / scale()).toInt()
    private fun wide() = logicalWidth() >= 500 && resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private fun square(size: Int) = LinearLayout.LayoutParams(dp(size), dp(size))
    private fun margins(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }
    private fun footerMargin() = LinearLayout.LayoutParams(-1, -2).apply {
        setMargins(dp(10), dp(4), dp(10), dp(7))
    }
    private fun vertical() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun text(label: String, size: Int, tone: Int = HiFi.Primary) = TextView(this).apply {
        text = label
        textSize = size * scale()
        setTextColor(tone)
        includeFontPadding = false
    }

    private fun trackTitle(size: Int, centered: Boolean) = text("", size).apply {
        setTypeface(null, Typeface.BOLD)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        if (centered) gravity = Gravity.CENTER
    }

    private fun trackSubtitle(centered: Boolean) = text("", 14, HiFi.Secondary).apply {
        setPadding(0, dp(5), 0, 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (centered) gravity = Gravity.CENTER
    }

    private fun sectionTitle(label: String) = text(label.uppercase(Locale.getDefault()), 12, HiFi.Secondary).apply {
        setTypeface(null, Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= 21) letterSpacing = .07f
        setPadding(dp(3), dp(12), dp(3), dp(8))
    }

    private fun button(label: String, action: () -> Unit) = button(label, HiFi.Surface, action)

    private fun button(label: String, tone: Int, action: () -> Unit) = Button(this).apply {
        text = label
        setAllCaps(false)
        textSize = 14 * scale()
        setTextColor(HiFi.Primary)
        setTypeface(null, Typeface.BOLD)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minHeight = dp(46)
        minimumHeight = dp(46)
        minimumWidth = 0
        minWidth = 0
        background = HiFi.control(tone, dp(22).toFloat())
        setOnClickListener { action() }
    }

    private fun Button.withIcon(glyph: HiFiGlyph): Button = apply {
        val icon = hifiIcon(glyph).apply { setBounds(0, 0, dp(16), dp(16)) }
        compoundDrawablePadding = dp(5)
        setCompoundDrawables(icon, null, null, null)
    }

    private fun iconButton(
        glyph: HiFiGlyph, description: String, action: () -> Unit, tone: Int = HiFi.Surface, tint: Int = HiFi.Primary
    ) = ImageView(this).apply {
        contentDescription = description
        setImageDrawable(hifiIcon(glyph, tint))
        setPadding(dp(11), dp(11), dp(11), dp(11))
        background = HiFi.control(tone, dp(24).toFloat())
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun tile(
        glyph: HiFiGlyph, label: String, backgroundColor: Int, tint: Int = HiFi.Primary, radius: Int = 14, action: () -> Unit
    ) = vertical().apply {
        gravity = Gravity.CENTER
        background = HiFi.control(backgroundColor, dp(radius).toFloat())
        contentDescription = label
        isFocusable = true
        setOnClickListener { action() }
        addView(ImageView(this@LegacyActivity).apply {
            setImageDrawable(hifiIcon(glyph, tint))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, square(21))
        addView(text(label, 10, tint).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(4), dp(2), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, margins())
    }

    private fun largeButton(label: String, action: () -> Unit) = largeButton(label, HiFi.Surface, action)

    private fun largeButton(label: String, tone: Int, action: () -> Unit) {
        body.addView(button(label, tone, action), margins(top = 5, bottom = 5))
    }

    private fun message(label: String) {
        body.addView(text(label, 15, HiFi.Secondary).apply { setPadding(dp(6), dp(10), dp(6), dp(10)) })
    }

    private fun row(
        title: String, subtitle: String? = null, glyph: HiFiGlyph? = null, into: LinearLayout = body,
        action: () -> Unit
    ) {
        into.addView(makeRow(title, subtitle, action, glyph, arrow = true), margins(top = 2, bottom = 2))
    }

    private fun makeRow(
        title: String, subtitle: String?, action: () -> Unit, glyph: HiFiGlyph? = null, artwork: View? = null,
        arrow: Boolean = false
    ): LinearLayout = horizontal().apply {
        isClickable = true
        isFocusable = true
        minimumHeight = dp(57)
        gravity = Gravity.CENTER_VERTICAL
        background = HiFi.control(Color.TRANSPARENT, dp(13).toFloat())
        setPadding(dp(7), dp(5), dp(7), dp(5))
        if (artwork != null) {
            addView(artwork, square(43).apply { rightMargin = dp(12) })
        } else if (glyph != null) {
            addView(ImageView(this@LegacyActivity).apply {
                background = HiFi.shape(HiFi.Raised, dp(11).toFloat())
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setImageDrawable(hifiIcon(glyph, HiFi.Secondary))
            }, square(37).apply { rightMargin = dp(12) })
        }
        val names = vertical()
        names.addView(text(title, 16).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
        })
        if (!subtitle.isNullOrBlank()) names.addView(trackSubtitle(centered = false).apply { text = subtitle })
        addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        if (arrow) addView(ImageView(this@LegacyActivity).apply {
            setImageDrawable(hifiIcon(HiFiGlyph.FORWARD, HiFi.Secondary))
        }, square(18))
        setOnClickListener { action() }
    }

    private companion object {
        const val AUTH_URL = "https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d"
        const val VOICE_REQUEST = 14
        const val PAGE_SIZE = 26
    }
}
