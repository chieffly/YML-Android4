package com.korenskoy.yandexmusic.legacy

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.Formatter
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceResponse
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.Switch
import android.util.LruCache
import android.view.ViewGroup
import com.korenskoy.yandexmusic.R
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
import kotlinx.coroutines.delay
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
    private var saveListPosition: (() -> Unit)? = null
    private var active: LegacyAccount? = null
    private var recoverAccounts = false
    private var accountLogin: Job? = null
    private val history = ArrayDeque<() -> Unit>()
    private var currentPage: (() -> Unit)? = null
    private var web: WebView? = null

    private lateinit var root: LinearLayout
    private lateinit var navigation: LinearLayout
    private lateinit var navigationItems: Map<Section, View>
    private lateinit var content: LinearLayout
    private lateinit var body: LinearLayout
    private var renderedScale = 0f

    private enum class Section(val label: String, val glyph: HiFiGlyph) {
        WAVE("Волна", HiFiGlyph.WAVE),
        LYRICS("Текст", HiFiGlyph.LYRICS),
        DOWNLOADS("Скачанные", HiFiGlyph.DOWNLOAD),
        PLAYLISTS("Плейлисты", HiFiGlyph.QUEUE),
        LIKED("Любимое", HiFiGlyph.HEART),
        SEARCH("Поиск", HiFiGlyph.SEARCH),
        SETTINGS("Настройки", HiFiGlyph.SETTINGS),
        VOLUME("Громкость", HiFiGlyph.VOLUME)
    }

    private var section = Section.WAVE
    private lateinit var details: TextView
    private lateinit var performer: TextView
    private lateinit var elapsed: TextView
    private lateinit var remaining: TextView
    private lateinit var seek: SeekBar
    private lateinit var cover: HiFiArtwork
    private lateinit var dial: HiFiDial
    private lateinit var shuffleButton: ImageView
    private lateinit var likeButton: ImageView
    private lateinit var downloadButton: ImageView
    private var accountStateJob: Job? = null
    private var playerDownloadJob: Job? = null
    private lateinit var nowPlayingNext: FrameLayout
    private var shownNext: TrackDetailsDto? = null
    private var playerTrack: TrackDetailsDto? = null
    private val coverCache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val coverRequests = Semaphore(3)
    private val pageCoverJobs = mutableSetOf<Job>()
    private var currentLyrics: LinearLayout? = null
    private var syncedLyrics: Lyrics.Synced? = null
    private var syncedLines = emptyList<TextView>()
    private var highlightedLine = -1
    private var lyricTrackId: String? = null
    private var lyricsJob: Job? = null
    private var userSeeking = false
    private var playbackError: String? = null
    private var downloadStatus: TextView? = null
    private var waveStart: Job? = null
    private var searchField: EditText? = null
    private var voiceStatus: TextView? = null
    private var voiceRecognizer: SpeechRecognizer? = null
    private var voicePermissionPage = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        frame("YML Авто")
        message("Загрузка…")
        task {
            active = try {
                withContext(Dispatchers.IO) { app.accounts.active() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                recoverAccounts = true
                null
            }
            bindAccountState()
            if (active == null) signIn() else {
                home()
                active?.let(::downloadLikedIfEnabled)
            }
        }
        scope.launch { player.state.collect(::showPlayback) }
        scope.launch { app.downloads.progress.collect { showDownloads(it) } }
    }

    override fun onDestroy() {
        stopVoiceSearch()
        web?.destroy()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (history.isEmpty()) super.onBackPressed() else history.removeLast().invoke()
    }

    override fun onStop() {
        stopVoiceSearch()
        super.onStop()
    }

    private fun go(screen: () -> Unit) {
        currentPage?.let(history::addLast)
        screen()
    }

    private fun top(screen: () -> Unit) {
        history.clear()
        screen()
    }

    private fun home() {
        val account = active ?: return signIn()
        currentPage = ::home
        tuneWave(account)
    }

    private fun signIn() {
        currentPage = ::signIn
        frame("Вход в Яндекс")
        val brand = ImageView(this).apply {
            setImageResource(com.korenskoy.yandexmusic.R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        body.addView(brand, square(88).apply { gravity = Gravity.CENTER; topMargin = dp(28); bottomMargin = dp(22) })
        body.addView(
            text("YML Авто", 28).apply { gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD) },
            margins(bottom = 24)
        )
        if (recoverAccounts) message("Сохранённые аккаунты недоступны. Войдите в тот же аккаунт, чтобы открыть скачанные треки.")
        largeButton("Войти в Яндекс", tone = HiFi.AccentFill) { go(::openLogin) }
        largeButton("Ввести токен") {
            input("Токен Яндекс Музыки", secret = true) { token -> addAccount(token) }
        }
    }

    private fun togglePlayerFavorite() {
        val account = active ?: return
        val track = player.state.value.track ?: return
        val add = track.idString.substringBefore(':') !in app.library(account).favoriteIds.value.orEmpty()
        task {
            app.catalog(account).like(track, add)
            if (active?.id != account.id) return@task
            if (add && app.settings.getBoolean("download_liked", false)) {
                app.downloads.start(account, listOf(track))
            }
            toast(if (add) "Добавлено в «Мне нравится»" else "Убрано из «Мне нравится»")
            if (currentPage == ::liked) liked()
        }
    }

    private fun dislikeCurrentTrack() {
        val account = active ?: return
        val track = player.state.value.track ?: return
        task {
            app.catalog(account).dislike(track, true)
            if (active?.id == account.id && player.state.value.track?.idString == track.idString) player.next()
        }
    }

    private fun openLogin() {
        currentPage = ::openLogin
        frame("Вход в Яндекс", scroll = false)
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
                frame("Вход в Яндекс")
                message("Проверяем аккаунт…")
                addAccount(token)
                return true
            }
        }
        body.addView(browser, LinearLayout.LayoutParams(-1, 0, 1f))
        browser.loadUrl(AUTH_URL)
    }

    private fun trustedLogin(uri: Uri): Boolean {
        val domain = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && (domain == "yandex.ru" || domain.endsWith(".yandex.ru") ||
            domain == "yandex.com" || domain.endsWith(".yandex.com"))
    }

    private fun addAccount(raw: String) {
        if (accountLogin?.isActive == true) return
        val token = raw.trim()
        if (token.isEmpty() || token.any(Char::isWhitespace)) {
            toast("Введите токен без пробелов"); return
        }
        val recoverUnreadable = recoverAccounts
        accountLogin = task {
            val account = try {
                val result = app.transport.api(token).getAccountStatus().result ?: error("Яндекс не принял токен")
                check(result.uidString.isNotBlank()) { "Яндекс не вернул идентификатор аккаунта" }
                LegacyAccount(result.uidString, result.displayUserName, token).also { verified ->
                    withContext(Dispatchers.IO) { app.accounts.add(verified, recoverUnreadable) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (currentPage == ::openLogin) signIn()
                throw failure
            }
            recoverAccounts = false
            player.stop()
            active = account
            bindAccountState()
            top { home() }
        }
    }

    private fun accounts() {
        currentPage = ::accounts
        frame("Аккаунты")
        largeButton("Добавить аккаунт") { go(::signIn) }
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
            bindAccountState()
        }
        top { if (active == null) signIn() else home() }
    }

    private fun bindAccountState() {
        accountStateJob?.cancel()
        playerDownloadJob?.cancel()
        showPlayerFavorite()
        showPlayerDownload(false)
        val account = active ?: return
        val library = app.library(account)
        accountStateJob = scope.launch {
            launch { player.restoreSession(account) }
            launch { attempt { app.catalog(account).refreshFavoriteIds() } }
            launch { library.favoriteIds.collect { showPlayerFavorite() } }
            library.downloadChanges.collect { refreshPlayerDownload() }
        }
    }

    private fun search(query: String = "", previousResults: MusicBrowseState? = null) {
        val account = active ?: return
        frame("Поиск", Section.SEARCH, scroll = false)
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
        searchField = field
        val resultArea = vertical()

        fun showResults(term: String, previous: MusicBrowseState? = null) {
            if (term.isEmpty()) {
                currentPage = { search() }
                val recentRows = vertical()
                val scroll = layoutInflater.inflate(R.layout.legacy_content_scroll, resultArea, false) as ScrollView
                scroll.verticalScrollbarPosition = View.SCROLLBAR_POSITION_RIGHT
                scroll.addView(recentRows)
                resultArea.addView(scroll, LinearLayout.LayoutParams(-1, -1))
                load(recentRows) {
                    val recent = withContext(Dispatchers.IO) { app.library(account).history() }
                    if (recent.isNotEmpty()) recentRows.addView(sectionTitle("Недавние запросы"))
                    recent.forEach { old -> row(old, glyph = HiFiGlyph.SEARCH, into = recentRows) { search(old) } }
                }
            } else {
                val results = previous ?: searchResults(account, term)
                currentPage = { search(term, results) }
                loadMusicList("Ничего не найдено", results, resultArea)
            }
        }

        var latestQuery = query
        var searchPending = false
        fun updateQuery(term: String, immediate: Boolean = false) {
            if (searchField !== field || (term == latestQuery && !(immediate && searchPending))) return
            latestQuery = term
            page?.cancel()
            saveListPosition = null
            resultArea.removeAllViews()

            searchPending = term.isNotEmpty() && !immediate
            if (searchPending) {
                currentPage = { search(term) }
                page = scope.launch {
                    delay(SEARCH_DEBOUNCE_MS)
                    searchPending = false
                    showResults(term)
                }
            } else {
                showResults(term)
            }
        }

        val submit = {
            field.text.toString().trim().takeIf(String::isNotEmpty)?.let {
                stopVoiceSearch()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(
                    field.windowToken,
                    0
                )
                updateQuery(it, immediate = true)
            }
            Unit
        }
        capsule.addView(iconButton(HiFiGlyph.SEARCH, "Найти", submit, Color.TRANSPARENT, HiFi.Secondary), square(42))
        capsule.addView(field, LinearLayout.LayoutParams(0, -1, 1f))
        tools.addView(capsule, LinearLayout.LayoutParams(0, dp(49), 1f))
        tools.addView(
            iconButton(HiFiGlyph.MIC, "Голосовой поиск или остановка записи", ::voiceSearch),
            square(46).apply { leftMargin = dp(6) })
        body.addView(tools, margins(bottom = 10))
        voiceStatus = text("", 14, HiFi.Accent).apply {
            visibility = View.GONE
            if (Build.VERSION.SDK_INT >= 19) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also { body.addView(it, margins(bottom = 10)) }
        body.addView(resultArea, LinearLayout.LayoutParams(-1, 0, 1f))
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                submit(); true
            } else false
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable) {
                if (voiceRecognizer == null) updateQuery(text.toString().trim())
            }
        })
        showResults(query, previousResults)
    }

    private fun searchResults(account: LegacyAccount, query: String): MusicBrowseState {
        val catalog = app.catalog(account)
        val queue = mutableListOf<TrackDetailsDto>()
        val seenArtists = mutableSetOf<String>()
        val seenAlbums = mutableSetOf<String>()
        val seenTracks = mutableSetOf<Pair<String, String?>>()
        return MusicBrowseState { index ->
            if (index == 0) withContext(Dispatchers.IO) { app.library(account).rememberSearch(query) }
            val result = catalog.search(query, index)
            val artists = result?.artists?.results.orEmpty().filter { it.idString?.let(seenArtists::add) ?: true }
            val albums = result?.albums?.results.orEmpty().filter { it.idString?.let(seenAlbums::add) ?: true }
            val tracks = result?.tracks?.results.orEmpty().filter {
                it.idString.isBlank() || seenTracks.add(it.idString to it.albumId)
            }
            val items = mutableListOf<MusicItem>()
            if (artists.isNotEmpty()) {
                if (index == 0) {
                    items.add(MusicItem.Heading("Лучший результат"))
                    items.add(artistRow(artists.first(), highlight = true))
                }
                val others = if (index == 0) artists.drop(1) else artists
                if (others.isNotEmpty()) {
                    items.add(MusicItem.Heading("Исполнители"))
                    items.addAll(others.map { artistRow(it) })
                }
            }
            if (tracks.isNotEmpty()) {
                items.add(MusicItem.Heading("Треки"))
                val start = queue.size
                queue.addAll(tracks)
                items.addAll(trackRows(account, queue, PlaylistSource.SEARCH, start = start))
            }
            if (albums.isNotEmpty()) {
                items.add(MusicItem.Heading("Альбомы"))
                items.addAll(albums.map { albumRow(it, searchResult = true) })
            }
            MusicPage(items, result?.hasNext(index) == true)
        }
    }

    private fun voiceSearch() {
        val field = searchField ?: return
        if (voiceRecognizer != null) {
            stopVoiceSearch()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showVoiceStatus("На устройстве нет службы распознавания речи")
            return
        }
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            voicePermissionPage = pageId
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_REQUEST)
            return
        }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(field.windowToken, 0)
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        voiceRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (voiceRecognizer === recognizer) showVoiceStatus("Слушаю…")
            }

            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                if (voiceRecognizer === recognizer) showVoiceStatus("Распознаю…")
            }

            override fun onPartialResults(results: Bundle?) {
                if (voiceRecognizer !== recognizer) return
                recognizedText(results)?.let {
                    field.setText(it)
                    field.setSelection(field.length())
                }
            }

            override fun onResults(results: Bundle?) {
                if (voiceRecognizer !== recognizer) return
                val query = recognizedText(results)
                stopVoiceSearch()
                if (query == null) showVoiceStatus("Речь не распознана") else search(query)
            }

            override fun onError(error: Int) {
                if (voiceRecognizer !== recognizer) return
                stopVoiceSearch()
                showVoiceStatus(
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Речь не распознана"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Нужен доступ к микрофону"
                        else -> "Не удалось распознать речь"
                    }
                )
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        showVoiceStatus("Подключаю микрофон…")
        try {
            recognizer.startListening(intent)
        } catch (_: RuntimeException) {
            stopVoiceSearch()
            showVoiceStatus("Не удалось запустить распознавание речи")
        }
    }

    private fun recognizedText(results: Bundle?) = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        ?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)

    private fun showVoiceStatus(status: String) {
        voiceStatus?.apply {
            updateText(status)
            visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun stopVoiceSearch() {
        val recognizer = voiceRecognizer ?: return
        voiceRecognizer = null
        recognizer.destroy()
        showVoiceStatus("")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode != VOICE_REQUEST) return
        val stillSearching = voicePermissionPage == pageId
        voicePermissionPage = -1
        if (!stillSearching) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) voiceSearch()
        else showVoiceStatus("Разрешите доступ к микрофону для голосового поиска")
    }

    private fun artist(artist: ArtistDto) {
        val account = active ?: return
        val id = artist.idString ?: return
        val catalog = app.catalog(account)
        val tracks = mutableListOf<TrackDetailsDto>()
        val trackResults = MusicBrowseState(
            playTracks = { player.play(account, tracks.toList(), 0, PlaylistSource.SEARCH) }
        ) { index ->
            val result = catalog.artistTracks(id, index)
            val start = tracks.size
            tracks.addAll(result.tracks)
            MusicPage(
                trackRows(account, tracks, PlaylistSource.SEARCH, start = start),
                result.pager?.hasNext == true
            )
        }
        val seenAlbums = mutableSetOf<String>()
        val albumResults = MusicBrowseState { index ->
            val result = catalog.artistAlbums(id, index)
            val albums = result.albums.filter { it.idString?.let(seenAlbums::add) ?: true }
            val hasNext = result.pager?.let { it.hasNext && result.albums.size < it.total } == true
            MusicPage(albums.map { albumRow(it) }, hasNext)
        }
        showArtist(artist, trackResults, albumResults, ArtistTab.TRACKS)
    }

    private enum class ArtistTab(val label: String) {
        TRACKS("Треки"), ALBUMS("Альбомы")
    }

    private fun showArtist(
        artist: ArtistDto, trackResults: MusicBrowseState, albumResults: MusicBrowseState, initialTab: ArtistTab
    ) {
        frame(artist.name ?: "Исполнитель", scroll = false)
        val tabs = horizontal().apply { isBaselineAligned = false }
        val listArea = vertical()
        var selected = initialTab

        fun selectTab(tab: ArtistTab) {
            tabs.getChildAt(selected.ordinal).isSelected = false
            selected = tab
            tabs.getChildAt(tab.ordinal).isSelected = true
            currentPage = { showArtist(artist, trackResults, albumResults, tab) }
            cancelPageLoads()
            listArea.removeAllViews()
            when (tab) {
                ArtistTab.TRACKS -> loadMusicList("Треков нет", trackResults, listArea)
                ArtistTab.ALBUMS -> loadMusicList("Альбомов нет", albumResults, listArea)
            }
        }

        val selectedState = intArrayOf(android.R.attr.state_selected)
        for (tab in ArtistTab.entries) {
            val choice = button(tab.label) { if (tab != selected) selectTab(tab) }.apply {
                val radius = dp(12).toFloat()
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), HiFi.shape(HiFi.Raised, radius))
                    addState(intArrayOf(android.R.attr.state_focused), HiFi.shape(HiFi.Selected, radius, HiFi.Accent))
                    addState(selectedState, HiFi.shape(HiFi.Selected, radius))
                    addState(intArrayOf(), HiFi.shape(HiFi.Surface, radius))
                }
                setTextColor(ColorStateList(arrayOf(selectedState, intArrayOf()), intArrayOf(HiFi.Accent, HiFi.Primary)))
            }
            tabs.addView(choice, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (tab == ArtistTab.ALBUMS) leftMargin = dp(6)
            })
        }
        body.addView(tabs, margins(bottom = 6))
        body.addView(listArea, LinearLayout.LayoutParams(-1, 0, 1f))
        selectTab(initialTab)
    }

    private fun album(album: AlbumDto) {
        val id = album.idString ?: return
        album(id, album.title)
    }

    private fun album(id: String, title: String?) {
        val account = active ?: return
        currentPage = { album(id, title) }
        frame(title ?: "Альбом", scroll = false)
        load { showTracks(account, app.catalog(account).album(id)?.tracks.orEmpty(), PlaylistSource.SEARCH) }
    }

    private fun liked() {
        val account = active ?: return
        currentPage = ::liked
        val more = iconButton(HiFiGlyph.MORE, "Действия с любимыми треками").apply { visibility = View.GONE }
        val refresh = catalogRefreshStatus()
        frame("Любимое", Section.LIKED, scroll = false, headerAction = more, headerStatus = refresh)
        loadCatalogList(app.catalog(account).liked(), refresh, "Треков нет", play = { tracks ->
            player.play(account, tracks, 0, PlaylistSource.LIBRARY)
        }) { tracks ->
            more.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
            more.setOnClickListener { anchor ->
                PopupMenu(this, anchor).apply {
                    menu.add("Скачать все").setOnMenuItemClickListener {
                        saveTracks(account, tracks)
                        true
                    }
                    show()
                }
            }
            trackRows(account, tracks, PlaylistSource.LIBRARY)
        }
    }

    private fun playlists() {
        val account = active ?: return
        currentPage = ::playlists
        val create = iconButton(HiFiGlyph.ADD, "Создать плейлист", {
            input("Название плейлиста") { title -> task { app.catalog(account).createPlaylist(title); playlists() } }
        })
        val refresh = catalogRefreshStatus()
        frame("Плейлисты", Section.PLAYLISTS, scroll = false, headerAction = create, headerStatus = refresh)
        loadCatalogList(app.catalog(account).playlists(), refresh, "Плейлистов пока нет") { lists ->
            lists.map { list ->
                MusicItem.Row(
                    list.title ?: "Плейлист", russianTrackCount(list.trackCount), MusicRowType.LINK,
                    key = list.key,
                    open = { go { playlist(list) } })
            }
        }
    }

    private fun playlist(list: UserPlaylistDto) {
        val account = active ?: return
        currentPage = { playlist(list) }
        val more = iconButton(HiFiGlyph.MORE, "Действия с плейлистом").apply { visibility = View.GONE }
        val refresh = catalogRefreshStatus()
        val title = frame(list.title ?: "Плейлист", scroll = false, headerAction = more, headerStatus = refresh)
        loadCatalogList(app.catalog(account).playlist(list), refresh, "Треков нет", play = { (_, tracks) ->
            player.play(account, tracks, 0, PlaylistSource.PLAYLIST)
        }) { (details, tracks) ->
            title?.text = details.title ?: list.title ?: "Плейлист"
            more.visibility = if (tracks.isEmpty() && details.isLikedByUser) View.GONE else View.VISIBLE
            more.setOnClickListener { playlistMenu(it, account, details, tracks) }
            trackRows(account, tracks, PlaylistSource.PLAYLIST, details)
        }
    }

    private fun playlistMenu(
        anchor: View,
        account: LegacyAccount,
        list: UserPlaylistDto,
        tracks: List<TrackDetailsDto>
    ) {
        val actions = linkedMapOf<String, () -> Unit>()
        if (tracks.isNotEmpty()) actions["Скачать плейлист"] = { saveTracks(account, tracks) }
        if (!list.isLikedByUser) {
            actions["Переименовать"] = {
                input("Название плейлиста", list.title.orEmpty()) { name ->
                    task { app.catalog(account).renamePlaylist(list, name); playlist(list.copy(title = name)) }
                }
            }
            val visibility = if (list.isPublic) "Сделать приватным" else "Сделать публичным"
            actions[visibility] = { task { app.catalog(account).visibility(list, !list.isPublic); playlist(list) } }
            actions["Удалить"] = {
                confirm("Удалить плейлист?") { task { app.catalog(account).deletePlaylist(list); onBackPressed() } }
            }
        }
        val menu = PopupMenu(this, anchor)
        for ((label, action) in actions) {
            menu.menu.add(label).setOnMenuItemClickListener { action(); true }
        }
        menu.show()
    }

    private fun downloads() {
        val account = active ?: return
        currentPage = ::downloads
        val refresh = iconButton(HiFiGlyph.REFRESH, "Обновить список", ::downloads)
        frame("Скачанные", Section.DOWNLOADS, scroll = false, headerAction = refresh)
        downloadStatus = text("", 15).also(body::addView)
        showDownloads(app.downloads.progress.value)
        load {
            val tracks = withContext(Dispatchers.IO) { app.library(account).downloads().map { it.track } }
            showTracks(account, tracks, PlaylistSource.OFFLINE)
        }
    }

    private fun saveTracks(account: LegacyAccount, tracks: List<TrackDetailsDto>) {
        if (app.downloads.start(account, tracks)) toast("Загрузка началась")
        else toast("Дождитесь завершения скачивания или удаления треков")
    }

    private fun downloadCurrentTrack() {
        val account = active ?: return
        val track = player.state.value.track ?: return
        task {
            val saved = withContext(Dispatchers.IO) { app.library(account).isDownloaded(track) }
            if (active?.id != account.id) return@task
            if (saved) toast("Трек уже скачан") else saveTracks(account, listOf(track))
        }
    }

    private fun downloadLikedIfEnabled(account: LegacyAccount) {
        if (!app.settings.getBoolean("download_liked", false)) return
        task {
            val liked = app.catalog(account).liked().latest()
            val known =
                withContext(Dispatchers.IO) { app.library(account).downloads().map { it.track.idString }.toSet() }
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

    private fun showTracks(
        account: LegacyAccount, tracks: List<TrackDetailsDto>, source: PlaylistSource,
        list: UserPlaylistDto? = null
    ) {
        if (tracks.isEmpty()) {
            message("Треков нет"); return
        }
        body.addView(playButton("Слушать") { player.play(account, tracks, 0, source) }, 0, margins(bottom = 6))
        showMusicList(trackRows(account, tracks, source, list))
    }

    private fun trackRows(
        account: LegacyAccount, tracks: List<TrackDetailsDto>, source: PlaylistSource,
        list: UserPlaylistDto? = null, start: Int = 0
    ): List<MusicItem.Row> = (start until tracks.size).map { index ->
        val track = tracks[index]
        MusicItem.Row(
            track.title ?: "Трек", artistNames(track), MusicRowType.TRACK, coverUri = track.coverUri,
            open = { player.play(account, tracks.toList(), index, source) }, menu = { trackMenu(track, source, list) },
            key = track.idString)
    }

    private fun artistRow(artist: ArtistDto, highlight: Boolean = false) =
        MusicItem.Row(
            artist.name ?: "Исполнитель", "Исполнитель", MusicRowType.ARTIST, coverUri = artist.coverUri,
            highlight = highlight, open = { go { artist(artist) } })

    private fun albumRow(album: AlbumDto, searchResult: Boolean = false) = MusicItem.Row(
        album.title ?: "Альбом",
        if (searchResult) album.artists.mapNotNull { it.name }.joinToString(", ") else album.year?.toString(),
        MusicRowType.COVER_LINK,
        coverUri = album.coverUri,
        open = { go { album(album) } }
    )

    private fun showMusicList(items: List<MusicItem>, container: LinearLayout = body): ListView {
        val list = layoutInflater.inflate(R.layout.legacy_music_list, container, false) as ListView
        list.verticalScrollbarPosition = View.SCROLLBAR_POSITION_RIGHT
        list.setItemsCanFocus(true)
        list.adapter = MusicListAdapter(items)
        container.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        return list
    }

    private fun catalogRefreshStatus() = text("Обновление…", 13, HiFi.Secondary).apply {
        visibility = View.INVISIBLE
        maxLines = 1
    }

    private fun <T : Any> loadCatalogList(
        entry: LegacyLibrary.CatalogEntry<T>,
        refreshStatus: TextView,
        emptyMessage: String,
        play: ((T) -> Unit)? = null,
        rows: (T) -> List<MusicItem.Row>
    ) {
        val token = pageId
        var snapshot: T? = null
        val items = mutableListOf<MusicItem.Row>()
        val listen = play?.let { action ->
            playButton("Слушать") { snapshot?.let(action) }.also {
                it.visibility = View.GONE
                body.addView(it, margins(bottom = 6))
            }
        }
        val message = messageView("Загрузка…").also(body::addView)
        val list = showMusicList(items).apply { visibility = View.GONE }

        fun render(data: T) {
            if (data == snapshot) return
            val first = list.firstVisiblePosition
            val top = list.getChildAt(0)?.top?.minus(list.paddingTop)
            val key = items.getOrNull(first)?.key
            val updated = rows(data)
            snapshot = data
            items.clear()
            items.addAll(updated)
            val hasRows = items.isNotEmpty()
            val visibility = if (hasRows) View.VISIBLE else View.GONE
            listen?.visibility = visibility
            list.visibility = visibility
            message.text = emptyMessage
            message.visibility = if (hasRows) View.GONE else View.VISIBLE
            (list.adapter as MusicListAdapter).notifyDataSetChanged()
            if (hasRows && top != null) {
                val index = if (key != null && items.getOrNull(first)?.key != key) {
                    items.indexOfFirst { it.key == key }.takeIf { it >= 0 } ?: first
                } else first
                list.setSelectionFromTop(index.coerceAtMost(items.lastIndex), top)
            }
        }

        page = scope.launch {
            try {
                entry.cached()?.let {
                    if (pageId != token) return@launch
                    render(it)
                    refreshStatus.visibility = View.VISIBLE
                }
                val fresh = entry.refresh()
                if (pageId == token) render(fresh)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (pageId == token && snapshot == null) {
                    message.text = failure.message ?: "Не удалось загрузить список"
                }
            } finally {
                refreshStatus.visibility = View.INVISIBLE
            }
        }
    }

    private fun loadMusicList(emptyMessage: String, state: MusicBrowseState, container: LinearLayout = body) {
        val items = state.items
        val listen = state.playTracks?.let { action ->
            playButton("Слушать", action).apply {
                visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
                container.addView(this, margins(bottom = 6))
            }
        }
        val list = showMusicList(items, container = container)
        if (items.isEmpty()) list.visibility = View.GONE
        else list.setSelectionFromTop(state.firstVisible, state.topOffset)
        saveListPosition = {
            list.getChildAt(0)?.let { first ->
                state.firstVisible = list.firstVisiblePosition
                state.topOffset = first.top - list.paddingTop
            }
        }
        val status = vertical().also(container::addView)
        val token = pageId
        var loading = false
        var failed = false

        fun isCurrent() = pageId == token && list.parent === container

        fun loadNext() {
            if (!isCurrent() || !state.hasNext || loading || failed) return
            loading = true
            status.removeAllViews()
            status.addView(messageView("Загрузка…"))
            page = scope.launch {
                try {
                    val result = state.fetch(state.nextIndex)
                    if (!isCurrent()) return@launch
                    state.nextIndex++
                    state.hasNext = result.hasNext && result.items.isNotEmpty()
                    items.addAll(result.items)
                    status.removeAllViews()
                    if (items.isEmpty()) {
                        status.addView(messageView(emptyMessage))
                    } else {
                        listen?.visibility = View.VISIBLE
                        list.visibility = View.VISIBLE
                        (list.adapter as MusicListAdapter).notifyDataSetChanged()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (!isCurrent()) return@launch
                    failed = true
                    status.removeAllViews()
                    status.addView(messageView(failure.message ?: "Не удалось загрузить список"))
                    status.addView(button("Повторить") {
                        failed = false
                        loadNext()
                    }, margins(top = 4, bottom = 4))
                } finally {
                    loading = false
                }
            }
        }

        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, scrollState: Int) = Unit

            override fun onScroll(
                view: AbsListView,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int
            ) {
                if (visibleItemCount > 0 && firstVisibleItem + visibleItemCount >= totalItemCount - LIST_PREFETCH_ROWS) {
                    view.post {
                        if (list.lastVisiblePosition >= items.lastIndex - LIST_PREFETCH_ROWS) loadNext()
                    }
                }
            }
        })
        if (items.isEmpty()) {
            if (state.hasNext) loadNext() else status.addView(messageView(emptyMessage))
        }
    }

    private enum class MusicRowType(val glyph: HiFiGlyph? = null) {
        LINK, COVER_LINK(HiFiGlyph.NOTE), ARTIST(HiFiGlyph.PERSON), TRACK(HiFiGlyph.NOTE)
    }

    private sealed interface MusicItem {
        data class Heading(val title: String) : MusicItem
        data class Row(
            val title: String,
            val subtitle: String?,
            val type: MusicRowType,
            val coverUri: String? = null,
            val highlight: Boolean = false,
            val open: () -> Unit,
            val menu: (() -> Unit)? = null,
            val key: String? = null
        ) : MusicItem
    }

    private data class MusicPage(val items: List<MusicItem>, val hasNext: Boolean)

    private class MusicBrowseState(
        val playTracks: (() -> Unit)? = null,
        val fetch: suspend (Int) -> MusicPage
    ) {

        val items = mutableListOf<MusicItem>()
        var nextIndex = 0
        var hasNext = true
        var firstVisible = 0
        var topOffset = 0
    }

    private inner class MusicListAdapter(private val items: List<MusicItem>) : BaseAdapter() {

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun hasStableIds() = true
        override fun getViewTypeCount() = MusicRowType.entries.size + 1
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = getItem(position) is MusicItem.Row
        override fun getItemViewType(position: Int) = when (val item = getItem(position)) {
            is MusicItem.Heading -> 0
            is MusicItem.Row -> item.type.ordinal + 1
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            when (val item = getItem(position)) {
                is MusicItem.Heading -> (convertView as? TextView ?: sectionTitle("")).apply {
                    text = item.title.uppercase(Locale.getDefault())
                }

                is MusicItem.Row -> (convertView as? MusicRowView ?: MusicRowView(item.type)).apply { bind(item) }
            }
    }

    private inner class MusicRowView(private val type: MusicRowType) : LinearLayout(this@LegacyActivity) {

        private val artwork = type.glyph?.let { glyph ->
            val radius = if (type == MusicRowType.ARTIST) 22 else 9
            HiFiArtwork(this@LegacyActivity, dp(radius).toFloat(), glyph)
        }
        private val row = RowView(artwork = artwork, arrow = type != MusicRowType.TRACK)
        private val more = if (type == MusicRowType.TRACK) {
            iconButton(HiFiGlyph.MORE, "Действия с треком", tone = Color.TRANSPARENT, tint = HiFi.Secondary)
        } else null
        private var boundCover: String? = null
        private var coverJob: Job? = null
        private var highlighted = false

        init {
            gravity = Gravity.CENTER_VERTICAL
            addView(row, LayoutParams(0, -2, 1f))
            more?.let { addView(it, square(44)) }
        }

        fun bind(item: MusicItem.Row) {
            row.bind(item.title, item.subtitle, item.open)
            if (highlighted != item.highlight) {
                highlighted = item.highlight
                row.minimumHeight = dp(if (highlighted) 72 else 57)
                row.background = HiFi.control(if (highlighted) HiFi.Selected else Color.TRANSPARENT, dp(13).toFloat())
            }
            item.menu?.let { menu ->
                row.setOnLongClickListener { menu(); true }
                more?.setOnClickListener { menu() }
            }
            if (artwork != null && item.coverUri != boundCover) {
                boundCover = item.coverUri
                coverJob?.cancel()
                coverJob = bindCover(artwork, item.coverUri, "200x200", pageBound = true)
            }
        }
    }

    private fun trackMenu(track: TrackDetailsDto, source: PlaylistSource, playlist: UserPlaylistDto?) {
        val account = active ?: return
        val catalog = app.catalog(account)
        val actions = linkedMapOf<String, () -> Unit>(
            "Воспроизвести следующим" to { player.enqueue(track, immediately = true); showUpcoming() },
            "В конец очереди" to { player.enqueue(track, immediately = false); showUpcoming() },
            "Добавить в плейлист" to {
                task {
                    val choices = catalog.playlists().latest().filterNot { it.isLikedByUser }
                    if (choices.isEmpty()) toast("Сначала создайте плейлист") else
                        options("Добавить в плейлист", choices.map { it.title ?: "Плейлист" }) { i ->
                            task { catalog.insert(choices[i], track); toast("Трек добавлен") }
                        }
                }
            }
        )
        if (source == PlaylistSource.OFFLINE) actions["Удалить скачанный трек"] = {
            task { withContext(Dispatchers.IO) { app.library(account).deleteDownload(track) }; downloads() }
        }
        track.artists.firstOrNull { it.idString != null }
            ?.let { artist -> actions["Об исполнителе"] = { go { artist(artist) } } }
        if (track.albumId != null) actions["Открыть альбом"] = { openTrackAlbum(track) }
        if (playlist != null && !playlist.isLikedByUser) {
            val position =
                playlist.tracks.indexOfFirst { it.trackId?.substringBefore(':') == track.idString.substringBefore(':') }
            if (position >= 0) {
                actions["Удалить из плейлиста"] = { task { catalog.remove(playlist, position); playlist(playlist) } }
                if (position > 0) actions["Выше в плейлисте"] =
                    { task { catalog.move(playlist, position, -1); playlist(playlist) } }
                if (position < playlist.tracks.lastIndex) actions["Ниже в плейлисте"] = {
                    task { catalog.move(playlist, position, 1); playlist(playlist) }
                }
            }
        }
        options(track.title ?: "Трек", actions.keys.toList()) { actions.values.elementAt(it).invoke() }
    }

    private fun openTrackAlbum(track: TrackDetailsDto) {
        val id = track.albumId ?: return
        go { album(id, track.albums.firstOrNull()?.title) }
    }

    private fun playbackPanel() = vertical().apply {
        setPadding(dp(16), dp(6), dp(16), dp(12))

        val playerBody = vertical()
        val fullCover = HiFiArtwork(context, dp(22).toFloat()).apply {
            contentDescription = "Обложка трека, открыть альбом"
            isFocusable = true
            setOnClickListener {
                val track = player.state.value.track
                if (active != null && track?.albumId != null) openTrackAlbum(track)
                else toast("Альбом недоступен")
            }
        }
        cover = fullCover
        val artwork = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // Only size the cover after the weighted layout assigns the remaining height.
                val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                    minOf(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec), dp(300))
                } else 0
                val layout = fullCover.layoutParams
                layout.width = size
                layout.height = size
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(fullCover, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        }
        playerBody.addView(artwork, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(6)
            bottomMargin = dp(8)
        })

        val names = FrameLayout(context)
        val titleBlock = vertical().apply {
            isFocusable = true
            background = HiFi.control(Color.TRANSPARENT, dp(10).toFloat())
            setOnClickListener {
                val artist = player.state.value.track?.artists?.firstOrNull { it.idString != null }
                if (active != null && artist != null) go { artist(artist) }
                else toast("Исполнитель недоступен")
            }
        }
        details = trackTitle(22).apply { gravity = Gravity.CENTER }.also(titleBlock::addView)
        performer = trackSubtitle().apply { gravity = Gravity.CENTER }.also(titleBlock::addView)
        names.addView(titleBlock, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(42)
            rightMargin = dp(42)
        })
        names.addView(iconButton(HiFiGlyph.MORE, "Действия с треком", {
            val state = player.state.value
            state.track?.let { trackMenu(it, state.source, null) } ?: toast("Трек не выбран")
        }), FrameLayout.LayoutParams(dp(38), dp(38), Gravity.RIGHT or Gravity.CENTER_VERTICAL))
        playerBody.addView(names)
        seek = makeSeekBar().also { playerBody.addView(it, LinearLayout.LayoutParams(-1, dp(32))) }
        val timeRow = horizontal()
        elapsed = text("0:00", 12, HiFi.Secondary).also { timeRow.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        remaining = text("0:00", 12, HiFi.Secondary).also(timeRow::addView)
        playerBody.addView(timeRow, margins(bottom = 4))

        dial = HiFiDial(context, ring = false).apply {
            contentDescription = "Воспроизвести"
            setOnClickListener { player.toggle() }
        }
        likeButton = iconButton(HiFiGlyph.HEART, "Добавить в «Любимое»", ::togglePlayerFavorite)
        downloadButton = iconButton(HiFiGlyph.DOWNLOAD, "Скачать трек", ::downloadCurrentTrack)
        val dislike = iconButton(HiFiGlyph.DISLIKE, "Не нравится", ::dislikeCurrentTrack)
        shuffleButton = iconButton(HiFiGlyph.SHUFFLE, "Перемешать", {
            player.shuffle()
            showShuffle()
            showUpcoming()
        })
        val previous = iconButton(HiFiGlyph.PREVIOUS, "Предыдущий трек", player::previous)
        val next = iconButton(HiFiGlyph.NEXT, "Следующий трек", player::next)
        val controls = horizontal().apply { gravity = Gravity.CENTER; isBaselineAligned = false }
        listOf(
            dislike,
            shuffleButton,
            previous,
            dial,
            next,
            downloadButton,
            likeButton
        ).forEach { control ->
            val primary = control === dial
            controls.addView(
                control, LinearLayout.LayoutParams(0, dp(if (primary) 58 else 44), if (primary) 1.25f else 1f)
                    .apply {
                        leftMargin = when (control) {
                            dislike -> 0
                            shuffleButton, downloadButton -> dp(14)
                            else -> dp(2)
                        }
                        rightMargin = if (control === likeButton) 0 else dp(2)
                    })
        }
        playerBody.addView(controls, margins(bottom = 8))
        addView(ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(playerBody)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(text("Далее", 12, HiFi.Secondary), margins(bottom = 4))
        addView(horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            nowPlayingNext = FrameLayout(context).also { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
            addView(iconButton(HiFiGlyph.QUEUE, "Очередь", ::queue), square(44).apply { leftMargin = dp(8) })
        })
        playerTrack = null
        shownNext = null
        userSeeking = false
    }

    private fun styledSeekBar(
        bar: SeekBar = SeekBar(this), thumbSize: Int = 13, thumbColor: Int = HiFi.Accent, showBuffer: Boolean = false
    ) = bar.apply {
        val radius = dp(3).toFloat()
        val layers = buildList {
            add(HiFi.shape(HiFi.Line, radius))
            if (showBuffer) add(ClipDrawable(HiFi.shape(HiFi.BufferedLine, radius), Gravity.LEFT, ClipDrawable.HORIZONTAL))
            add(ClipDrawable(HiFi.shape(HiFi.Accent, radius), Gravity.LEFT, ClipDrawable.HORIZONTAL))
        }
        val track = LayerDrawable(layers.toTypedArray())
        track.setId(0, android.R.id.background)
        if (showBuffer) track.setId(1, android.R.id.secondaryProgress)
        track.setId(layers.lastIndex, android.R.id.progress)
        progressDrawable = track
        thumb = object : android.graphics.drawable.GradientDrawable() {
            override fun getIntrinsicWidth() = dp(thumbSize)
            override fun getIntrinsicHeight() = dp(thumbSize)
        }.apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(thumbColor)
            setStroke(dp(2), HiFi.Surface)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) splitTrack = false
    }

    private fun makeSeekBar() = styledSeekBar(thumbColor = HiFi.Primary, showBuffer = true).apply {
        // Jelly Bean needs room for the thumb within the padded height to keep the track bounds valid.
        setPadding(dp(7), dp(9), dp(7), dp(9))
        contentDescription = "Позиция воспроизведения"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                userSeeking = false; player.seek(bar.progress)
            }

            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) = Unit
        })
    }

    private fun queue() {
        val tracks = player.queueSnapshot()
        if (tracks.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Очередь").setMessage("Очередь пуста")
                .setNegativeButton("Закрыть", null).show()
            return
        }
        options(
            "Очередь",
            tracks.map { "${it.title ?: ("Трек")} - ${it.artists.firstOrNull()?.name ?: "?"}" },
            player::playQueued
        )
    }

    private fun showPlayback(state: LegacyPlaybackState) {
        val track = state.track
        if (state.problem != null && state.problem != playbackError) toast(state.problem)
        playbackError = state.problem
        val fraction = if (state.duration > 0) state.position.toFloat() / state.duration else 0f
        dial.update(state.playing, state.loading, fraction)
        details.updateText(track?.title ?: if (state.loading) "Загрузка…" else "Трек не выбран")
        performer.updateText(
            listOfNotNull(track?.let(::artistNames), state.quality)
                .filter(String::isNotBlank).joinToString("  ·  ")
        )
        performer.visibility = if (performer.length() == 0) View.GONE else View.VISIBLE
        elapsed.updateText(time(state.position))
        remaining.updateText(if (state.duration > 0) "−" + time((state.duration - state.position).coerceAtLeast(0)) else "0:00")
        if (!userSeeking) {
            if (seek.max != state.duration) seek.max = state.duration
            if (seek.progress != state.position) seek.progress = state.position
        }
        // The drawable can show a percentage before the decoder knows the track duration.
        val bufferLayer = (seek.progressDrawable as LayerDrawable).findDrawableByLayerId(android.R.id.secondaryProgress)
        bufferLayer.level = state.bufferedPercent * 100
        if (playerTrack?.idString != track?.idString || playerTrack?.coverUri != track?.coverUri) {
            val trackChanged = playerTrack?.idString != track?.idString
            playerTrack = track
            bindCover(cover, track?.coverUri, "400x400")
            showPlayerFavorite()
            if (trackChanged) {
                showPlayerDownload(false)
                refreshPlayerDownload()
            }
        }
        showShuffle()
        showUpcoming()
        showCurrentLyrics(track, state.position)
    }

    private fun showShuffle() {
        val available = player.canShuffle
        val selected = available && player.shuffleEnabled
        if (shuffleButton.isEnabled == available && shuffleButton.isSelected == selected) return
        shuffleButton.isEnabled = available
        shuffleButton.isFocusable = available
        shuffleButton.isSelected = selected
        shuffleButton.alpha = if (available) 1f else .45f
        shuffleButton.setImageDrawable(hifiIcon(HiFiGlyph.SHUFFLE, if (selected) HiFi.Accent else HiFi.Primary))
        shuffleButton.contentDescription = when {
            !available -> "Перемешивание недоступно в «Моей волне»"
            selected -> "Отключить перемешивание"
            else -> "Перемешать"
        }
    }

    private fun showPlayerFavorite() {
        val id = player.state.value.track?.idString?.substringBefore(':')
        val ids = active?.let { app.library(it).favoriteIds.value }.orEmpty()
        val liked = id != null && id in ids
        if (likeButton.isSelected == liked) return
        likeButton.isSelected = liked
        likeButton.setImageDrawable(
            if (liked) hifiIcon(
                HiFiGlyph.HEART_FILLED,
                HiFi.Accent
            ) else hifiIcon(HiFiGlyph.HEART)
        )
        likeButton.contentDescription = if (liked) "Убрать из «Любимого»" else "Добавить в «Любимое»"
    }

    private fun refreshPlayerDownload() {
        playerDownloadJob?.cancel()
        val account = active ?: return
        val track = player.state.value.track ?: return
        playerDownloadJob = scope.launch {
            val saved = withContext(Dispatchers.IO) { app.library(account).isDownloaded(track) }
            if (active?.id == account.id && player.state.value.track?.idString == track.idString) {
                showPlayerDownload(saved)
            }
        }
    }

    private fun showPlayerDownload(saved: Boolean) {
        if (downloadButton.isSelected == saved) return
        downloadButton.isSelected = saved
        downloadButton.setImageDrawable(hifiIcon(HiFiGlyph.DOWNLOAD, if (saved) HiFi.Accent else HiFi.Primary))
        downloadButton.contentDescription = if (saved) "Трек скачан" else "Скачать трек"
    }

    private fun lyricsPage() {
        currentPage = ::lyricsPage
        frame("Текст", Section.LYRICS)
        currentLyrics = vertical().also(body::addView)
        val state = player.state.value
        showCurrentLyrics(state.track, state.position)
    }

    private fun showCurrentLyrics(track: TrackDetailsDto?, position: Int) {
        val output = currentLyrics ?: return
        if (lyricTrackId == track?.idString && output.childCount > 0) {
            highlightLyric(position)
            return
        }
        lyricsJob?.cancel()
        lyricTrackId = track?.idString
        syncedLyrics = null
        syncedLines = emptyList()
        highlightedLine = -1
        output.removeAllViews()
        (body.parent as? ScrollView)?.scrollTo(0, 0)
        val account = active
        if (track == null || account == null) {
            output.addView(text("Трек не выбран", 15, HiFi.Secondary))
            return
        }
        output.addView(text(track.title ?: "Трек", 20).apply { setTypeface(null, Typeface.BOLD) })
        val loading = text("Загрузка…", 15, HiFi.Secondary)
        output.addView(loading, margins(top = 12))
        lyricsJob = scope.launch {
            val loaded = attempt { app.catalog(account).lyrics(track) }
            if (currentLyrics !== output || lyricTrackId != track.idString) return@launch
            output.removeView(loading)
            when (loaded) {
                is Lyrics.Plain -> output.addView(text(loaded.text, 17).apply {
                    setLineSpacing(dp(5).toFloat(), 1f)
                }, margins(top = 12))

                is Lyrics.Synced -> {
                    syncedLyrics = loaded
                    syncedLines = loaded.lines.map { line ->
                        text(line.text, 17, HiFi.Secondary).also { output.addView(it, margins(top = 10)) }
                    }
                    highlightLyric(player.state.value.position)
                }

                null -> output.addView(text("Текст песни недоступен", 15, HiFi.Secondary), margins(top = 12))
            }
        }
    }

    private fun highlightLyric(position: Int) {
        val lyrics = syncedLyrics ?: return
        val index = LyricsParser.currentIndex(lyrics.lines, position.toLong())
        if (index == highlightedLine) return
        syncedLines.getOrNull(highlightedLine)?.setTextColor(HiFi.Secondary)
        highlightedLine = index
        val line = syncedLines.getOrNull(index) ?: return
        line.setTextColor(HiFi.Accent)
        val viewport = body.parent as? ScrollView ?: return
        val output = currentLyrics ?: return
        viewport.post {
            if (currentLyrics === output && syncedLines.getOrNull(highlightedLine) === line) {
                viewport.smoothScrollTo(0, (output.top + line.top - viewport.height / 3).coerceAtLeast(0))
            }
        }
    }

    private fun TextView.updateText(value: String) {
        if (!TextUtils.equals(text, value)) text = value
    }

    private fun showUpcoming() {
        val next = player.upcomingTrack()
        if (next == shownNext && nowPlayingNext.childCount > 0) return
        shownNext = next
        nowPlayingNext.removeAllViews()
        val card = if (next == null) {
            text("Следующий трек пока неизвестен", 14, HiFi.Secondary).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(57)
                setPadding(dp(12), dp(5), dp(12), dp(5))
                background = HiFi.shape(HiFi.Surface, dp(13).toFloat())
            }
        } else {
            makeRow(
                next.title ?: "Трек", artistNames(next), player::next,
                artwork = artworkView(next.coverUri, 8, pageBound = false), arrow = true
            ).apply {
                background = HiFi.control(HiFi.Surface, dp(13).toFloat())
            }
        }
        nowPlayingNext.addView(card, FrameLayout.LayoutParams(-1, -2))
    }

    private fun artworkView(uri: String?, radius: Int, glyph: HiFiGlyph = HiFiGlyph.NOTE, pageBound: Boolean = true) =
        HiFiArtwork(this, dp(radius).toFloat(), glyph).apply {
            bindCover(this, uri, "200x200", pageBound)
        }

    private fun bindCover(view: HiFiArtwork, uri: String?, dimensions: String, pageBound: Boolean = false): Job? {
        val url = uri.toCoverUrl(dimensions)?.takeIf { it.startsWith("https://", ignoreCase = true) }
        view.tag = url
        view.setBitmap(null)
        if (url == null) return null
        coverCache.get(url)?.let { view.setBitmap(it); return null }
        val imageJob = scope.launch {
            val bitmap = attempt {
                coverRequests.withPermit { coverCache.get(url) ?: withContext(Dispatchers.IO) { artwork(url) } }
            } ?: return@launch
            coverCache.put(url, bitmap)
            if (view.tag == url) view.setBitmap(bitmap)
        }
        if (pageBound) {
            pageCoverJobs.add(imageJob)
            imageJob.invokeOnCompletion { pageCoverJobs.remove(imageJob) }
        }
        return imageJob
    }

    private fun artwork(url: String): Bitmap? {
        val sourceUrl = app.transport.httpsUrl(url)
        // The music CDN rejects the legacy TLS handshake. The same image paths work on the avatars CDN.
        val requestUrl = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT &&
            sourceUrl.host() == "music-avatars.music.yandex.net"
        ) {
            sourceUrl.newBuilder().host("avatars.mds.yandex.net").build()
        } else {
            sourceUrl
        }
        val request = Request.Builder().url(requestUrl).build()
        return app.transport.files.newCall(request).execute().use { response ->
            val input = response.body()?.source() ?: return@use null
            if (!response.isSuccessful || input.request(512L * 1024 + 1)) return@use null
            val bytes = input.readByteArray()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val sample = BitmapFactory.Options()
                .apply { inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 300) }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample)
        }
    }

    private fun tuneWave(account: LegacyAccount) {
        val catalog = app.catalog(account)
        var saved = WaveTuning()
        var diversity: WaveDiversity? = null
        var mood: WaveMood? = null
        var language: WaveLanguage? = null
        val listen = playButton("Слушать волну") {
            if (waveStart?.isActive == true) return@playButton
            val chosenDiversity = diversity
            val chosenMood = mood
            val chosenLanguage = language
            if (chosenDiversity == null && chosenMood == null && chosenLanguage == null) {
                player.wave(account)
                return@playButton
            }
            val tuningLoad = page
            val token = pageId
            waveStart = task {
                tuningLoad?.join()
                if (pageId != token) return@task
                val tuning = WaveTuning(
                    chosenDiversity ?: saved.diversity,
                    chosenMood ?: saved.mood,
                    chosenLanguage ?: saved.language,
                )
                if (tuning != saved) {
                    catalog.tuneWave(tuning)
                    saved = tuning
                }
                if (pageId == token && active?.id == account.id) player.wave(account)
            }
        }
        frame(null, Section.WAVE, headerAction = listen)
        val selectDiversity = waveChoices(
            "Характер", saved.diversity,
            WaveDiversity.ANY to "Любой",
            WaveDiversity.FAVORITE to "Любимое",
            WaveDiversity.DISCOVER to "Незнакомое",
            WaveDiversity.POPULAR to "Популярное",
        ) { diversity = it }
        val selectMood = waveChoices(
            "Настроение", saved.mood,
            WaveMood.ANY to "Любое",
            WaveMood.ACTIVE to "Бодрое",
            WaveMood.FUN to "Весёлое",
            WaveMood.CALM to "Спокойное",
            WaveMood.SAD to "Грустное",
        ) { mood = it }
        val selectLanguage = waveChoices(
            "Язык", saved.language,
            WaveLanguage.ANY to "Любой",
            WaveLanguage.RUSSIAN to "Русский",
            WaveLanguage.FOREIGN to "Иностранный",
            WaveLanguage.NO_WORDS to "Без слов",
        ) { language = it }
        val previousStart = waveStart
        load {
            previousStart?.join()
            val remote = attempt { catalog.waveTuning() }
            if (remote == null) {
                message("Не удалось загрузить сохранённые настройки")
            } else {
                saved = remote
                if (diversity == null) selectDiversity(saved.diversity)
                if (mood == null) selectMood(saved.mood)
                if (language == null) selectLanguage(saved.language)
            }
        }
    }

    private fun <T> waveChoices(
        title: String, selected: T, vararg values: Pair<T, String>, choose: (T) -> Unit
    ): (T) -> Unit {
        body.addView(sectionTitle(title))
        val group = HiFiWrapLayout(this, gap = dp(6))
        body.addView(group, margins(bottom = 4))
        val buttons = mutableMapOf<T, Button>()
        var current = selected
        fun style(button: Button, selected: Boolean) {
            button.isSelected = selected
            button.setTextColor(if (selected) HiFi.Accent else HiFi.Primary)
            button.background = HiFi.control(if (selected) HiFi.Selected else HiFi.Surface, dp(12).toFloat())
        }

        fun select(value: T) {
            style(buttons.getValue(current), false)
            current = value
            style(buttons.getValue(current), true)
        }
        for ((value, label) in values) {
            val choice = button(label) {
                select(value)
                choose(value)
            }.apply {
                textSize = 13 * scale()
                minHeight = dp(48)
                minimumHeight = dp(48)
            }
            buttons[value] = choice
            style(choice, value == selected)
            group.addView(choice)
        }
        return ::select
    }

    private fun settings() {
        val account = active ?: return
        currentPage = ::settings
        frame("Настройки", Section.SETTINGS)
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
        check(playback, "Пропускать треки с отметкой об ИИ", "skip_ai", false)
        check(playback, "Предпочитать FLAC и MP3 320", "lossless", false)
        val downloads = settingsGroup("Загрузки")
        val library = app.library(account)
        val freeSpace = messageView("Свободное место на устройстве…").also(downloads::addView)
        page = scope.launch {
            library.downloadChanges.collect {
                val bytes = withContext(Dispatchers.IO) { app.filesDir.usableSpace }
                freeSpace.text = "На устройстве свободно ${Formatter.formatFileSize(this@LegacyActivity, bytes)}"
            }
        }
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
        row("Очистить кэш", "Кэш Моей волны и плеера", into = downloads) {
            confirm("Удалить офлайн-кэш Моей волны и временные файлы плеера?", "Очистить") {
                task { library.clearCache(); settings() }
            }
        }
        row("Удалить скачанные треки", "Ручные и автоматические загрузки", into = downloads) {
            confirm("Удалить все скачанные треки этого аккаунта?", "Удалить") {
                task {
                    app.downloads.clear(account)
                    toast("Скачанные треки удалены")
                }
            }
        }
        val interfaceOptions = settingsGroup("Интерфейс")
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

    private fun volumeSettings() {
        currentPage = ::volumeSettings
        frame("Громкость", Section.VOLUME, scroll = false)
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val group = vertical().apply {
            background = HiFi.shape(HiFi.Surface, dp(18).toFloat(), HiFi.Line)
            setPadding(dp(7), dp(6), dp(7), dp(6))
        }
        body.addView(group, LinearLayout.LayoutParams(-1, 0, 1f))
        val source = text("", 17)
        val level = text("", 24).apply { setTypeface(null, Typeface.BOLD) }
        group.addView(horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(6), dp(7), 0)
            addView(source, LinearLayout.LayoutParams(0, -2, 1f))
            addView(level)
        })
        val slider = styledSeekBar(
            SeekBar(ContextThemeWrapper(this, R.style.Theme_Yml_VolumeSlider)),
            thumbSize = 28
        ).apply {
            rotation = -90f
            setPadding(dp(16), 0, dp(16), 0)
        }
        val sliderFrame = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // The native SeekBar is rotated, so its horizontal axis spans the panel height.
                slider.layoutParams.width = MeasureSpec.getSize(heightMeasureSpec)
                slider.layoutParams.height = MeasureSpec.getSize(widthMeasureSpec)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            addView(slider, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        }
        group.addView(sliderFrame, LinearLayout.LayoutParams(dp(84), 0, 1f).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        val system = CheckBox(this).apply {
            text = "Управлять громкостью Android"
            textSize = 15 * scale()
            setTextColor(HiFi.Primary)
            minHeight = dp(48)
            isChecked = app.settings.getBoolean("volume_control_system", false)
        }
        group.addView(system)

        var dragging = false
        var systemMin = 0
        var systemMax = 0
        val systemFixed = Build.VERSION.SDK_INT >= 21 && audio.isVolumeFixed

        fun showLevel(progress: Int) {
            val label = if (slider.isEnabled) "${(progress * 100 + slider.max / 2) / slider.max}%" else "Недоступно"
            if (level.text != label) level.text = label
        }

        fun readLevel() {
            slider.progress = if (system.isChecked) audio.getStreamVolume(stream) - systemMin else player.volumePercent
            showLevel(slider.progress)
        }

        fun updateMode() {
            page?.cancel()
            page = null
            val useSystem = system.isChecked
            if (useSystem) {
                systemMin = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
                systemMax = audio.getStreamMaxVolume(stream)
            }
            source.text = if (useSystem) "Система" else "Плеер"
            slider.contentDescription = if (useSystem) "Громкость мультимедиа Android" else "Громкость плеера"
            slider.max = if (useSystem) (systemMax - systemMin).coerceAtLeast(1) else 100
            slider.isEnabled = !useSystem || (!systemFixed && systemMax > systemMin)
            readLevel()
            if (useSystem && slider.isEnabled) {
                page = scope.launch {
                    while (true) {
                        delay(350)
                        if (!dragging && slider.windowVisibility == View.VISIBLE) readLevel()
                    }
                }
            }
        }

        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: SeekBar) { dragging = false }

            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (!user || !bar.isEnabled) return
                if (system.isChecked) {
                    try {
                        audio.setStreamVolume(stream, systemMin + value, 0)
                    } catch (_: SecurityException) {
                        readLevel()
                        toast("Android заблокировал изменение громкости")
                        return
                    }
                } else {
                    player.setPlayerVolume(value)
                }
                showLevel(value)
            }
        })
        system.setOnCheckedChangeListener { _, checked ->
            app.settings.edit().putBoolean("volume_control_system", checked).apply()
            updateMode()
        }
        updateMode()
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
                addState(
                    intArrayOf(android.R.attr.state_checked),
                    HiFi.shape(HiFi.AccentFill, dp(12).toFloat()).apply { setSize(dp(38), dp(21)) })
                addState(
                    intArrayOf(),
                    HiFi.shape(HiFi.Raised, dp(12).toFloat()).apply { setSize(dp(38), dp(21)) })
            }
            thumbDrawable = HiFi.shape(HiFi.Primary, dp(10).toFloat(), HiFi.Line).apply { setSize(dp(19), dp(19)) }
            isChecked = app.settings.getBoolean(key, default)
            setOnCheckedChangeListener { _, value -> app.settings.edit().putBoolean(key, value).apply() }
        })
    }

    private fun cancelPageLoads() {
        saveListPosition?.invoke()
        saveListPosition = null
        page?.cancel()
        page = null
        pageCoverJobs.toList().forEach(Job::cancel)
        pageCoverJobs.clear()
    }

    private fun frame(
        title: String?, tab: Section? = null, scroll: Boolean = true,
        headerAction: View? = null, headerStatus: View? = null
    ): TextView? {
        pageId++
        cancelPageLoads()
        stopVoiceSearch()
        searchField = null
        voiceStatus = null
        lyricsJob?.cancel()
        currentLyrics = null
        syncedLyrics = null
        syncedLines = emptyList()
        highlightedLine = -1
        lyricTrackId = null
        downloadStatus = null

        if (tab != null) section = tab
        if (::content.isInitialized) content.removeAllViews()
        web?.destroy()
        web = null
        if (renderedScale != scale()) buildShell()
        navigation.visibility = if (active == null) View.GONE else View.VISIBLE
        navigationItems.forEach { (target, item) -> item.isSelected = target == section }

        val header = horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(54)
            setPadding(dp(12), 0, dp(12), 0)
        }
        if (history.isNotEmpty()) header.addView(
            iconButton(HiFiGlyph.BACK, "Назад", ::onBackPressed),
            square(38).apply { rightMargin = dp(8) }
        )
        val heading = title?.let {
            text(it, 24).apply {
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                header.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        if (headerStatus != null) {
            header.addView(headerStatus, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        }
        if (headerAction != null) {
            val params = if (title == null) LinearLayout.LayoutParams(0, -2, 1f)
            else square(46).apply { leftMargin = dp(8) }
            header.addView(headerAction, params)
        }
        if (header.childCount > 0) content.addView(header)
        body = vertical().apply { setPadding(dp(12), dp(4), dp(12), dp(10)) }
        val viewport =
            if (scroll) (layoutInflater.inflate(R.layout.legacy_content_scroll, content, false) as ScrollView).apply {
                verticalScrollbarPosition = View.SCROLLBAR_POSITION_RIGHT
                addView(body)
            } else body
        content.addView(viewport, LinearLayout.LayoutParams(-1, 0, 1f))
        return heading
    }

    private fun buildShell() {
        renderedScale = scale()
        root = horizontal().apply {
            background = HiFi.backdrop()
            isBaselineAligned = false
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        navigationItems = Section.entries.associateWith(::navigationItem)
        val navigationPadding = dp(4)
        val unconstrained = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val widestNavigationItem = navigationItems.values.maxOf { item ->
            item.measure(unconstrained, unconstrained)
            item.measuredWidth
        }
        val navigationWidth = maxOf(dp(79), widestNavigationItem + navigationPadding * 2)
        val footer = listOf(Section.SETTINGS, Section.VOLUME)
        val destinations = vertical().apply {
            setPadding(0, dp(4), 0, 0)
            for (target in Section.entries - footer.toSet()) {
                addView(navigationItems.getValue(target), LinearLayout.LayoutParams(-1, -2))
            }
        }
        navigation = vertical().apply {
            background = HiFi.shape(HiFi.Surface, 0f)
            setPadding(navigationPadding, 0, navigationPadding, dp(4))
            addView(ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                addView(destinations)
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            for (target in footer) {
                addView(navigationItems.getValue(target), LinearLayout.LayoutParams(-1, -2))
            }
        }
        content = vertical().apply { isFocusableInTouchMode = true }
        val left = horizontal().apply {
            isBaselineAligned = false
            setBackgroundColor(HiFi.Ground)
            addView(navigation, LinearLayout.LayoutParams(navigationWidth, -1))
            addView(content, LinearLayout.LayoutParams(0, -1, 1f))
        }
        root.addView(left, LinearLayout.LayoutParams(0, -1, 1f))
        root.addView(playbackPanel(), LinearLayout.LayoutParams(0, -1, 1f))
        if (Build.VERSION.SDK_INT >= 20) {
            root.setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom
                )
                insets
            }
        }
        setContentView(root)
        content.requestFocus()
        if (Build.VERSION.SDK_INT >= 20) root.requestApplyInsets()
        showPlayback(player.state.value)
    }

    private fun navigationItem(target: Section) = vertical().apply {
        val selected = intArrayOf(android.R.attr.state_selected)
        val radius = dp(13).toFloat()
        gravity = Gravity.CENTER
        minimumHeight = dp(45)
        setPadding(dp(4), 0, dp(4), 0)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), HiFi.shape(HiFi.Raised, radius))
            addState(intArrayOf(android.R.attr.state_focused), HiFi.shape(HiFi.Selected, radius, HiFi.Accent))
            addState(selected, HiFi.shape(HiFi.Selected, radius))
            addState(intArrayOf(), HiFi.shape(Color.TRANSPARENT, radius))
        }
        contentDescription = target.label
        isFocusable = true
        setOnClickListener {
            when (target) {
                Section.WAVE -> top(::home)
                Section.LYRICS -> top(::lyricsPage)
                Section.DOWNLOADS -> top(::downloads)
                Section.PLAYLISTS -> top(::playlists)
                Section.LIKED -> top(::liked)
                Section.SEARCH -> top { search() }
                Section.SETTINGS -> top(::settings)
                Section.VOLUME -> top(::volumeSettings)
            }
        }
        addView(ImageView(context).apply {
            isDuplicateParentStateEnabled = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(StateListDrawable().apply {
                addState(selected, hifiIcon(target.glyph, HiFi.Accent))
                addState(intArrayOf(), hifiIcon(target.glyph, HiFi.Secondary))
            })
        }, square(18))
        addView(text(target.label, 11).apply {
            isDuplicateParentStateEnabled = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setTextColor(ColorStateList(arrayOf(selected, intArrayOf()), intArrayOf(HiFi.Accent, HiFi.Secondary)))
            gravity = Gravity.CENTER
            maxLines = 1
        }, margins(top = 3))
    }

    private fun load(container: LinearLayout = body, block: suspend () -> Unit) {
        val loading = text("Загрузка…", 16)
        val token = pageId
        container.addView(loading)
        page = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (pageId == token) container.addView(messageView(failure.message ?: "Не удалось загрузить данные"))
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

    private fun confirm(title: String, positiveLabel: String = "OK", action: () -> Unit) {
        AlertDialog.Builder(this).setMessage(title).setNegativeButton("Отмена", null)
            .setPositiveButton(positiveLabel) { _, _ -> action() }.show()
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
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, content), "Поделиться журналом"
                        )
                    )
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
                        AlertDialog.Builder(this@LegacyActivity).setTitle("Отчёт").setMessage(detail)
                            .setPositiveButton("Закрыть", null).show()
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
    private fun square(size: Int) = LinearLayout.LayoutParams(dp(size), dp(size))
    private fun margins(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }

    private fun vertical() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontal() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun text(label: String, size: Int, tone: Int = HiFi.Primary) = TextView(this).apply {
        text = label
        textSize = size * scale()
        setTextColor(tone)
        includeFontPadding = false
    }

    private fun trackTitle(size: Int) = text("", size).apply {
        setTypeface(null, Typeface.BOLD)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun trackSubtitle() = text("", 14, HiFi.Secondary).apply {
        setPadding(0, dp(5), 0, 0)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun sectionTitle(label: String) = text(label.uppercase(Locale.getDefault()), 12, HiFi.Secondary).apply {
        setTypeface(null, Typeface.BOLD)
        if (Build.VERSION.SDK_INT >= 21) letterSpacing = .07f
        setPadding(dp(3), dp(12), dp(3), dp(8))
    }

    private fun button(label: String, action: () -> Unit) = button(label, HiFi.Surface, action)

    private fun playButton(label: String, action: () -> Unit) =
        button(label, HiFi.AccentFill, action).withIcon(HiFiGlyph.PLAY)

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
        glyph: HiFiGlyph,
        description: String,
        action: (() -> Unit)? = null,
        tone: Int = HiFi.Surface,
        tint: Int = HiFi.Primary
    ) = ImageView(this).apply {
        contentDescription = description
        setImageDrawable(hifiIcon(glyph, tint))
        setPadding(dp(11), dp(11), dp(11), dp(11))
        background = HiFi.control(tone, dp(24).toFloat())
        isFocusable = true
        if (action != null) setOnClickListener { action() }
    }

    private fun largeButton(label: String, action: () -> Unit) = largeButton(label, HiFi.Surface, action)

    private fun largeButton(label: String, tone: Int, action: () -> Unit) {
        body.addView(button(label, tone, action), margins(top = 5, bottom = 5))
    }

    private fun message(label: String) {
        body.addView(messageView(label))
    }

    private fun messageView(label: String) = text(label, 15, HiFi.Secondary).apply {
        setPadding(dp(6), dp(10), dp(6), dp(10))
    }

    private fun row(
        title: String, subtitle: String? = null, glyph: HiFiGlyph? = null, into: LinearLayout = body,
        action: () -> Unit
    ) {
        into.addView(makeRow(title, subtitle, action, glyph, arrow = true), margins(top = 2, bottom = 2))
    }

    private fun makeRow(
        title: String, subtitle: String?, action: (() -> Unit)?, glyph: HiFiGlyph? = null, artwork: View? = null,
        arrow: Boolean = false
    ): LinearLayout = RowView(glyph, artwork, arrow).apply { bind(title, subtitle, action) }

    private inner class RowView(glyph: HiFiGlyph? = null, artwork: View? = null, arrow: Boolean = false) :
        LinearLayout(this@LegacyActivity) {

        private val name = trackTitle(16)
        private val description = trackSubtitle()

        init {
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
            val names = vertical().apply {
                addView(name)
                addView(description)
            }
            addView(names, LayoutParams(0, -2, 1f))
            if (arrow) addView(ImageView(this@LegacyActivity).apply {
                setImageDrawable(hifiIcon(HiFiGlyph.FORWARD, HiFi.Secondary))
            }, square(18))
        }

        fun bind(title: String, subtitle: String?, action: (() -> Unit)?) {
            name.updateText(title)
            description.visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE
            description.text = subtitle
            isFocusable = action != null
            if (action != null) setOnClickListener { action() }
        }
    }

    private companion object {

        const val AUTH_URL =
            "https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d"
        const val VOICE_REQUEST = 14
        const val SEARCH_DEBOUNCE_MS = 500L
        const val LIST_PREFETCH_ROWS = 4
    }
}
