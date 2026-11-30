package io.github.uposum.romstore.core

import io.github.uposum.romstore.core.art.FakeHttp
import io.github.uposum.romstore.core.model.Content
import io.github.uposum.romstore.core.model.ContentKind
import io.github.uposum.romstore.core.net.FileHosts
import io.github.uposum.romstore.core.net.HttpError
import io.github.uposum.romstore.core.net.Response
import io.github.uposum.romstore.core.sources.NSwitchRomsSource
import io.github.uposum.romstore.core.sources.RomsNsSource
import io.github.uposum.romstore.core.sources.SourceOptions
import io.github.uposum.romstore.core.sources.SwitchsRomSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream

/** ROMsNS, SwitchsROM and DataDock against pages recorded on 30 Nov 2026. */
class SwitchSourcesTest {
    private val pages: Map<String, String> by lazy {
        val stream = javaClass.getResourceAsStream("/fixtures/switch_sources.json.gz")!!
        val obj = Json.parseToJsonElement(GZIPInputStream(stream).bufferedReader().readText()) as JsonObject
        obj.mapValues { it.value.jsonPrimitive.content }
    }

    private val http = FakeHttp { asked ->
        val u = asked.url
        val body = when {
            "romsns.net" in u && "?s=" in u -> pages["romsns:search"]
            "romsns.net" in u && u.endsWith("/page/2/") -> pages["romsns:page2"]
            "romsns.net" in u && "mario-kart-8-deluxe" in u -> pages["romsns:post"]
            "romsns.net" in u -> pages["romsns:home"]
            "switchsrom.com" in u && "?s=" in u -> pages["switchsrom:search"]
            "switchsrom.com" in u && "/roms/?paged=2" in u -> pages["switchsrom:catalogue2"]
            "switchsrom.com" in u && u.endsWith("/roms/") -> pages["switchsrom:catalogue"]
            "switchsrom.com" in u && "/download/" in u -> pages["switchsrom:download" + u.trimEnd('/').substringAfterLast('/')]
            "switchsrom.com" in u && "mario-kart-8-deluxe" in u -> pages["switchsrom:post"]
            "nswitchroms.net" in u && "?s=" in u -> pages["nswitchroms:search"]
            "nswitchroms.net" in u && "/category/switch-roms/page/2/" in u -> pages["nswitchroms:catalogue2"]
            "nswitchroms.net" in u && u.endsWith("/category/switch-roms/") -> pages["nswitchroms:catalogue"]
            "nswitchroms.net" in u && "super-mario-bros-wonder-xci-full-game-update" in u -> pages["nswitchroms:post-sharezip"]
            "nswitchroms.net" in u && "pokemon-legends-za" in u -> pages["nswitchroms:post-direct"]
            "nswitchroms.net" in u && "mario-tennis-aces" in u -> pages["nswitchroms:post-vikingfile"]
            "api.share.zip" in u -> pages["sharezip:" + u.substringAfterLast('/')]
            asked.method == "HEAD" -> ""
            else -> null
        }
        if (body == null) throw HttpError("HTTP 404", 404, u) else FakeHttp.text(u, body)
    }

    private val romsns = RomsNsSource(http, SourceOptions("romsns", "ROMsNS", "https://romsns.net"))
    private val switchsrom = SwitchsRomSource(http, SourceOptions("switchsrom", "SwitchsROM", "https://app.switchsrom.com"))
    private val nswitchroms = NSwitchRomsSource(http, SourceOptions("nswitchroms", "Nswitchroms", "https://nswitchroms.net"))

    @Test fun nswitchromsSearchGivesCleanNames() = runBlocking {
        val titles = nswitchroms.search("mario wonder", 40, 1).map { it.title }
        assertTrue(titles.toString(), "Super Mario Bros. Wonder" in titles)
        assertTrue(titles.toString(), "Mario & Luigi Brothership" in titles)
        assertTrue(titles.toString(), "Super Mario Maker 2" in titles)
        assertFalse(titles.toString(), titles.any { Regex("""(?i)\b(download|nsp|xci|guide|details|specs|full game)\b""").containsMatchIn(it) })
    }

    @Test fun nswitchromsBrowsesItsSwitchCategory() = runBlocking {
        val games = nswitchroms.browse("switch", 20)
        assertEquals(20, games.size)
        assertTrue(games.all { it.system == "switch" && !it.title.startsWith("Download") })
        assertTrue(nswitchroms.browse("snes", 20).isEmpty())
    }

