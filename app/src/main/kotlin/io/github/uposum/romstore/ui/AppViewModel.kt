package io.github.uposum.romstore.ui

import io.github.uposum.romstore.core.model.str

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.uposum.romstore.RomStoreApp
import io.github.uposum.romstore.core.model.LibraryGame
import io.github.uposum.romstore.core.model.MergedRom
import io.github.uposum.romstore.core.model.matchTitle
import io.github.uposum.romstore.core.store.DownloadOption
import io.github.uposum.romstore.core.store.Regions
import io.github.uposum.romstore.core.store.ShelfItem
import io.github.uposum.romstore.core.store.SourceInfo
import io.github.uposum.romstore.core.store.StartResult
import io.github.uposum.romstore.core.store.StoreSettings
import io.github.uposum.romstore.storage.SafLibrary
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Tab(val label: String) { Store("Store"), Library("Library"), Downloads("Downloads"), Settings("Settings") }

/** What the Store tab shows when it is not the home screen. */
data class Results(
    val query: String = "",
    /** A console page (browse), or the console filter of a search. */
    val system: String? = null,
    val browse: Boolean = false,
    val loading: Boolean = true,
    val loadingMore: Boolean = false,
    val all: List<MergedRom> = emptyList(),
    val page: Int = 1,
    val hasMore: Boolean = false,
    val errors: Map<String, String> = emptyMap(),
    val region: String = "all",
    val source: String = "all",
    val sort: String = "relevance",
    val systems: List<String> = emptyList(),
) {
    /** The results after the region and source filters. */
    val shown: List<MergedRom>
        get() = all.filter { Regions.includes(it, region) && (source == "all" || source in it.sources) }
}

