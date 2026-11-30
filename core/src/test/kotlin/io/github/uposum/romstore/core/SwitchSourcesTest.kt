package io.github.uposum.romstore.core

import io.github.uposum.romstore.core.art.FakeHttp
import io.github.uposum.romstore.core.model.Content
import io.github.uposum.romstore.core.model.ContentKind
import io.github.uposum.romstore.core.net.FileHosts
import io.github.uposum.romstore.core.net.HttpError
import io.github.uposum.romstore.core.net.Response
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
            asked.method == "HEAD" -> ""
            else -> null
        }
        if (body == null) throw HttpError("HTTP 404", 404, u) else FakeHttp.text(u, body)
    }

    private val romsns = RomsNsSource(http, SourceOptions("romsns", "ROMsNS", "https://romsns.net"))
    private val switchsrom = SwitchsRomSource(http, SourceOptions("switchsrom", "SwitchsROM", "https://app.switchsrom.com"))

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

    @Test fun romsNsDlcIsADlcAndKeepsItsName() {
        val name = "Mario Kart 8 Deluxe DLC.Booster.Course.Pass.nsp"
        val info = Content.classifyFile(name, "DLC File", "Mario Kart 8 Deluxe")
        assertEquals(ContentKind.DLC, info.kind)
        val base = io.github.uposum.romstore.core.model.FileNames.base("Mario Kart 8 Deluxe", info, null)
        assertEquals("Mario Kart 8 Deluxe DLC Booster Course Pass.nsp", io.github.uposum.romstore.core.model.FileNames.rename(name, base, "switch"))
    }
}