    @Test fun nswitchromsTitlesLoseTheArticleTail() {
        val clean = NSwitchRomsSource::cleanTitle
        assertEquals("Super Mario Bros. Wonder", clean("Download Super Mario Bros. Wonder XCI Full Game + Update for Nintendo"))
        assertEquals("Super Mario Bros. Wonder", clean("Download Super Mario Bros. Wonder Switch NSP XCI Guide – Files"))
        assertEquals("Pokémon Legends Z A", clean("Download Pokémon Legends Z A Switch NSP XCI File Details and Specs"))
        assertEquals("Super Mario Party Jamboree", clean("Download Super Mario Party Jamboree Switch NSP XCI Details & Specs"))
        assertEquals("Red Dead Redemption", clean("Red Dead Redemption NSP Full Game + Update Switch ROM Guide"))
        assertEquals("LEGO Voyagers", clean("Download LEGO Voyagers Switch NSP ROM Guide"))
    }

    @Test fun nswitchromsShareZipFilesAreNamedByTheHostAndTheUpdateIsAnUpdate() = runBlocking {
        val game = nswitchroms.search("mario wonder", 40, 1).first { "full-game-update" in it.url }
        val files = nswitchroms.resolve(game)
        assertEquals(listOf("Super Mario Bros Wonder v1.2.0.nsp", "Super Mario Bros Wonder.7z"), files.map { it.filename })
        assertEquals(listOf(146_680_088L, 7_714_894_661L), files.map { it.size })
        assertTrue(files.all { FileHosts.needsBrowser(it.url) && FileHosts.inAppBrowser(it.url) })
        val update = Content.classifyFile(files[0].filename, files[0].label, game.title)
        assertEquals(ContentKind.UPDATE, update.kind)
        assertEquals("1.2.0", update.version)
        assertEquals(ContentKind.BASE, Content.classifyFile(files[1].filename, files[1].label, game.title).kind)
    }

    @Test fun nswitchromsDirectFilesDownloadInTheApp() = runBlocking {
        val entry = io.github.uposum.romstore.core.model.RomEntry(
            source = "nswitchroms", sourceId = "pokemon-legends-za-nsp-xci-switch", title = "Pokémon Legends Z A", system = "switch",
            url = "https://nswitchroms.net/pokemon-legends-za-nsp-xci-switch/",
        )
        val files = nswitchroms.resolve(entry)
        assertEquals(3, files.size)
        assertTrue(files.all { it.url.startsWith("https://direct-stor.berkasdrive.com/") && FileHosts.inApp(it.url) })
        assertTrue(files.all { Regex("""(?i)\.(nsp|xci)$""").containsMatchIn(it.filename) })
    }

    @Test fun nswitchromsVikingfileOpensTheDeviceBrowser() = runBlocking {
        val entry = io.github.uposum.romstore.core.model.RomEntry(
            source = "nswitchroms", sourceId = "mario-tennis-aces-nsp", title = "Mario Tennis Aces", system = "switch",
            url = "https://nswitchroms.net/mario-tennis-aces-nsp/",
        )
        val files = nswitchroms.resolve(entry)
        assertEquals(2, files.size)
        assertTrue(files.all { FileHosts.needsBrowser(it.url) && !FileHosts.inAppBrowser(it.url) })
        assertEquals(ContentKind.UPDATE, Content.classifyFile(files[1].filename, files[1].label, entry.title).kind)
    }

    @Test fun shareZipIsGoneThroughInTheAppsBrowser() {
        val link = "https://share.zip/file/869ac130-95a3-4fa1-90b4-1c31e8336a2d"
        assertEquals("share.zip", FileHosts.label(link))
        assertTrue(FileHosts.needsBrowser(link))
        assertTrue(FileHosts.inAppBrowser(link))
        assertFalse(FileHosts.resolvesLate(link))
        assertTrue("quick check" in FileHosts.browserMessage(link))
        assertFalse(FileHosts.inAppBrowser("https://vikingfile.com/f/abc"))
    }

    @Test fun romsNsFindsTheGameAndItsDirectFiles() = runBlocking {
        val found = romsns.search("mario kart 8 deluxe", 40, 1)
        val game = found.first { it.title == "Mario Kart 8 Deluxe" }
        assertEquals("switch", game.system)
        val files = romsns.resolve(game)
        assertEquals(3, files.size)
        assertTrue(files.all { it.url.startsWith("https://direct-stor.berkasdrive.com/") })
        val kinds = files.map { Content.classifyFile(it.filename, it.label, game.title).kind }
        assertEquals(listOf(ContentKind.BASE, ContentKind.UPDATE, ContentKind.DLC), kinds)
        assertEquals("Mario Kart 8 Deluxe.nsp", files[0].filename)
        assertFalse(files.any { "ROMSNS" in it.filename.uppercase() })
    }

    @Test fun romsNsBrowsesItsPages() = runBlocking {
        val games = romsns.browse("switch", 40)
        assertTrue(games.size >= 20)
        assertTrue(games.all { it.system == "switch" && !it.title.startsWith("Download") })
    }