/** The full-screen game page. */
data class GamePage(
    val rom: MergedRom,
    /** The list it was opened from, for previous/next (L1/R1). */
    val list: List<MergedRom> = listOf(rom),
    val index: Int = 0,
    val loading: Boolean = true,
    val options: List<DownloadOption> = emptyList(),
    val error: String? = null,
    /** Updates and DLC the sources publish as posts of their own. */
    val addons: List<DownloadOption> = emptyList(),
    val addonsLoading: Boolean = false,
) {
    /** The game itself (or a bundle with it): what the Download button offers. */
    val main: List<DownloadOption> get() = options.filterNot { it.content.isAddon }

    /** Every update and DLC: the game's own add-on files and those found separately. */
    val allAddons: List<DownloadOption>
        get() = (options.filter { it.content.isAddon } + addons).distinctBy { it.entry.key + "|" + it.file.id }
            // Updates first, newest on top; then DLC. Files the app can fetch before browser-only ones.
            .sortedWith(
                compareBy<DownloadOption> { it.content.kind.ordinal }
                    .thenByDescending { versionSortKey(it.content.version) }
                    .thenBy { if (io.github.uposum.romstore.core.net.FileHosts.needsBrowser(it.file.url)) 1 else 0 },
            )
            // One row per version and source: the same file on other hosts is the same thing.
            .distinctBy { listOf(it.entry.key, it.content.kind, it.content.version ?: it.file.filename, it.file.region).joinToString("|") }
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val appRef = app as RomStoreApp
    val store = appRef.store
    private val library: SafLibrary = appRef.library

    val settings: StateFlow<StoreSettings> = store.settings.state
    val shelves = store.shelves.state
    val downloads = store.downloads.state
    val speedTest = store.speedTest.status

    private val _tab = MutableStateFlow(Tab.Store)
    val tab = _tab.asStateFlow()

    private val _results = MutableStateFlow<Results?>(null)
    val results = _results.asStateFlow()

    private val _game = MutableStateFlow<GamePage?>(null)
    val game = _game.asStateFlow()

    private val _consoles = MutableStateFlow<List<String>>(emptyList())
    val consoles = _consoles.asStateFlow()

    private val _installed = MutableStateFlow<List<LibraryGame>>(emptyList())
    val installed = _installed.asStateFlow()
    private val _libraryLoading = MutableStateFlow(false)
    val libraryLoading = _libraryLoading.asStateFlow()

    private val _libraryGame = MutableStateFlow<LibraryGame?>(null)
    val libraryGame = _libraryGame.asStateFlow()

    private val _sources = MutableStateFlow<List<SourceInfo>>(emptyList())
    val sources = _sources.asStateFlow()

    /** The cover that has focus in the results (named in the bar at the bottom). */
    val focused = MutableStateFlow<MergedRom?>(null)

    /** The query typed in the search field (also when it was not run yet). */
    private val _query = MutableStateFlow("")
    val query = _query.asStateFlow()

    /** Ask the shell to put the cursor in the search field. */
    val focusSearch = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The in-app browser, when a link needs one. */
    private val _browser = MutableStateFlow<BrowserRequest?>(null)
    val browser = _browser.asStateFlow()

    /** Links to open in the device's browser (file hosts that only serve a real browser). */
    val external = MutableSharedFlow<String>(extraBufferCapacity = 2)

    /** One-line messages for the snackbar. */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Download job ids started from a game page, by game. */
    private val _jobsByGame = MutableStateFlow<Map<String, String>>(emptyMap())
    val jobsByGame = _jobsByGame.asStateFlow()

    private var searchJob: Job? = null
    private var moreJob: Job? = null
    private var gameJob: Job? = null
    private var libraryJob: Job? = null

    /** Bumped for every new result list / game page: late answers for an older one are dropped. */
    private var resultsGen = 0
    private var gameGen = 0

    init {
        refreshConsoles()
        refreshSources()
        refreshLibrary()
    }

    fun gameKey(rom: MergedRom) = "${rom.system}|${matchTitle(rom.title)}"

    // ------------------------------------------------------------------ tabs

    fun setTab(tab: Tab) {
        _tab.value = tab
        when (tab) {
            Tab.Library -> refreshLibrary()
            Tab.Settings -> refreshSources()
            else -> {}
        }
    }

    /** The Downloads tab, with nothing over it (the notification opens it). */
    fun showDownloads() {
        closeBrowser()
        closeGame()
        _libraryGame.value = null
        setTab(Tab.Downloads)
    }

    fun stepTab(delta: Int) {
        val all = Tab.entries
        setTab(all[(all.indexOf(_tab.value) + delta + all.size) % all.size])
    }

    // ---------------------------------------------------------------- search

    fun setQuery(text: String) { _query.value = text }

    fun search(text: String = _query.value, system: String? = _results.value?.system?.takeIf { !(_results.value?.browse ?: false) }) {
        val q = text.trim()
        _query.value = q
        if (q.isEmpty()) { goHome(); return }
        val previous = _results.value
        _results.value = Results(
            query = q, system = system, loading = true,
            region = previous?.region ?: "all", source = previous?.source ?: "all", sort = previous?.sort ?: "relevance",
        )
        _tab.value = Tab.Store
        newResults()
        searchJob = viewModelScope.launch {
            val sort = _results.value?.sort ?: "relevance"
            val result = runCatching { store.search(q, system = system, sort = sort) }
            result.onSuccess { r ->
                _results.update { it?.copy(loading = false, all = r.results, page = r.page, hasMore = r.hasMore, errors = r.errors, systems = r.systems) }
            }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) return@launch
                android.util.Log.e("RomStore", "search failed", e)
                _results.update { it?.copy(loading = false, errors = mapOf("store" to (e.message ?: "Search failed"))) }
            }
            result.getOrNull()?.let { laterCovers(it.results) }
        }
    }

    /** A new result list (or none): what is still loading for the old one is stopped. */
    private fun newResults() {
        resultsGen++
        searchJob?.cancel()
        moreJob?.cancel()
    }

    fun loadMore() {
        val current = _results.value ?: return
        if (current.browse || !current.hasMore || current.loadingMore || current.loading) return
        _results.value = current.copy(loadingMore = true)
        val gen = resultsGen
        moreJob?.cancel()
        moreJob = viewModelScope.launch {
            val r = try {
                store.search(current.query, system = current.system, sort = current.sort, page = current.page + 1)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                null
            }
            _results.update { now ->
                if (now == null || gen != resultsGen) return@update now
                if (r == null) now.copy(loadingMore = false, hasMore = false)
                else {
                    val known = now.all.map { gameKey(it) }.toSet()
                    now.copy(loadingMore = false, all = now.all + r.results.filter { gameKey(it) !in known }, page = r.page, hasMore = r.hasMore)
                }
            }
        }
    }

    fun browse(system: String) {
        _query.value = ""
        _tab.value = Tab.Store
        _results.value = Results(system = system, browse = true, loading = true)
        newResults()
        searchJob = viewModelScope.launch {
            val r = runCatching { store.browse(system) }
            r.onSuccess { res -> _results.update { it?.copy(loading = false, all = res.results, errors = res.errors) } }
                .onFailure { e -> if (e !is kotlinx.coroutines.CancellationException) _results.update { it?.copy(loading = false, errors = mapOf("store" to (e.message ?: "Failed"))) } }
            r.getOrNull()?.let { laterCovers(it.results) }
        }
    }

    /** Covers still being looked up when the page came: shown as they arrive. */
    private suspend fun laterCovers(roms: List<io.github.uposum.romstore.core.model.MergedRom>) {
        if (roms.none { it.cover == null || it.entries.any { e -> e.extra.str("siteCover") == e.cover && e.cover != null } }) return
        for (wait in listOf(4_000L, 10_000L)) {
            kotlinx.coroutines.delay(wait)
            if (runCatching { store.refreshCovers(roms) }.getOrDefault(false)) {
                _results.update { now -> now?.copy(all = now.all.map { it.copy() }) }
            }
        }
    }

    /** Ask paused sources again and load the same page again. */
    fun retrySources() {
        store.wakeAll()
        val r = _results.value ?: return
        if (r.browse && r.system != null) browse(r.system) else search(r.query, r.system)
    }

    fun goHome() {
        newResults()
        _results.value = null
        _query.value = ""
        refreshConsoles()
    }

    fun setConsoleFilter(system: String?) {
        val r = _results.value ?: return
        if (r.browse) { if (system != null) browse(system) else goHome(); return }
        search(r.query, system)
    }

    fun setRegion(region: String) = _results.update { it?.copy(region = region) }
    fun setSource(source: String) = _results.update { it?.copy(source = source) }

    fun setSort(sort: String) {
        val r = _results.value ?: return
        _results.value = r.copy(sort = sort, all = io.github.uposum.romstore.core.model.Dedupe.sort(r.all, sort).let { if (sort == "relevance") r.all else it })
        if (!r.browse && sort == "relevance") search(r.query, r.system)
    }

    fun refreshConsoles() {
        viewModelScope.launch { _consoles.value = runCatching { store.consoles() }.getOrDefault(emptyList()) }
    }

    // ------------------------------------------------------------- game page

    fun openGame(rom: MergedRom, list: List<MergedRom> = listOf(rom)) {
        val index = list.indexOfFirst { it.id == rom.id }.coerceAtLeast(0)
        showGame(GamePage(rom, list.ifEmpty { listOf(rom) }, index))
    }

    private fun showGame(page: GamePage) {
        _game.value = page
        val rom = page.rom
        store.shelves.addRecent(rom.title, rom.system, rom.cover)
        gameJob?.cancel()
        // Ids repeat (the same game opened again): a page is told apart by its generation.
        val gen = ++gameGen
        if (rom.id.startsWith("stub:")) return
        gameJob = viewModelScope.launch {
            val detailed = runCatching { store.details(rom) }
            // A closed or replaced page is not an error to show on the next one.
            detailed.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            _game.update { now ->
                if (now == null || gen != gameGen) return@update now
                detailed.fold(
                    onSuccess = { d ->
                        val options = store.downloadOptions(d)
                        val lookForAddons = d.system in io.github.uposum.romstore.core.model.Content.ADDON_SYSTEMS
                        now.copy(
                            rom = d, loading = false, options = options, addonsLoading = lookForAddons,
                            error = if (options.isEmpty()) d.entries.firstNotNullOfOrNull { it.error } ?: "No download link found" else null,
                        )
                    },
                    onFailure = { e -> now.copy(loading = false, error = e.message ?: "Could not load the game") },
                )
            }
            val loaded = _game.value
            if (loaded != null && gen == gameGen && loaded.addonsLoading) loadAddons(loaded.rom, gen)
            // Sources whose link did not load (a slow or busy site): asked once more, and added when they answer.
            val first = detailed.getOrNull() ?: return@launch
            if (first.entries.none { it.files.isEmpty() && it.error != null }) return@launch
            kotlinx.coroutines.delay(3_000)
            val retried = runCatching { store.details(first) }
            retried.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            val again = retried.getOrNull() ?: return@launch
            if (again.entries.count { it.files.isNotEmpty() } <= first.entries.count { it.files.isNotEmpty() }) return@launch
            _game.update { now ->
                if (now == null || gen != gameGen) return@update now
                val options = store.downloadOptions(again)
                now.copy(rom = again, options = options, error = if (options.isEmpty()) now.error else null)
            }
        }
    }

    /** Updates and DLC published as their own posts, looked up after the page has opened. */
    private fun loadAddons(rom: MergedRom, gen: Int) {
        viewModelScope.launch {
            val found = runCatching { store.findAddons(rom) }.getOrDefault(emptyList())
            _game.update { now -> if (now != null && gen == gameGen) now.copy(addons = found, addonsLoading = false) else now }
        }
    }

    /** The game (when not in the library yet), its newest update and every DLC. */
    fun downloadAll() {
        val page = _game.value ?: return
        val picks = mutableListOf<DownloadOption>()
        if (!page.rom.installed) page.main.firstOrNull()?.let { picks += it }
        val addons = page.allAddons.filter { it.otherGame == null }
        addons.filter { it.content.kind == io.github.uposum.romstore.core.model.ContentKind.UPDATE }
            .maxWithOrNull(compareBy { versionKey(it.content.version) })?.let { picks += it }
        picks += addons.filter { it.content.kind == io.github.uposum.romstore.core.model.ContentKind.DLC }
        if (picks.isEmpty()) { messages.tryEmit("Nothing to download"); return }
        picks.forEach { download(it) }
    }

    private fun versionKey(version: String?): String = versionSortKey(version)

    fun stepGame(delta: Int) {
        val page = _game.value ?: return
        if (page.list.size < 2) return
        val next = (page.index + delta + page.list.size) % page.list.size
        showGame(GamePage(page.list[next], page.list, next))
    }

    fun closeGame() {
        gameJob?.cancel()
        gameGen++
        _game.value = null
    }

    /** A shelf tile opens at once from what the shelf knows; the links are looked up meanwhile. */
    fun openShelfItem(item: ShelfItem) {
        val stub = MergedRom(id = "stub:${item.key}", title = item.title, system = item.system, media = io.github.uposum.romstore.core.model.GameMedia(cover = item.cover))
        _game.value = GamePage(stub)
        store.shelves.addRecent(item.title, item.system, item.cover)
        gameJob?.cancel()
        val gen = ++gameGen
        gameJob = viewModelScope.launch {
            val search = runCatching { store.search(item.title, system = item.system) }
            search.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            val found = search.getOrNull()
            val key = matchTitle(item.title)
            val rom = found?.results?.firstOrNull { matchTitle(it.title) == key && it.system == item.system }
                ?: found?.results?.firstOrNull { matchTitle(it.title) == key }
            if (rom == null) {
                _game.update { if (it != null && gen == gameGen) it.copy(loading = false, error = "Not found on your sources right now.") else it }
                return@launch
            }
            if (_game.value != null && gen == gameGen) showGame(GamePage(rom))
        }
    }

    fun download(option: DownloadOption) {
        val page = _game.value ?: return
        viewModelScope.launch {
            when (val r = store.startDownload(page.rom, option.entry, option.file)) {
                is StartResult.Started -> {
                    _jobsByGame.update { it + (gameKey(page.rom) to r.job.id) }
                    messages.tryEmit("Downloading ${r.job.title}")
                }
                is StartResult.Failed -> {
                    val pageUrl = r.pageUrl
                    val hosts = io.github.uposum.romstore.core.net.FileHosts
                    if (pageUrl != null && hosts.inAppBrowser(pageUrl)) {
                        // A host with a quick check on its own page (share.zip): the visitor goes through it
                        // here, and the file it then hands out is saved to the ROM folder like any other.
                        messages.tryEmit("${hosts.label(pageUrl)} asks for a quick check: tap its Download, the file is saved here.")
                        _browser.value = BrowserRequest(option.entry.title, option.entry.system, option.entry.source, page.rom.cover ?: option.entry.cover, pageUrl, gameKey = gameKey(page.rom), fileLabel = option.file.label)
                    } else if (pageUrl != null && hosts.needsBrowser(pageUrl)) {
                        // A file host behind a check: the device's browser gets it (into Downloads).
                        messages.tryEmit("${hosts.label(pageUrl)} only serves a browser: opening it there.")
                        external.tryEmit(pageUrl)
                    } else if (pageUrl != null) {
                        // The site wants a browser: open its page here, the download is taken over from it.
                        messages.tryEmit("${option.sourceLabel} needs its page opened: finish it there, the download starts here.")
                        _browser.value = BrowserRequest(option.entry.title, option.entry.system, option.entry.source, page.rom.cover ?: option.entry.cover, pageUrl, gameKey = gameKey(page.rom), fileLabel = option.file.label)
                    } else {
                        messages.tryEmit(r.error)
                    }
                }
            }
        }
    }

    /** Get a failed download through the site's page in the in-app browser. */
    fun openBrowser(job: io.github.uposum.romstore.core.store.DownloadJob) {
        // A check on the file server itself: open the file link, so the check is all
        // there is to go through. Anything else: the site's page for the file.
        val fileServerCheck = job.error?.contains("browser check", ignoreCase = true) == true
        val page = (if (fileServerCheck) job.url else null) ?: job.pageUrl ?: return
        val game = _jobsByGame.value.entries.firstOrNull { it.value == job.id }?.key
        _browser.value = BrowserRequest(job.title, job.system, job.source, job.cover, page, replacesJob = job.id, gameKey = game)
    }

    /** Get one file through the site's page: its download page on the site, else the game's page. */
    fun openBrowser(option: DownloadOption) {
        val hosts = io.github.uposum.romstore.core.net.FileHosts
        val inApp = hosts.inAppBrowser(option.file.url)
        if (hosts.needsBrowser(option.file.url) && !inApp) { external.tryEmit(option.file.url); return }
        val entryHost = runCatching { android.net.Uri.parse(option.entry.url).host }.getOrNull()
        val fileHost = runCatching { android.net.Uri.parse(option.file.url).host }.getOrNull()
        // The host's own page for a host the in-app browser goes through (share.zip), else the site's page.
        val page = if (inApp || (fileHost != null && fileHost == entryHost)) option.file.url else option.file.sourceUrl ?: option.entry.url
        if (page.isBlank()) return
        val game = _game.value?.rom
        _browser.value = BrowserRequest(option.entry.title, option.entry.system, option.entry.source, game?.cover ?: option.entry.cover, page, gameKey = game?.let(::gameKey), fileLabel = option.file.label)
    }

    fun closeBrowser() { _browser.value = null }

    /** Browse a site in the in-app browser (for a site that blocks the app but serves a real browser). */
    fun browseSite(site: io.github.uposum.romstore.core.sources.SourceDefs.BrowseSite) {
        _browser.value = BrowserRequest(site.label, site.system, site.id, null, site.homepage, browse = true)
    }

    /** Open a browse site already searching for a game (from its page in the app). */
    fun browseSearch(site: io.github.uposum.romstore.core.sources.SourceDefs.BrowseSite, title: String) {
        val q = java.net.URLEncoder.encode(io.github.uposum.romstore.core.model.Content.baseTitle(title), "UTF-8")
        _browser.value = BrowserRequest(title, site.system, site.id, null, "${site.homepage}/?s=$q", browse = true)
    }

    /** The in-app browser reached a file host the app can finish (DataDock): resolve its name and download it. */
    fun browserResolve(request: BrowserRequest, url: String) {
        viewModelScope.launch {
            val rawName = runCatching { store.hostFileName(url) }.getOrNull()
            val title = io.github.uposum.romstore.core.model.TitleClean.display(
                (rawName ?: request.title).replace(Regex("""(?i)\b(rom|nsp|xci|switch)\b"""), " "),
            ).ifEmpty { request.title.ifEmpty { "Game" } }
            val ext = if (rawName?.contains("xci", ignoreCase = true) == true) ".xci" else ".nsp"
            val filename = io.github.uposum.romstore.core.net.Html.safeFilename(rawName ?: title, "game").let {
                if (Regex("""(?i)\.(nsp|xci|nsz|xcz|zip|rar|7z)$""").containsMatchIn(it)) it else it + ext
            }
            // Keep the site's page (not the file-host link) so a blocked job's "Open site" reopens it.
            when (val r = store.startBrowserDownload(title, request.system, request.source, request.cover, request.pageUrl ?: url, url, filename, 0L, emptyMap(), resolveLate = true)) {
                is StartResult.Started -> {
                    messages.tryEmit("Downloading $title")
                    appRef.startDownloadService()
                    // The download took: close the browser so the same file is not started again by accident.
                    _browser.value = null
                }
                // Kept open on a failure, so the page can be retried or opened in a real browser.
                is StartResult.Failed -> messages.tryEmit(r.error)
            }
        }
    }

    /** The browser started a download: save it like any other, with the browser's cookies. */
    fun browserFile(request: BrowserRequest, file: BrowserFile) {
        // The name in the link's path ("…/Game (USA).zip?e=…&s=…"), else what the browser guessed.
        val fromPath = android.net.Uri.parse(file.url).lastPathSegment?.takeIf { isGameFile(file.url) }
        val name = fromPath ?: android.webkit.URLUtil.guessFileName(file.url, file.contentDisposition, file.mimeType)
        val headers = buildMap {
            put("User-Agent", file.userAgent)
            android.webkit.CookieManager.getInstance().getCookie(file.url)?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
            file.referer?.let { put("Referer", it) }
        }
        viewModelScope.launch {
            val r = store.startBrowserDownload(
                request.title, request.system, request.source, request.cover, request.pageUrl,
                file.url, name, file.contentLength.coerceAtLeast(0), headers, label = request.fileLabel,
            )
            when (r) {
                is StartResult.Started -> {
                    request.replacesJob?.let { store.downloads.remove(it) }
                    // The game the browser was opened for, not whatever page is open now.
                    request.gameKey?.let { key -> _jobsByGame.update { it + (key to r.job.id) } }
                    messages.tryEmit("Downloading $name")
                    appRef.startDownloadService()
                    _browser.value = null
                }
                // Kept open on a failure, so the page can be retried or opened in a real browser.
                is StartResult.Failed -> messages.tryEmit(r.error)
            }
        }
    }

    fun toggleFavorite(title: String, system: String, cover: String?) {
        val now = store.shelves.toggleFavorite(title, system, cover)
        messages.tryEmit(if (now) "Added to favourites" else "Removed from favourites")
    }

    // ---------------------------------------------------------------- library

    fun refreshLibrary() {
        // One scan at a time: an older one finishing late must not overwrite a newer one.
        libraryJob?.cancel()
        libraryJob = viewModelScope.launch {
            _libraryLoading.value = true
            val games = try {
                store.installed()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                emptyList()
            }
            ensureActive()
            _installed.value = games
            _libraryLoading.value = false
            _libraryGame.update { open -> open?.let { g -> _installed.value.firstOrNull { it.id == g.id } ?: g } }
        }
    }

    fun openLibraryGame(game: LibraryGame?) { _libraryGame.value = game }

    fun uninstall(game: LibraryGame) {
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.uninstall(game.id) }
            messages.tryEmit(if (r.ok) "Deleted ${game.name ?: game.title} (${io.github.uposum.romstore.formatBytes(r.freed)})" else (r.error ?: "Could not delete"))
            _libraryGame.value = null
            refreshLibrary()
        }
    }

    fun unpack(game: LibraryGame) {
        messages.tryEmit("Unpacking ${game.name ?: game.title}…")
        viewModelScope.launch {
            val r = store.unpackGame(game.id)
            messages.tryEmit(if (r.ok) "Unpacked ${game.name ?: game.title}" else (r.error ?: "Could not unpack"))
            refreshLibrary()
        }
    }

    /** "Open with…": hand the game's main file to an emulator. */
    fun openWith(game: LibraryGame): Intent? {
        val files = game.files.filterNot { it.folder }
        val main = files.firstOrNull { f -> listOf(".m3u", ".cue", ".gdi").any { f.name.lowercase().endsWith(it) } }
            ?: files.maxByOrNull { it.size } ?: return null
        val uri = Uri.parse(main.uri)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/octet-stream")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return Intent.createChooser(view, "Open ${game.name ?: game.title} with")
    }

    /** Look an installed game up in the store. */
    fun storePage(game: LibraryGame) {
        _libraryGame.value = null
        search(game.name ?: game.title, system = game.system)
    }

    // -------------------------------------------------------------- downloads

    fun cancelDownload(id: String) = store.downloads.cancel(id)
    fun retryDownload(id: String) { store.downloads.retry(id); appRef.startDownloadService() }
    fun removeDownload(id: String) = store.downloads.remove(id)
    fun clearFinished() = store.downloads.clearFinished()

    // --------------------------------------------------------------- settings

    fun updateSettings(change: (StoreSettings) -> StoreSettings) {
        store.settings.update(change)
    }

    fun setLibraryFolder(uri: Uri) {
        updateSettings { it.copy(libraryUri = uri.toString()) }
        store.libraryIndex.clear()
        refreshLibrary()
        messages.tryEmit("ROMs go to ${SafLibrary.describe(uri.toString())}")
    }

    fun setConsoleFolder(system: String, uri: Uri?) {
        updateSettings { s -> s.copy(consoleFolders = if (uri == null) s.consoleFolders - system else s.consoleFolders + (system to uri.toString())) }
        store.libraryIndex.clear()
        refreshLibrary()
    }

    /** Set up every source a pasted list of addresses names; say which addresses have no reader. */
    fun importSources(text: String) {
        val r = io.github.uposum.romstore.core.sources.SourceDefs.parseAddresses(text)
        if (r.matched.isEmpty() && r.unknown.isEmpty()) { messages.tryEmit("No site addresses in that text"); return }
        if (r.matched.isNotEmpty()) {
            updateSettings { s ->
                s.copy(sourceAddresses = s.sourceAddresses + r.matched, enabledSources = (s.enabledSources + r.matched.keys).distinct())
            }
            r.matched.keys.forEach { store.resetHealth(it) }
            store.clearCache()
            refreshSources()
            refreshConsoles()
        }
        messages.tryEmit(
            listOfNotNull(
                r.matched.takeIf { it.isNotEmpty() }?.let { m -> "Set up ${m.size}: " + m.keys.joinToString { io.github.uposum.romstore.core.sources.SourceDefs.label(it) } },
                r.unknown.takeIf { it.isNotEmpty() }?.let { u -> "No reader for " + u.joinToString() },
            ).joinToString(" · "),
        )
    }

    fun setSourceAddress(id: String, address: String) {
        updateSettings { s ->
            val enabled = if (address.isNotBlank() && id !in s.enabledSources) s.enabledSources + id else s.enabledSources
            s.copy(sourceAddresses = s.sourceAddresses + (id to address.trim()), enabledSources = enabled)
        }
        store.resetHealth(id)
        store.clearCache()
        refreshSources()
        refreshConsoles()
    }

    fun setSourceEnabled(id: String, on: Boolean) {
        updateSettings { s -> s.copy(enabledSources = if (on) (s.enabledSources + id).distinct() else s.enabledSources - id) }
        refreshSources()
        refreshConsoles()
    }

    fun refreshSources() { _sources.value = store.describeSources() }

    fun startSpeedTest() {
        if (!store.startSpeedTest()) messages.tryEmit("Set up a source first.")
        viewModelScope.launch {
            kotlinx.coroutines.delay(300)
            store.speedTest.status.first { !it.running }
            refreshSources()
        }
    }

    fun clearCache() {
        val removed = store.clearCache()
        messages.tryEmit("Cleared $removed cached pages")
    }

    fun libraryDescription(): String? = library.description

    fun folderDescription(system: String): String? {
        val s = settings.value
        s.consoleFolders[system]?.let { return SafLibrary.describe(it) }
        val root = SafLibrary.describe(s.libraryUri) ?: return null
        val name = s.folderNames[system]?.takeIf { it.isNotBlank() } ?: io.github.uposum.romstore.core.model.Systems.defaultFolder(system)
        return "$root/$name"
    }
}

/** "4.0.1" → "00004.00001…" so versions sort as numbers; "#23" (the system's number) sorts after dotted ones of the same game. */
internal fun versionSortKey(version: String?): String =
    (if (version?.startsWith("#") == true || version == null) "0:" else "1:") +
        (version ?: "").removePrefix("#").split('.').joinToString(".") { part -> part.filter(Char::isDigit).padStart(5, '0') }