    @Test fun switchsRomListsEveryFileWithItsLabel() = runBlocking {
        val game = switchsrom.search("mario kart 8 deluxe", 40, 1).first { it.title == "Mario Kart 8 Deluxe" }
        assertTrue(game.cover!!.endsWith("Mario-Kart-8-Deluxe.webp"))
        val files = switchsrom.resolve(game)
        assertEquals(listOf("Base Game", "v3.0.4", "v3.0.5", "DLC Booster Course Pass"), files.map { it.label })
        val kinds = files.map { Content.classifyFile(it.filename, it.label, game.title) }
        assertEquals(ContentKind.BASE, kinds[0].kind)
        assertEquals(ContentKind.UPDATE, kinds[1].kind)
        assertEquals("3.0.5", kinds[2].version)
        assertEquals(ContentKind.DLC, kinds[3].kind)
        assertTrue((files[0].size ?: 0) > 7_000_000_000)
        // The countdown page holds the DataDock link; that is fetched with a token when the download starts.
        val link = switchsrom.resolveDownload(files[0])
        assertTrue(link.startsWith("https://datadock-host.site/f/"))
        assertTrue(FileHosts.resolvesLate(link))
        assertFalse(FileHosts.needsBrowser(link))
    }

    @Test fun switchsRomCatalogueHasCoversAndCleanNames() = runBlocking {
        val games = switchsrom.browse("switch", 48)
        assertEquals(48, games.size)
        assertTrue(games.all { it.cover != null && it.system == "switch" })
        assertFalse(games.any { it.title.contains("Nintendo Switch", ignoreCase = true) })
    }

    @Test fun dataDockHandsOutItsFileThroughAToken() = runBlocking {
        val info = pages["datadock:info"]!!
        val fake = FakeHttp { asked ->
            when {
                asked.url.endsWith("/api/f/NYMm4Ois") -> FakeHttp.text(asked.url, info)
                asked.url.endsWith("/token") && asked.method == "POST" -> FakeHttp.text(asked.url, """{"token":"T0K"}""")
                "/download?token=T0K" in asked.url -> Response(307, asked.url, mapOf("location" to "https://datadock-dl.datadock.workers.dev/dl/abc"))
                else -> throw HttpError("unexpected ${asked.method} ${asked.url}", 500, asked.url)
            }
        }
        assertEquals("https://datadock-dl.datadock.workers.dev/dl/abc", FileHosts.resolve(fake, "https://datadock-host.site/f/NYMm4Ois"))
        assertEquals("DataDock", FileHosts.label("https://datadock-host.site/f/NYMm4Ois"))
        assertFalse(FileHosts.limitsGuests("https://datadock-host.site/f/NYMm4Ois"))
    }

    @Test fun aRemovedDataDockFileSaysSo() = runBlocking {
        val fake = FakeHttp { throw HttpError("HTTP 404", 404, it.url) }
        val e = runCatching { FileHosts.resolve(fake, "https://datadock-host.site/f/gone") }.exceptionOrNull() as HttpError
        assertTrue("no longer" in (e.message ?: ""))
        assertFalse(e.retry)
    }

    @Test fun aPastedListSetsUpEveryKnownSource() {
        val r = io.github.uposum.romstore.core.sources.SourceDefs.parseAddresses(
            """
            https://app.switchsrom.com/
            https://romheaven.com/
            romsns.net, www.retrostic.com/roms/psp
            https://switchroms.to/  https://nintendo-roms.com/rom/
            archive.org
            """.trimIndent(),
        )
        assertEquals("https://romsns.net", r.matched["romsns"])
        assertEquals("https://www.retrostic.com", r.matched["retrostic"])
        assertEquals("https://archive.org", r.matched["archiveorg"])
        assertEquals(listOf("app.switchsrom.com", "romheaven.com", "switchroms.to", "nintendo-roms.com"), r.unknown)
    }

    @Test fun pastingAGamesLinkSetsUpNswitchroms() {
        val r = io.github.uposum.romstore.core.sources.SourceDefs.parseAddresses(
            """
            https://nswitchroms.net/super-mario-bros-wonder-xci-full-game-update/

            https://yuumijungle.com/en/super-mario-bros-wonder-rom-free-download-for-nintendo-13/
            """.trimIndent(),
        )
        assertEquals("https://nswitchroms.net", r.matched["nswitchroms"])
        assertEquals(listOf("yuumijungle.com"), r.unknown)
    }

    @Test fun romsNsDlcIsADlcAndKeepsItsName() {
        val name = "Mario Kart 8 Deluxe DLC.Booster.Course.Pass.nsp"
        val info = Content.classifyFile(name, "DLC File", "Mario Kart 8 Deluxe")
        assertEquals(ContentKind.DLC, info.kind)
        val base = io.github.uposum.romstore.core.model.FileNames.base("Mario Kart 8 Deluxe", info, null)
        assertEquals("Mario Kart 8 Deluxe DLC Booster Course Pass.nsp", io.github.uposum.romstore.core.model.FileNames.rename(name, base, "switch"))
    }
}
