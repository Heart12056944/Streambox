package com.streambox.app

import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import com.streambox.app.data.*
import com.streambox.app.player.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SmokeTest {
    companion object {
        val inst = InstrumentationRegistry.getInstrumentation()
        val d: UiDevice = UiDevice.getInstance(inst)
        val ctx = inst.targetContext
        val p = Profile(id = "t1", name = "Test TV", serverUrl = "http://10.0.2.2:8765", username = "u", password = "p", isDefault = true)

        @BeforeClass @JvmStatic fun setup() {
            Configurator.getInstance().waitForIdleTimeout = 0
            d.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
            Repo.prefs.upsert(p)
            Repo.prefs.pauseDownloadsWhileWatching = true
            Repo.prefs.miniPlayer = false // the small window has its own test
        }
    }

    fun shot(n: String) { val f = File(ctx.filesDir, "shots"); f.mkdirs(); Thread.sleep(700); d.takeScreenshot(File(f, "$n.png")) }
    fun home() {
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        see("LIVE TV")
    }
    /** Forgets what the screen said before: with several videos playing it can miss changes. */
    fun reread() { runCatching { inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo } }
    fun see(t: String, ms: Long = 15000): UiObject2 = d.wait(Until.findObject(By.textContains(t)), ms) ?: run { reread(); d.wait(Until.findObject(By.textContains(t)), 4000) } ?: fail2("text \"$t\" not found")
    fun desc(t: String, ms: Long = 8000): UiObject2? = d.wait(Until.findObject(By.desc(Pattern.compile(Pattern.quote(t) + ".*"))), ms)
    fun <T> fail2(m: String): T { println("FAIL $m"); shot("FAIL_" + m.filter { it.isLetterOrDigit() }.take(30)); throw AssertionError(m) }
    fun tap(t: String, ms: Long = 15000) { repeat(4) { try { see(t, ms).click(); return } catch (e: StaleObjectException) { Thread.sleep(300) } }; fail2<Unit>("stale $t") }
    fun tapExact(t: String) { (d.wait(Until.findObject(By.text(t)), 8000) ?: fail2("exact $t")).click() }
    /** Presses a player button, bringing the controls up first if they've hidden. */
    fun press(b: String) {
        repeat(6) {
            val o = desc(b, 700)
            if (o != null) { try { o.click(); return } catch (e: StaleObjectException) { } }
            d.click(d.displayWidth / 2, d.displayHeight / 3); Thread.sleep(400)
        }
        fail2<Unit>("button $b")
    }
    fun until(what: String, ms: Long = 30000, f: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (f()) return; Thread.sleep(200) }
        fail2<Unit>("timed out: $what")
    }
    fun type(s: String) {
        repeat(5) { try { (d.wait(Until.findObject(By.clazz("android.widget.EditText")), 8000) ?: fail2("no text box")).text = s; return } catch (e: StaleObjectException) { Thread.sleep(400) } }
        fail2<Unit>("typing")
    }

    @Test fun a_logic() {
        assertEquals(WatchState.TOO_EARLY, watchState(10_000, 7_200_000))
        assertEquals(WatchState.IN_PROGRESS, watchState(600_000, 7_200_000))
        assertEquals(WatchState.IN_PROGRESS, watchState(600_000, 0))
        assertEquals(WatchState.FINISHED, watchState(6_900_000, 7_200_000))
        fun pi(pid: String, k: String, id: String, ts: Long, s: String? = null) = ProgressItem(pid, k, id, id, seriesId = s, ts = ts)
        val l = listOf(pi("a", "movie", "1", 5), pi("a", "episode", "2", 9, "S"), pi("a", "episode", "3", 7, "S"), pi("b", "movie", "4", 99), pi("", "local", "5", 8), pi("", "local", "6", 8))
        assertEquals(listOf("2", "5", "1"), continueWatching(l, "a", setOf("5")).map { it.id })
        assertEquals("http://x/live/u/p/1.m3u8", castUrl("live", "http://x/live/u/p/1.ts"))
        assertEquals("http://x/movie/u/p/1.ts", castUrl("movie", "http://x/movie/u/p/1.ts"))
        assertEquals("video/x-matroska", castType("http://x/a.mkv?t=1.mp4"))
        val noon = 1798545600L // Tue 29 Dec 2026, 12:00 UTC
        fun ev(s: String) = channelEvent(s, noon)?.let { Triple(it.label, it.title, it.start?.minus(noon)?.div(60)) }
        assertEquals(Triple("NHL 01", "Columbus Blue Jackets @ Boston Bruins", null), ev("NHL 01 : Columbus Blue Jackets @ Boston Bruins"))
        assertEquals(Triple("NHL 02", "Dallas Stars @ Ottawa Senators", 720L), ev("NHL 02 : Dallas Stars @ Ottawa Senators @ 07:00 PM ET"))
        assertEquals(Triple("NHL 02", "Dallas Stars vs Ottawa Senators", 2160L), ev("NHL 02 | Dallas Stars vs Ottawa Senators (Dec 30 7PM EST)"))
        assertEquals(Triple("NFL 3", "Lions at Bears 7:00 PM", null), ev("NFL 3: Lions at Bears 7:00 PM")) // no zone: no guess
        assertEquals(noon + 43_200 + 900, channelEvent("NHL 05 : Dallas Stars @ Ottawa Senators @ 00:15 UTC", noon + 42_000)?.start); assertEquals(Triple("NHL 14", "", null), ev("NHL 14 :")); assertNull(ev("TSN 4")); assertNull(ev("Sports 1 : FHD")); assertNull(ev("CTV Vancouver"))
        val g = channelEvent("NHL 07 : Utah Mammoth @ Vancouver Canucks", noon)!!
        assertTrue(g.sameGame("NHL Hockey : Utah Mammoth at Vancouver Canucks")); assertFalse(g.sameGame("NHL Hockey : Utah Mammoth at Calgary Flames"))
        assertEquals(23, Updates.buildNumber("build-23")); assertNull(Updates.buildNumber("v1"))
        for (bad in listOf("", "{}", "[1]", "{\"app\":\"other\"}", "{\"app\":\"streambox\",\"strings\":{\"profiles\":\"junk\"}}"))
            try { Backup.parse(bad); fail("accepted: $bad") } catch (e: java.io.IOException) { }
    }

    @Test fun b_home_and_search() {
        home(); see("is out", 20000); shot("01_home")
        tap("Later"); until("notice gone", 5000) { d.findObject(By.textContains("is out")) == null }
        until("guide saved", 60000) { GuideCache.ageHours(ctx, "t1") != null || run { if (Alerts.canNotify(ctx)) Alerts.scanNow(ctx, true); Thread.sleep(5000); false } }
        tap("Search everything"); shot("02_search_empty"); type("hockey")
        see("On TV", 20000); shot("03_search_results")
        tap("Show all"); see("Show fewer"); tap("Show fewer")
        type("wizard school"); see("Wizard School 2"); tap("Wizard School 1"); see("A film."); d.pressBack()
        see("Wizard School 2"); type("zzzz"); see("Nothing matches")
        type("office"); see("On TV"); shot("04_search_tv")
    }

    @Test fun c_resume_movie() {
        home(); tap("Search everything"); type("hockey movie"); tap("★ 7.5"); tapExact("Play")
        until("streaming") { Watching.playing }
        repeat(5) { press("Forward 10") }; Thread.sleep(1500); shot("05_player_movie")
        d.pressBack(); Thread.sleep(1500)
        val pr = Repo.prefs.progressFor("t1", "movie", "100"); assertNotNull(pr); assertTrue("pos ${pr!!.pos}", pr.pos in 45_000..75_000); assertTrue(pr.dur in 115_000..125_000)
        see("Resume"); see("Start over"); shot("06_movie_resume")
        home(); see("Continue watching"); shot("07_home_continue"); tap("Hockey Movie")
        until("resumed") { var p = 0L; inst.runOnMainSync { p = (CastManager.listener as? PlayerController)?.position() ?: 0 }; p > 40_000 }; shot("08_resumed"); d.pressBack(); until("stopped on Back", 5000) { !Watching.playing }
    }

    @Test fun d_episodes_run_on() {
        home(); tap("Search everything"); type("hockey stories"); tap("★ 8"); see("Download season 1"); shot("09_series")
        tap("Part 3"); until("playing") { Watching.playing }
        repeat(5) { press("Forward 10") }
        see("S2 E1", 30000); shot("10_next_season"); Thread.sleep(1500); d.pressBack(); Thread.sleep(1500)
        assertNull(Repo.prefs.progressFor("t1", "episode", "303"))
        assertEquals("401", continueWatching(Repo.prefs.progress.value, "t1", emptySet()).first().id)
        home(); see("Up next"); shot("11_home_upnext")
    }

    @Test fun e_live() {
        home(); tap("LIVE TV"); tap("Sports"); tap("Hockey Channel 2"); until("playing") { Watching.playing }
        press("Next channel"); see("Hockey Channel 3"); press("Back to Hockey Channel 2"); see("Hockey Channel 2")
        until("playing again") { Watching.playing }; press("Sleep timer"); see("When "); shot("12_sleep"); tap("30 minutes")
        press("Sleep timer is on"); see("Playback stops at"); tap("Turn off")
        d.click(d.displayWidth / 2, d.displayHeight / 3); if (desc("Pause", 800) == null) d.click(d.displayWidth / 2, d.displayHeight / 3)
        shot("13_live_player")
        println("CAST available=${CastManager.available}")
        if (CastManager.available) { press("Cast to a TV"); see("Looking for TVs"); shot("14_cast"); tap("Close") }
        until("cast window closed") { d.findObject(By.textContains("Looking for TVs")) == null }; d.pressBack(); until("stopped on Back", 5000) { !Watching.playing }
    }

    @Test fun f_sleep_fires() {
        home()
        val c = Repo.client("t1")!!
        inst.runOnMainSync { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("streambox://watch?pid=t1&id=4&name=Four"), ctx, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        until("playing") { Watching.playing }
        val act = arrayOfNulls<PlayerController>(1)
        inst.runOnMainSync { act[0] = CastManager.listener as PlayerController; act[0]!!.sleepAt(System.currentTimeMillis() + 2000) }
        until("stopped by timer", 15000) { !Watching.playing && CastManager.listener == null }
    }

    @Test fun g_season_download() {
        runBlocking { get("/reset") }
        home(); tap("Search everything"); type("hockey stories"); tap("★ 8"); tap("Download season 1"); see("one after another"); shot("15_season_confirm"); tapExact("Download")
        until("queued") { Repo.prefs.downloads.value.size == 3 }
        home(); tap("Downloads"); shot("16_downloads_queue")
        until("all three done", 90000) { Repo.prefs.downloads.value.count { it.status == "done" } == 3 }
        shot("17_downloads_done")
        val st = get("/stats"); println("SERVER $st")
        assertTrue(st, st.contains("dropped 301")); assertTrue("one at a time: $st", st.contains("\"max\": 1"))
        Repo.prefs.downloads.value.forEach { assertEquals(it.total, File(it.path).length()) }
        val sizes = Repo.prefs.downloads.value.map { File(it.path).readBytes().contentHashCode() }.toSet(); assertEquals("same file intact", 1, sizes.size)
        val n = Downloads.enqueueAll(ctx, Repo.prefs.downloads.value.map { Downloads.Request(it.url, it.name, "mp4", null) }); assertEquals(0, n)
        tap("Hockey Stories S1E1"); see("Part 1"); Thread.sleep(3000); assertFalse("a download isn't streaming", Watching.playing); shot("18_play_download"); d.pressBack()
    }

    @Test fun h_download_pauses_and_can_be_removed() {
        home(); val c = Repo.client("t1")!!
        Downloads.enqueue(ctx, c.movieUrl("101", "mp4"), "Slow Movie", "mp4", null)
        fun slow() = Repo.prefs.downloads.value.firstOrNull { it.name == "Slow Movie" }
        until("started") { (slow()?.done ?: 0) > 0 }
        tap("LIVE TV"); tap("Sports"); tap("Hockey Channel 1"); until("playing") { Watching.playing }
        until("paused") { slow()?.error == "Paused while you're watching" }; val at = slow()!!.done; Thread.sleep(3000); assertEquals(at, slow()!!.done)
        d.pressBack(); d.pressBack(); d.pressBack(); tap("Downloads"); shot("19_download_paused")
        until("carried on") { (slow()?.done ?: 0) > at }
        val path = slow()!!.path; Downloads.remove(ctx, slow()!!.id); Thread.sleep(2500)
        assertNull(slow()); assertFalse(File(path).exists()); assertFalse(File("$path.part").exists())
        Downloads.enqueue(ctx, c.movieUrl("102", "mp4"), "After", "mp4", null)
        until("queue still works") { Repo.prefs.downloads.value.any { it.name == "After" && it.status == "done" } }
        Downloads.setWifiOnly(ctx, true); Downloads.setWifiOnly(ctx, false)
    }

    @Test fun i_backup() = runBlocking {
        val pr = Repo.prefs
        pr.toggleFavorite("t1", "live", "3"); pr.setPreset("t1", 0, Preset("5", "Hockey Channel 5")); pr.addTopic(Topic(label = "Vancouver Canucks", query = "x"))
        pr.saveProgress(ProgressItem("t1", "movie", "102", "Wizard School 1", pos = 60_000, dur = 120_000)); pr.liveLayout = "guide"
        val before = pr.exportBackup("streambox"); val dl = pr.downloads.value.size
        val u = Uri.fromFile(File(ctx.filesDir, "b.json")); Backup.save(ctx, u); val b = Backup.read(ctx, u)
        assertEquals(before.strings, b.strings); assertFalse(b.strings.keys.any { it.startsWith("downloads_v") })
        pr.delete("t1"); pr.liveLayout = "list"; pr.setPreset("t1", 0, null)
        inst.runOnMainSync { Backup.restore(ctx, b) }
        assertEquals("Test TV", Repo.profile("t1")?.name); assertTrue("3" in Repo.prefs.favorites("t1", "live")); assertEquals("5", Repo.prefs.presets("t1")[0]?.id)
        assertEquals(60_000L, Repo.prefs.progressFor("t1", "movie", "102")?.pos); assertEquals("guide", Repo.prefs.liveLayout); assertEquals(dl, Repo.prefs.downloads.value.size)
        home(); desc("Settings")!!.click(); see("Save backup"); shot("20_settings")
        d.swipe(d.displayWidth / 2, d.displayHeight * 3 / 4, d.displayWidth / 2, d.displayHeight / 4, 20); shot("21_settings_bottom")
        tap("Save backup"); Thread.sleep(3000); shot("22_save_picker"); d.pressBack(); Unit
    }

    @Test fun k_multiscreen() {
        for (n in 1..4) for (big in listOf(null) + (0 until n).toList()) for ((w, h) in listOf(900f to 400f, 400f to 900f, 860f to 840f)) {
            val pl = multiPlaces(n, big, w, h); assertEquals(n, pl.size)
            pl.forEach { assertTrue(it.x >= 0 && it.y >= 0 && it.x + it.w <= w + 0.1f && it.y + it.h <= h + 0.1f && it.w > 50 && it.h > 50) }
            for (a in pl) for (b in pl) if (a !== b) assertTrue("no overlap $n $big", a.x + a.w <= b.x + 0.1f || b.x + b.w <= a.x + 0.1f || a.y + a.h <= b.y + 0.1f || b.y + b.h <= a.y + 0.1f)
        }
        Repo.prefs.saveMulti("t1", MultiSetup())
        multiPlaces(2, null, 160f, 90f).let { assertTrue("top and bottom", it[0].w == 160f && it[1].y == 45f && it[1].w == 160f) }
        multiPlaces(3, null, 160f, 90f).let { assertTrue("one over two", it[0].w == 160f && it[1].w == 80f && it[2].x == 80f && it[2].y == 45f) }
        multiPlaces(4, null, 160f, 90f).let { assertTrue("quarters", it.all { p -> p.w == 80f && p.h == 45f }) }
        home(); tap("LIVE TV"); tap("Multiscreen"); see("Tick 2 to 4 channels"); tap("Hockey Channel 1"); tap("Hockey Channel 2"); shot("29_multi_pick"); tapExact("Watch 2"); until("open") { MultiActivity.active?.screens?.count { it.channel != null } == 2 }
        val c = MultiActivity.active!!
        fun playing(): Int { var r = 0; inst.runOnMainSync { r = c.screens.count { it.player?.isPlaying == true } }; return r }
        until("two playing") { playing() == 2 }; shot("30_multi_two"); desc("Hockey Channel 2")!!.click(); until("sound moves", 4000) { c.sound == 1 }
        desc("Hockey Channel 2")!!.longClick(); see("Watch full screen"); repeat(6) { if (d.findObject(By.text("Remove this screen")) == null) { d.findObject(By.scrollable(true))?.scroll(androidx.test.uiautomator.Direction.DOWN, 0.6f); Thread.sleep(400) } }; assertNotNull("the end of the menu can be reached", d.findObject(By.text("Remove this screen"))); shot("34_menu_end"); tap("Make this one bigger"); until("bigger", 3000) { c.big == 1 }; Thread.sleep(800); shot("31_multi_big")
        desc("Hockey Channel 2")!!.click(); see("Watch full screen"); shot("32_multi_menu"); (d.wait(Until.findObjects(By.text("Choose channels")), 5000) ?: fail2("menu")).last().click(); see("Tick 2 to 4"); tap("Hockey Channel 3"); tapExact("Watch 3"); until("three") { playing() == 3 }; shot("33_multi_three")
        d.pressBack(); until("stopped", 5000) { !Watching.playing && MultiActivity.active == null }
    }

    @Test fun k_multiscreen_programs() {
        // The oldest place, trading places, and shows that start or are over
        val a = Preset("1", "A"); val b2 = Preset("2", "B"); var s = MultiSetup().put(0, a, null, 1).put(1, b2, null, 2)
        assertEquals(2, s.free()); s = s.put(2, Preset("3", "C"), null, 3).put(3, Preset("4", "D"), null, 4); assertEquals(0, s.free()); s = s.put(0, Preset("5", "E"), null, 5); assertEquals(1, s.free())
        assertEquals(listOf("3", "2", "5", "4"), s.put(2, Preset("5", "E"), null, 6).channels.map { it!!.id })
        val w = s.put(1, a, NextShow(a, "Game", 100, 200), 7); assertEquals("2", w.channels[1]!!.id); assertEquals(w, w.due(99)); assertEquals("1", w.due(100).channels[1]!!.id); w.due(300).let { assertEquals("2", it.channels[1]!!.id); assertNull(it.next[1]) }
        // A queue: kept in order, one at a time, whatever is showing in that place meanwhile
        val g1 = NextShow(Preset("8", "H"), "First", 100, 200); val g2 = NextShow(Preset("9", "I"), "Second", 200, 300); val g3 = NextShow(Preset("7", "J"), "Third", 300, 400)
        var qd = s.put(1, g3.channel, g3).put(1, g1.channel, g1).put(1, g2.channel, g2); assertEquals(listOf(g1, g2, g3), qd.queue(1)); assertEquals(qd, qd.due(99)); assertEquals(listOf(g1, g2, g3), qd.put(1, Preset("6", "K"), null).queue(1))
        assertEquals(listOf(g1, g3), qd.unqueue(1, g2).queue(1)); qd.due(250).let { assertEquals("9", it.channels[1]!!.id); assertEquals(listOf(g3), it.queue(1)) }
        qd = qd.due(100); assertEquals("8", qd.channels[1]!!.id); assertEquals(listOf(g2, g3), qd.queue(1)); qd = qd.due(200).due(300); assertEquals("7", qd.channels[1]!!.id); assertTrue(qd.queue(1).isEmpty()); assertEquals("5", qd.channels[0]!!.id)
        assertEquals(1, kotlinx.serialization.json.Json.decodeFromString(MultiSetup.serializer(), """{"channels":[null,null],"next":[{"channel":{"id":"1","name":"A"},"title":"T","start":5,"end":9},null]}""").queue(0).size)
        assertEquals(1, MultiSetup().put(0, a, NextShow(a, "Game", 100, 200), 1).free())
        // Asking first: only where something is showing, put off, asked again, taken early, and never back to an older one
        val long = NextShow(Preset("8", "H"), "Long", 10_000, 20_000); val after = NextShow(Preset("9", "I"), "After", 10_600, 20_000); var o = s.put(1, long.channel, long).put(1, after.channel, after)
        assertTrue(o.asks(9_969).isEmpty()); assertEquals(listOf(1 to long), o.asks(9_970)); assertTrue(o.asks(10_000).isEmpty()); assertTrue(MultiSetup().put(0, a, long).asks(9_980).isEmpty())
        val h = o.hold(1, long, 9_980); assertEquals(h, h.due(10_000)); assertEquals("2", h.due(10_000).channels[1]!!.id); assertEquals("After", h.asks(10_580)[0].second.title)
        h.due(10_600).let { assertEquals("9", it.channels[1]!!.id); assertTrue(it.queue(1).isEmpty()) }; o = h.unqueue(1, after); assertEquals(1, o.asks(10_880).size); assertEquals("8", o.due(10_900).channels[1]!!.id)
        assertEquals("2", s.put(1, g1.channel, g1).hold(1, g1, 80).due(200).channels[1]!!.id); h.take(1, h.queue(1)[0]).let { assertEquals("8", it.channels[1]!!.id); assertEquals(listOf(after), it.queue(1)) }
        Repo.prefs.saveMulti("t1", MultiSetup()); Repo.prefs.setMultiCategory("t1", "1"); Repo.prefs.liveLayout = "guide"
        home(); tap("LIVE TV"); tap("Multiscreen"); see("Tick 2 to 4 channels"); tapExact("Programs"); see("Type a team"); type("world juniors"); see("On now"); shot("60_programs")
        val rows = d.findObjects(By.textContains("World Junior")); assertTrue("several channels", rows.size > 1); rows[0].click(); Thread.sleep(300); d.findObjects(By.textContains("World Junior"))[1].click(); tapExact("Watch 2")
        until("open") { MultiActivity.active?.screens?.count { it.used } == 2 }; val c = MultiActivity.active!!
        fun playing(): Int { var r = 0; inst.runOnMainSync { r = c.screens.count { it.player?.isPlaying == true } }; return r }
        until("playing") { playing() >= 1 }; Thread.sleep(500)
        repeat(4) { if (d.findObject(By.text("Guide")) == null) { d.click(d.displayWidth / 2, d.displayHeight / 4); Thread.sleep(1200); if (d.findObject(By.text("Close")) != null) d.pressBack(); Thread.sleep(500) } }
        tapExact("Guide"); see("Choosing for place"); see("Hockey Channel 1"); Thread.sleep(1000); shot("61_multi_guide")
        val at = 1; desc(c.screens[1].channel!!.name)!!.click(); until("sound moves with it", 5000) { c.sound == 1 }; Thread.sleep(500)
        val to = listOf("3", "1", "2").first { id -> c.screens.none { it.channel?.id == id } } // one that's only in the guide, not on a picture
        tapExact("Hockey Channel $to"); until("replaced", 6000) { c.screens[at].channel?.id == to }; until("still playing") { playing() >= 1 }
        // Hold a program down for its menu
        d.findObjects(By.textContains("The Office")).first { it.visibleBounds.height() > 5 }.longClick(); tap("Add to multiscreen"); see("Where should it go?"); shot("62_where"); (desc("Place 3") ?: fail2("place 3")).click()
        until("three", 6000) { c.screens.size == 3 && c.screens[2].used }; Thread.sleep(600); shot("63_three")
        d.pressBack(); gone("Choosing for place"); Thread.sleep(600)
        // Double tap for full size, Back to all of them, which never stopped
        until("two playing", 20000) { playing() >= 2 }; val before = c.screens.map { it.player }; val b0 = desc(c.screens[0].channel!!.name)!!.visibleBounds
        fun twice(x: Int, y: Int) { d.click(x, y); Thread.sleep(60); d.click(x, y) }
        twice(b0.centerX(), b0.centerY()); until("full size", 4000) { c.fullAt == 0 && c.sound == 0 }; Thread.sleep(700); shot("67_full"); desc(c.screens[0].channel!!.name)!!.visibleBounds.let { assertTrue("fills it: $it", it.width() > d.displayWidth * 0.95) }
        assertTrue(playing() >= 2); d.pressBack(); until("back to all", 4000) { c.fullAt < 0 }; assertNotNull(MultiActivity.active); Thread.sleep(700); shot("68_all"); assertEquals(b0, desc(c.screens[0].channel!!.name)!!.visibleBounds); assertEquals(before, c.screens.map { it.player }); assertTrue(playing() >= 2)
        twice(b0.centerX(), b0.centerY()); until("full again", 4000) { c.fullAt == 0 }; Thread.sleep(500); twice(d.displayWidth / 2, d.displayHeight / 2); until("double tap goes back too", 4000) { c.fullAt < 0 }; Thread.sleep(600)
        // Queue two more for the first place, from its menu
        desc(c.screens[0].channel!!.name)!!.longClick(); tap("Queue a program for this place"); see("Queue a program"); type("world juniors"); see("World Junior"); Thread.sleep(500); shot("64_queue_search"); d.findObjects(By.textContains("World Junior"))[0].click(); until("queued", 5000) { c.screens[0].queue.size == 1 }
        see("Queue for place 1"); tap("Add a program"); see("Queue a program"); type("canucks"); see("Vancouver Canucks"); Thread.sleep(500); d.findObjects(By.textContains("Vancouver Canucks"))[2].click(); until("two queued", 5000) { c.screens[0].queue.size == 2 }; see("Queue for place 1"); shot("65_queue")
        assertTrue(c.screens[0].queue.all { it.start > nowSec() }); assertEquals(2, Repo.prefs.multi("t1")!!.queue(0).size); d.findObjects(By.textContains("✕"))[0].click(); until("one taken off", 4000) { c.screens[0].queue.size == 1 }; tapExact("Close"); Thread.sleep(600)
        // It asks before switching
        inst.runOnMainSync { c.put(0, Preset("7", "Hockey Channel 7"), NextShow(Preset("7", "Hockey Channel 7"), "Overtime test", nowSec() + 25, nowSec() + 3000)) }; val was = c.screens[0].channel!!.id
        see("Overtime test is about to start"); shot("66_ask"); tapExact("Keep watching"); until("put off", 5000) { c.screens[0].queue.any { it.title == "Overtime test" && it.hold > 0 } }; gone("is about to start"); assertEquals(was, c.screens[0].channel!!.id); Thread.sleep(500)
        assertNotNull(MultiActivity.active); d.pressBack(); until("stopped", 6000) { MultiActivity.active == null }
        tap("Sports"); see("Jump to now"); see("The Office"); Thread.sleep(500); d.findObjects(By.textContains("The Office")).first { it.visibleBounds.height() > 5 }.longClick(); tap("Add to multiscreen"); see("Where should it go?"); d.pressBack(); Repo.prefs.liveLayout = "list"
    }
    fun gone(t: String, ms: Long = 8000) = until("\"$t\" gone", ms) { d.findObject(By.textContains(t)) == null }

    /** A pretend TV with Streambox on it, to test the phone's side. */
    @Test fun k_small_window() {
        fun get(path: String) = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8765$path").build()).execute().use { it.body!!.string() }
        fun conns() = get("/conns").trim('[', ']').split(",").map { it.trim().toInt() } // streams open at the provider now, and at most
        fun main(f: () -> Unit) = inst.runOnMainSync(f)
        val fmt = Repo.prefs.liveFormat; Repo.prefs.miniPlayer = true; Repo.prefs.liveFormat = "ts"; Repo.prefs.liveLayout = "list"; get("/allts?on=1")
        try {
            until("nothing open") { conns()[0] == 0 }; get("/connsreset")
            home(); tap("LIVE TV"); tap("Sports"); tap("Hockey Channel 2"); until("plays") { PlayerController.active?.isPlaying == true }; val c = PlayerController.active!!; assertEquals(1, conns()[0]); Thread.sleep(800)
            d.pressBack(); until("small window") { Mini.single === c }; desc("Stop and disconnect")!!; until("upright", 10000) { d.displayHeight > d.displayWidth }; Thread.sleep(1500); assertTrue("never stopped", c.isPlaying); assertEquals(listOf(1, 1), conns()); shot("71_small_one"); assertNotNull(d.findObject(By.text("Hockey Channel 1")))
            desc("Full screen")!!.click(); until("full size, same player") { Mini.single == null && PlayerController.active === c && c.isPlaying }; Thread.sleep(1200); assertEquals(listOf(1, 1), conns()); shot("72_full_again"); d.pressBack(); until("small again") { Mini.single === c }; until("upright", 10000) { d.displayHeight > d.displayWidth }; Thread.sleep(1500)
            tap("Hockey Channel 1"); until("the new one takes over") { PlayerController.active.let { it !== c && it?.isPlaying == true } }; Thread.sleep(700); println("ONE-CHANGE ${conns()}"); assertEquals("one at a time, even while changing", listOf(1, 1), conns())
            press("Stop and disconnect"); until("hung up", 6000) { conns()[0] == 0 }; assertFalse(Mini.on); assertNull(PlayerController.active); until("list", 10000) { d.displayHeight > d.displayWidth }; Thread.sleep(1200)
            // Multiscreen
            main { MultiActivity.open(Foreground.top!!, "t1", MultiSetup(listOf(Preset("1", "Hockey Channel 1"), Preset("2", "Hockey Channel 2")))) }
            until("two") { MultiActivity.active?.screens?.let { l -> var n = 0; main { n = l.count { it.player?.isPlaying == true } }; n == 2 } == true }; val m = MultiActivity.active!!; assertEquals(2, conns()[0]); get("/connsreset")
            val nx = NextShow(Preset("3", "Hockey Channel 3"), "Later game", nowSec() + 3000, nowSec() + 6000); main { m.put(0, nx.channel, nx) }; Thread.sleep(3000); assertEquals("a queue uses no connection", listOf(2, 2), conns())
            main { m.take(0, nx) }; until("switched") { var on = false; main { on = m.screens[0].channel?.id == "3" && m.screens[0].player?.isPlaying == true }; on }; Thread.sleep(500); println("QUEUE-SWITCH ${conns()}"); assertEquals("nor an extra one when it switches", listOf(2, 2), conns())
            val kept = m.screens.map { it.player }; d.pressBack(); until("both in the small window") { Mini.multi === m }; desc("Swap pictures")!!; until("upright", 10000) { d.displayHeight > d.displayWidth }; Thread.sleep(1500); shot("73_small_multi"); assertEquals(listOf(2, 2), conns()); assertEquals(kept, m.screens.map { it.player })
            desc("Swap pictures")!!.click(); until("swapped", 4000) { m.screens.map { it.channel?.id } == listOf("2", "3") }; assertEquals("sound stays with its picture", "3", m.screens[m.sound].channel?.id); assertEquals(kept.reversed(), m.screens.map { it.player }); shot("74_swapped")
            val w = desc("Playing now")!!.visibleBounds; d.drag(w.centerX(), w.centerY(), d.displayWidth / 3, d.displayHeight / 3, 30); Thread.sleep(700); val w2 = desc("Playing now")!!.visibleBounds; assertTrue("moved $w $w2", w2.top < w.top - 200); shot("75_dragged")
            // Adding from a list goes straight into what's playing
            d.pressHome(); until("lets go while you're in another app", 8000) { conns()[0] == 0 }; assertTrue(Mini.on)
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); until("back to both", 20000) { conns()[0] == 2 }; desc("Playing now")!!.click(); until("full size") { Mini.multi == null && MultiActivity.active === m }
            Thread.sleep(1000); if (d.findObject(By.text("Guide")) == null) { d.click(d.displayWidth / 2, d.displayHeight / 4); Thread.sleep(900); if (d.findObject(By.text("Close")) != null) { d.pressBack(); Thread.sleep(500) } }; shot("76_buttons")
            desc("Swap pictures")!!.click(); until("swapped at full size", 4000) { m.screens.map { it.channel?.id } == listOf("3", "2") }; d.pressBack(); until("small", 8000) { Mini.multi === m }; until("upright", 10000) { d.displayHeight > d.displayWidth }; Thread.sleep(1200)
            desc("Stop and disconnect")!!.click(); until("all hung up", 6000) { conns()[0] == 0 }; until("and says so", 3000) { !Mini.on && !com.streambox.app.data.Watching.playing }; Thread.sleep(500); assertNull(d.findObject(By.desc("Stop and disconnect")))
        } finally { main { Mini.stop() }; Repo.prefs.miniPlayer = false; Repo.prefs.liveFormat = fmt; get("/allts") }
    }

    /** Subtitles found online, for streams and downloads. */
    @Test fun k_subtitles() {
        fun get(path: String) = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8765$path").build()).execute().use { it.body!!.string() }
        fun <R> main(f: () -> R): R { var r: R? = null; inst.runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as R }
        val s = com.streambox.app.data.Subtitles
        fun f(n: String) = com.streambox.app.data.subsFor(n).let { listOf(it.title, it.year, it.season, it.episode) }
        assertEquals(listOf("The Matrix", 1999, null, null), f("EN - The Matrix (1999) [4K]")); assertEquals(listOf("Blade Runner 2049", 2017, null, null), f("|EN| Blade Runner 2049 (2017)")); assertEquals(listOf("1917", 2019, null, null), f("1917 (2019) 1080p"))
        assertEquals(listOf("Wonder Woman 1984", null, null, null), f("Wonder Woman 1984")); assertEquals(listOf("It: Chapter Two", null, null, null), f("It: Chapter Two")); assertEquals(listOf("Hockey Stories", null, 1, 2), f("Hockey Stories S1E2 Part 2"))
        assertEquals(listOf("Hi\nthere", "x"), com.streambox.app.data.SubsFile.parse("1\n00:00:01,000 --> 00:00:02,500\n<i>Hi</i>\n{\\an8}there\n\n2\n00:00:03.5 --> 00:00:04.000\nx").map { it.text })
        val api = s.api; val key = s.key
        try {
            s.api = "http://10.0.2.2:8765/os"; s.key = "test"; Repo.prefs.subsLang = "en"; Repo.prefs.subsShow = true; get("/oslog")
            fun ctl() = PlayerController.active!!
            fun line() = main { ctl().subs.text(ctl().position()) }
            fun play(kind: String, id: String, name: String, series: String? = null) { val cl = Repo.client("t1")!!; Repo.prefs.clearProgress("t1", kind, id)
                val i = PlayItem(kind, id, name, null, if (kind == "movie") cl.movieUrl(id, "mp4") else cl.episodeUrl(id, "mp4"), subtitle = series, seriesId = if (series != null) "50" else null)
                home(); inst.runOnMainSync { Foreground.top!!.play("t1", listOf(i), 0) }; until("plays $name") { PlayerController.active?.let { it.current?.id == id && it.isPlaying } == true } }
            play("movie", "100", "Hockey Movie"); until("subtitles by themselves") { "File 2, line" in line() }; assertTrue(line().contains("café")); assertEquals("[\"search languages=en tmdb_id=603 type=movie\", \"download 20\"]", get("/oslog"))
            val n = line().substringAfter("line ").substringBefore("\n").toInt(); val p = main { ctl().position() }; assertTrue("in time: $n at $p", Math.abs(n - 1 - p / 2000.0) < 1.3); main { ctl().hideControls() }; Thread.sleep(600); assertNotNull("on the screen", d.wait(Until.findObject(By.textContains("File 2, line")), 4000)); shot("90_subtitles")
            main { ctl().showTracks = true }; see("English · from OpenSubtitles"); tap("Later"); tap("Later"); assertEquals(1000L, main { ctl().subs.shift }); see("+1.0 s"); shot("91_sub_options"); tap("Earlier"); tap("Earlier"); tap("Wrong or out of time? Try another"); until("another") { "File 3, line" in line() }; assertEquals("[\"download 30\"]", get("/oslog"))
            tap("Off"); assertEquals("", line()); tap("Done"); d.pressBack(); if (PlayerController.active != null) d.pressBack(); until("left") { PlayerController.active == null }
            play("movie", "100", "Hockey Movie"); Thread.sleep(2500); assertEquals("stays off", "", line()); main { ctl().subs.choose("t1") }; until("back on") { "File 3, line" in line() }; assertEquals("kept, not downloaded again", "[]", get("/oslog"))
            play("movie", "101", "Slow Movie"); until("none") { ctl().subs.note == "No English subtitles were found" }
            get("/oslog"); play("movie", "102", "EN - Wizard School 1 (2001)"); until("by its name") { "File 21, line" in line() }
            play("episode", "302", "S1 E2 · Part 2", "Hockey Stories"); until("an episode") { "File 102, line" in line() }
            // Downloads get theirs too, matched to the very file, and need no internet to show them
            get("/oslog"); val url = Repo.client("t1")!!.movieUrl("100", "mp4") + "?dl=1"; main { Downloads.enqueue(ctx, url, "Hockey Movie", "mp4", null, "603") }; fun item() = Repo.prefs.downloads.value.first { it.url == url }
            d.pressBack(); if (PlayerController.active != null) d.pressBack(); until("downloaded", 60000) { item().status == "done" }; val srt = s.besides(item().path, "en"); until("with subtitles") { srt.exists() }; val log = get("/oslog"); assertTrue(log, "moviehash=" in log && "download 70" in log)
            s.api = "http://10.0.2.2:1/gone"; home(); inst.runOnMainSync { Foreground.top!!.play("t1", listOf(localItem(item())), 0) }; until("offline") { PlayerController.active?.isPlaying == true && "File 7, line" in line() }; shot("92_sub_download"); d.pressBack(); if (PlayerController.active != null) d.pressBack()
            main { Downloads.remove(ctx, item().id) }; assertFalse(srt.exists())
            // Ones downloaded before there were subtitles: all at once, as far as the day allows, then the rest
            s.api = "http://10.0.2.2:8765/os"; get("/oslog?left=2"); val dir = java.io.File(ctx.getExternalFilesDir(null), "old").apply { mkdirs() }
            val old = listOf("Hockey Stories S1E1 Part 1", "Nobody Knows This", "Hockey Stories S1E2 Part 2", "Hockey Stories S1E3 Part 3").mapIndexed { i, n -> val f2 = java.io.File(dir, "$n.mp4").apply { writeBytes(ByteArray(200_000) { (it + i).toByte() }) }
                com.streambox.app.data.DownloadItem(id = "old$i", name = n, url = "x$i", path = f2.path, status = "done", total = 200_000, created = i.toLong(), tmdb = if (i == 1) null else "777").also { Repo.prefs.updateDownload(it.id, it) } }
            fun have() = old.map { s.has(it) }
            val others = s.missing().filter { o -> old.none { it.id == o.id } }.map { s.besides(it.path, "en") }; others.forEach { it.writeText("1\n00:00:01,000 --> 00:00:02,000\nx\n") } // from earlier tests
            home(); (desc("Downloads", 2000) ?: d.findObject(By.text("Downloads")))!!.click(); see("4 downloads have no subtitles yet."); shot("94_sub_old"); tap("Get subtitles"); until("as far as today goes", 40000) { s.catchUp.value.let { !it.busy && it.note != null } }; println("SUBS old ${s.catchUp.value.note} ${have()}")
            assertEquals(2, have().count { it }); assertTrue(s.catchUp.value.note!!, s.catchUp.value.note!!.let { "Got subtitles for 2." in it && "used up. More in 07 hours" in it && "The last one will follow by itself." in it }); see("Ready · 0 MB · Subtitles"); shot("95_sub_old_some")
            get("/oslog?left=5"); tap("Get subtitles"); until("the rest", 40000) { s.catchUp.value.note == "Got subtitles for 1. None were found for 1." }; assertEquals(listOf(true, false, true, true), have()); shot("96_sub_old_all")
            // By itself it doesn't ask again for the one nobody has, and leaves some of the day's for watching
            get("/oslog?left=4"); main { Downloads.remove(ctx, "old3") }; Repo.prefs.updateDownload("old3", old[3]); java.io.File(old[3].path).writeBytes(ByteArray(200_000)); java.io.File(s.besides(old[2].path, "en").path).delete(); kotlinx.coroutines.runBlocking { s.workThrough(false) }; assertEquals(2, have().count { it }); assertFalse("nobody" in get("/oslog").lowercase())
            main { old.forEach { Downloads.remove(ctx, it.id) } }; assertEquals("nothing left behind", 0, dir.listFiles()!!.size); others.forEach { it.delete() }; s.catchUp.value = com.streambox.app.data.Subtitles.CatchUp()
            // The day's downloads used up, and signing in for more
            s.api = "http://10.0.2.2:8765/os"; get("/oslog?left=0"); play("episode", "401", "S2 E1 · Part 1", "Hockey Stories"); until("used up") { ctl().subs.note?.let { "More in 07 hours" in it && "Signing in" in it } == true }
            d.pressBack(); if (PlayerController.active != null) d.pressBack(); home(); desc("Settings")!!.click(); see("24-hour clock"); repeat(3) { if (d.findObject(By.text("OpenSubtitles account")) == null) { d.swipe(d.displayWidth / 2, d.displayHeight * 2 / 3, d.displayWidth / 2, d.displayHeight / 3, 40); Thread.sleep(700) } }; see("Find subtitles for movies and shows"); see("None. 5 downloads a day, or 20 with a free account."); shot("93_sub_settings"); tap("OpenSubtitles account"); val e = d.wait(Until.findObjects(By.clazz("android.widget.EditText")), 5000); e[0].text = "logan"; e[1].text = "wrong"; tap("Sign in"); see("OpenSubtitles didn't accept that username and password")
            d.findObjects(By.clazz("android.widget.EditText"))[1].text = "right"; tap("Sign in"); until("signed in") { Repo.prefs.subsUser == "logan" }; get("/oslog"); play("episode", "401", "S2 E1 · Part 1", "Hockey Stories"); until("with an account") { "File 201, line" in line() }; assertTrue(get("/oslog").contains("signed in")); d.pressBack(); if (PlayerController.active != null) d.pressBack()
        } finally { s.api = api; s.key = key; Repo.prefs.setSubsAccount("", ""); Repo.prefs.subsShow = true; get("/oslog") }
    }

    /** Poor connections: silent, slow, and cut off halfway. */
    @Test fun k_weak_wifi() {
        fun get(path: String) = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8765$path").build()).execute().use { it.body!!.string() }
        fun <R> main(f: () -> R): R { var r: R? = null; inst.runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as R }
        assertEquals(listOf(3000L, 6000L, 10000L, 15000L, 15000L), (1..5).map { com.streambox.app.player.Patience.hold(it, false) }); assertEquals(8000L, com.streambox.app.player.Patience.hold(1, true))
        val fmt = Repo.prefs.liveFormat; Repo.prefs.liveLayout = "list"
        try {
            get("/weak?stall=0&kbps=0&var=0"); get("/reset"); 
            // Weak Wi-Fi on: begins further back, so ten seconds of nothing doesn't show
            Repo.prefs.weakWifi = true; Repo.prefs.liveFormat = "m3u8"
            fun play(n: Int, f: String): com.streambox.app.player.PlayerController {
                if (PlayerController.active != null) { d.pressBack(); until("left") { PlayerController.active == null } }
                Repo.prefs.liveFormat = f; home(); tap("LIVE TV"); tap("Sports"); tap("Hockey Channel $n")
                until("plays $n") { PlayerController.active?.let { it.current?.id == "$n" && it.isPlaying } == true }; return PlayerController.active!!
            }
            var c = play(2, "m3u8"); until("enough saved", 40000) { main { c.live.ahead() } > 15_000 && c.isPlaying }; assertEquals(0L, main { c.live.behind() })
            get("/weak?stall=10"); val a = main { c.live.position() }; Thread.sleep(9500); val m = main { c.live.position() } - a; println("WEAK stall moved $m ahead ${main { c.live.ahead() }}"); assertTrue("rode it out: $m", m > 8000); assertTrue(c.isPlaying); shot("85_weak"); Thread.sleep(5000); assertTrue(c.isPlaying); assertNull(c.error)
            // Sent as it happens: plays a touch slower until there's enough
            get("/allts?on=1"); c = play(3, "ts"); until("a touch slower", 8000) { main { c.player.playbackParameters.speed } == 0.95f }; Repo.prefs.weakWifi = false; until("usual speed", 6000) { main { c.player.playbackParameters.speed } == 1f }
            // A connection that goes silent is replaced
            Thread.sleep(3000); val before = main { c.live.position() }
            val t0 = System.currentTimeMillis(); val spy = object : androidx.media3.common.Player.Listener { override fun onPlaybackStateChanged(s: Int) { println("WEAK state $s at ${System.currentTimeMillis() - t0} pos ${c.live.position()} ahead ${c.live.ahead()} buffered ${c.player.totalBufferedDuration}") } }; main { c.player.addListener(spy) }
            get("/weak?dead=1"); until("froze", 15000) { !c.isPlaying }; until("back by itself", 25000) { c.isPlaying }; val took = System.currentTimeMillis() - t0; println("WEAK back after $took"); assertTrue("back after $took", took < 16_000); Thread.sleep(4000); println("WEAK back: playing ${c.isPlaying} from $before to ${main { c.live.position() }} ahead ${main { c.live.ahead() }}"); until("still going", 20000) { c.isPlaying && main { c.live.position() } > before + 6000 }; Thread.sleep(6000); main { c.player.removeListener(spy) }; assertNull(c.error); assertEquals("one connection", 1, get("/conns").trim('[').substringBefore(',').toInt())
            // Several qualities: down when it's slow, up again when it's not
            get("/weak?var=1"); c = play(4, "m3u8"); 
            val h = { main { c.player.videoSize.height } }
            until("high") { h() == 360 }; get("/weak?kbps=500"); until("goes down", 70000) { h() == 180 && c.isPlaying }; shot("86_low"); get("/weak?kbps=0"); until("goes up", 70000) { h() == 360 && c.isPlaying }; assertNull(c.error); get("/weak?var=0")
            // Cut off halfway through a piece: the rest is fetched, not all of it again
            get("/weak?kbps=1500"); c = play(5, "m3u8"); Thread.sleep(6000); get("/reset"); get("/weak?dead=1"); until("asks for the rest", 25000) { Regex("from [1-9]").containsMatchIn(get("/stats")) }; get("/weak?kbps=0"); until("plays on", 25000) { c.isPlaying }
            d.pressBack(); until("left") { PlayerController.active == null }
            // A movie outlives its connection
            Repo.prefs.clearProgress("t1", "movie", "100"); get("/weak?kbps=4000"); home(); tap("Search everything"); type("hockey movie"); tap("★ 7.5"); tapExact("Play"); until("movie") { PlayerController.active?.isPlaying == true }; val v = PlayerController.active!!; get("/weak?dead=1"); Thread.sleep(2000); get("/weak?kbps=0")
            until("loads on", 60000) { main { v.player.bufferedPosition } > 60_000 }; until("plays") { v.isPlaying }; assertNull(v.error); println("WEAK movie loaded to ${main { v.player.bufferedPosition }}"); d.pressBack()
        } finally { get("/weak?stall=0&kbps=0&var=0"); get("/allts"); Repo.prefs.weakWifi = false; Repo.prefs.liveFormat = fmt }
        // The switch
        home(); desc("Settings")!!.click(); see("24-hour clock"); repeat(3) { d.swipe(d.displayWidth / 2, d.displayHeight * 3 / 4, d.displayWidth / 2, d.displayHeight / 4, 30); Thread.sleep(500) }; see("Weak Wi-Fi").click(); until("on") { Repo.prefs.weakWifi }; shot("87_settings"); see("Weak Wi-Fi").click(); until("off") { !Repo.prefs.weakWifi }
    }

    @Test fun k_live_rewind() {
        fun get(path: String) = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8765$path").build()).execute().use { it.body!!.string() }
        fun conns() = get("/conns").trim('[', ']').split(",").map { it.trim().toInt() }
        fun <R> main(f: () -> R): R { var r: R? = null; inst.runOnMainSync { r = f() }; @Suppress("UNCHECKED_CAST") return r as R }
        val fmt = Repo.prefs.liveFormat; Repo.prefs.liveFormat = "ts"; Repo.prefs.liveLayout = "list"; get("/allts?on=1")
        try {
            until("nothing open") { conns()[0] == 0 }; get("/connsreset"); home(); tap("LIVE TV"); tap("Sports"); tap("Hockey Channel 2"); until("plays") { PlayerController.active?.isPlaying == true }; val c = PlayerController.active!!; val began = System.currentTimeMillis()
            assertTrue(c.canShift); Thread.sleep(15000); assertEquals("live to begin with", 0L, main { c.live.behind() }); val old = main { c.live.live() }
            press("Pause"); until("paused") { !c.isPlaying }; val p0 = main { c.live.position() }; shot("80_live_paused"); Thread.sleep(6000)
            assertEquals("still where it was", p0.toDouble(), main { c.live.position() }.toDouble(), 500.0); assertTrue("goes on saving", main { c.live.live() } > old + 5000); assertEquals("pausing takes no other connection", listOf(1, 1), conns()); assertTrue("its connection is in use", com.streambox.app.data.Watching.playing)
            press("Play"); until("plays on") { c.isPlaying }; Thread.sleep(1500); val p1 = main { c.live.position() }; assertTrue("from the same place: $p0 $p1", p1 in p0 - 500..p0 + 4000); assertTrue("behind live ${main { c.live.behind() }}", main { c.live.behind() } > 5000)
            press("Back 10 seconds"); until("ten back", 15000) { main { c.live.behind() } > 13_000 && c.isPlaying }; shot("81_live_behind"); val far = main { c.live.behind() }; press("Forward 10 seconds"); until("ten on (from $far to ${main { c.live.behind() }} ${c.isPlaying} ${c.error})", 15000) { main { c.live.behind() } < far - 5_000 && c.isPlaying }
            println("LIVE-BEFORE ${main { c.live.behind() }}"); main { c.show() }; Thread.sleep(600); tapExact("● LIVE"); Thread.sleep(300); println("LIVE-AFTER ${main { c.live.behind() }}"); until("live again", 8000) { main { c.live.behind() } == 0L && c.isPlaying }; shot("81b_live_again"); assertEquals(listOf(1, 1), conns())
            // The pretend channel's clock starts over after 48 seconds, as real ones do now and then
            Thread.sleep((62_000 - (System.currentTimeMillis() - began)).coerceAtLeast(0)); until("plays past a jump in the clock", 10000) { c.isPlaying }; Thread.sleep(3000); assertTrue(c.isPlaying); assertNull(c.error); assertEquals(listOf(1, 1), conns())
            main { repeat(5) { c.nudge(-10_000) } }; until("back past the jump", 8000) { main { c.live.behind() } > 35_000 && c.isPlaying }; Thread.sleep(1000); assertTrue(c.isPlaying); shot("82_far_back")
            d.pressBack(); until("closed", 8000) { conns()[0] == 0 }; Thread.sleep(1500); val left = File(ctx.cacheDir, "live").listFiles().orEmpty(); assertTrue("cleans up: ${left.size}", left.isEmpty())
            // One picture of several, at full size
            main { MultiActivity.open(Foreground.top!!, "t1", MultiSetup(listOf(Preset("1", "Hockey Channel 1"), Preset("2", "Hockey Channel 2")))) }
            until("two") { MultiActivity.active?.screens?.let { l -> main { l.count { it.player?.isPlaying == true } } == 2 } == true }; val m = MultiActivity.active!!; Thread.sleep(12000); main { m.fill(0) }; Thread.sleep(700); d.click(d.displayWidth / 2, d.displayHeight / 3); Thread.sleep(900); shot("83_multi_full")
            desc("Pause", 3000)!!.click(); until("paused", 4000) { !m.screens[0].playing }; assertTrue("the other goes on", main { m.screens[1].player!!.isPlaying }); Thread.sleep(3000); desc("Back 10 seconds")!!.click(); Thread.sleep(1500); desc("Play")!!.click()
            until("behind, and playing", 8000) { main { m.screens[0].player!!.isPlaying && m.screens[0].live!!.behind() > 9000 } }; assertEquals(2, conns()[0]); d.pressBack(); until("all pictures", 4000) { m.fullAt < 0 }; assertTrue(main { m.screens[0].live!!.behind() } > 9000); d.pressBack(); until("closed", 8000) { conns()[0] == 0 }
        } finally { Repo.prefs.liveFormat = fmt; get("/allts") }
    }

    @Test fun l_play_on_tv() {
        val asks = java.util.Collections.synchronizedList(ArrayList<PlayAsk>()); val did = java.util.Collections.synchronizedList(ArrayList<String>())
        var st = LinkStatus(); val js = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val tv = MiniHttp { a ->
            fun j(s: LinkStatus) = HttpReply(200, js.encodeToString(LinkStatus.serializer(), s))
            when {
                a.path == "/hello" -> HttpReply(200, js.encodeToString(LinkHello.serializer(), LinkHello(id = "fake", name = "Bedroom Fire TV")))
                a.path == "/pair" -> when (a.query["code"]) { null -> HttpReply(200, "OK"); "4321" -> HttpReply(200, js.encodeToString(LinkedTv.serializer(), LinkedTv("fake", "Bedroom Fire TV", "tok", "", 0))); else -> HttpReply(403, "That isn't the code on the TV.") }
                a.headers["x-token"] != "tok" -> HttpReply(401, "Pair first")
                a.path == "/play" -> { val p = js.decodeFromString(PlayAsk.serializer(), a.body); asks += p; st = LinkStatus(p.stamp, p.items[p.index], true, false, p.startMs ?: 0, if (p.items[p.index].kind == "live") 0 else 120_000); j(st) }
                a.path == "/do" -> { did += a.query["do"] + ""; if (a.query["do"] == "toggle") st = st.copy(playing = !st.playing); if (a.query["do"] == "stop") st = LinkStatus(); j(st) }
                else -> j(st)
            }
        }
        tv.start()
        try {
            home(); desc("Play on a TV")!!.click(); see("Looking for TVs"); tap("Fire TV not listed"); type("127.0.0.1:${tv.port}"); shot("40_tv_address"); tapExact("Connect")
            see("Enter the code on your TV"); type("1111"); see("That isn't the code"); shot("41_tv_code"); type("4321"); see("On Bedroom Fire TV"); shot("42_home_connected")
            tap("LIVE TV"); tap("Sports"); tap("Hockey Channel 2"); until("sent to the TV") { asks.size == 1 }; assertEquals("2", asks[0].items[asks[0].index].id); assertEquals(8, asks[0].items.size); assertEquals("u", asks[0].user)
            see("Playing on Bedroom Fire TV"); assertFalse("not on the phone too", Watching.playing); shot("43_phone_as_remote")
            press("Next channel"); until("next") { asks.size == 2 }; assertEquals("3", asks[1].items[asks[1].index].id)
            Thread.sleep(1500); st = st.copy(item = asks[1].items[4]); until("follows the TV", 8000) { (CastManager.listener as? PlayerController)?.current?.id == "5" }; assertEquals("only followed, not resent", 2, asks.size)
            press("Pause"); until("pause") { "toggle" in did }; d.pressBack(); until("upright again", 10000) { d.displayHeight > d.displayWidth && d.findObject(By.text("On Bedroom Fire TV")) != null }; Thread.sleep(1500); tap("On Bedroom Fire TV"); see("Playing on Bedroom Fire TV"); Thread.sleep(1000); assertEquals("reopening doesn't restart it", 2, asks.size)
            d.pressBack(); home(); tap("Search everything"); type("hockey movie"); tap("★ 7.5"); d.wait(Until.findObject(By.text(Pattern.compile("Play|Resume.*"))), 8000).click(); until("movie sent") { asks.size == 3 }; assertEquals("movie", asks[2].items[0].kind)
            st = st.copy(pos = 70_000, playing = true); Thread.sleep(2500); shot("44_remote_movie"); d.pressBack(); Thread.sleep(2000)
            assertTrue("place remembered on the phone", (Repo.prefs.progressFor("t1", "movie", "100")?.pos ?: 0) in 69_000..80_000)
            home(); tap("Stop"); until("stopped") { "stop" in did }; until("let go", 5000) { CastManager.connectedName == null }
            desc("Play on a TV")!!.click(); tap("Bedroom Fire TV"); see("On Bedroom Fire TV"); tv.stop(); until("notices the TV is gone", 40000) { CastManager.connectedName == null }
        } finally { tv.stop(); inst.runOnMainSync { CastManager.leave() } }
    }

    @Test fun m_shows_not_channels() {
        Repo.prefs.liveLayout = "guide"; home(); tap("LIVE TV"); tap("NHL Stanley Cup"); see("Columbus Blue Jackets @ Boston Bruins"); see("Dallas Stars @ Ottawa Senators"); see("Starts at"); see("Nothing scheduled"); shot("50_games_in_bar")
        home(); tap("LIVE TV"); tap("Sports"); see("Jump to now"); Thread.sleep(800); desc("Search", 15000)!!.click(); type("office"); see("- The Office"); shot("51_search_by_show")
        val e = runBlocking { GuideCache.search(ctx, "t1", listOf("Office")) }.first { it.start > nowSec() }
        val chans = runBlocking { Repo.client("t1")!!.liveStreams() }; val here = chans.first { it.epgChannelId == e.channel }; val entry = EpgEntry(e.title, "", e.start, e.end)
        inst.runOnMainSync { assertTrue(AlertAlarms.toggleEvent(ctx, "t1", here, entry)) }
        until("alert covers every channel with the show", 8000) { Repo.prefs.eventAlerts.value.first { it.start == e.start }.channels.size == 2 }
        val other = chans.first { it.id == Repo.prefs.eventAlerts.value.first { a -> a.start == e.start }.channels[1].streamId }
        inst.runOnMainSync { assertFalse("same show from another channel", AlertAlarms.toggleEvent(ctx, "t1", other, entry)) }
        Repo.prefs.addTopic(Topic(label = "Canucks!", query = "Vancouver Canucks")); Repo.prefs.addTopic(Topic(label = "Stars!", query = "Dallas Stars")); runBlocking { AlertScanner.scan(ctx) }
        val m = Repo.prefs.alertMatches.value
        assertTrue("game channel joins the guide's alert", m.any { a -> a.title.contains("Canucks") && a.channels.any { it.streamId == "22" } && a.channels.size > 1 })
        assertEquals("game from a channel name", listOf("21"), m.single { it.title.startsWith("Dallas Stars") }.channels.map { it.streamId })
        Repo.prefs.topics.value.filter { it.label.endsWith("!") }.forEach { Repo.prefs.removeTopic(it.id) }; Repo.prefs.liveLayout = "list"
    }

    @Test fun n_words_records_categories() {
        val w = titleWords("world juniors"); val t = "2027 IIHF World Junior Championship : Canada vs. Sweden"
        assertTrue(titleHas(t, w)); assertTrue(Topic(label = "", query = "world juniors").matches(t)); assertFalse(titleHas("World News", w)); assertFalse(titleHas("Sunday Hockey", titleWords("sun")))
        assertTrue(titleHas(t, titleWords("world jun"), typing = true)); assertFalse(titleHas(t, titleWords("world jun")))
        home(); tap("Search everything"); type("world juniors"); see("On TV", 20000); see("World Junior Championship"); shot("60_world_juniors")
        home(); tap("LIVE TV"); tap("New category"); type("My hockey"); tapExact("Save"); see("No channels in My hockey"); tapExact("Add a channel"); see("Choose a channel"); tap("Hockey Channel 4"); until("added") { Repo.prefs.ownCategories("t1").single().channels == listOf("4") }
        see("Hockey Channel 4"); Thread.sleep(1500); d.pressBack(); see("My hockey (1)"); shot("61_categories"); tap("Sports"); see("Hockey Channel 1").longClick(); tap("My hockey"); shot("62_channel_menu"); tapExact("Close")
        assertEquals(listOf("4", "1"), Repo.prefs.ownCategories("t1").single().channels)
        assertTrue("in backups", Repo.prefs.exportBackup("streambox").strings.containsKey("own_t1"))
        // Recording: one plain stream that drops once, and one that only comes in pieces
        fun rec(id: String) = Repo.prefs.recording(id)!!
        var a = ""; var b = ""
        inst.runOnMainSync { a = Recordings.add(ctx, "t1", "5", "Hockey Channel 5", null, "Big Game", nowSec(), nowSec() + 25).id; b = Recordings.add(ctx, "t1", "6", "Hockey Channel 6", null, "Late Game", nowSec() + 8, nowSec() + 30).id }
        assertEquals("scheduled", rec(b).status); until("recording") { rec(a).status == "recording" && rec(a).bytes > 0 }; until("scheduled one starts") { rec(b).status == "recording" }
        home(); tap("Downloads"); see("Recording until"); shot("63_recording")
        until("both done", 60000) { rec(a).status == "done" && rec(b).status == "done" }; assertEquals("whole packets", 0L, File(rec(a).path).length() % 188); see("Recorded"); shot("64_recorded")
        tap("Big Game"); until("plays back") { PlayerController.active?.let { it.isPlaying && it.current?.id == a } == true }; var dur = 0L; inst.runOnMainSync { dur = PlayerController.active!!.duration() }; println("RECORDING dur=$dur size=${rec(a).bytes} ${rec(b).bytes}"); shot("65_playback"); d.pressBack()
        until("service gone", 8000) { !RecordService.running }; inst.runOnMainSync { Recordings.remove(ctx, a); Recordings.remove(ctx, b) }; assertTrue(Repo.prefs.recordings.value.isEmpty())
        // From the player: with one connection the player makes way
        home(); tap("LIVE TV"); tap("Sports"); tap("Hockey Channel 1"); until("playing") { Watching.playing }; press("Record"); see("Until it ends"); see("1 connection"); shot("66_record_dialog"); tap("30 minutes extra")
        until("recording from the player") { Repo.prefs.recordings.value.firstOrNull()?.status == "recording" }; until("player left", 8000) { PlayerController.active == null }
        val r = Repo.prefs.recordings.value.single().id; until("some", 25000) { rec(r).bytes > 60_000 }; inst.runOnMainSync { Recordings.stop(r) }; until("stopped and kept", 25000) { rec(r).status == "done" }; inst.runOnMainSync { Recordings.remove(ctx, r) }
        Repo.prefs.ownCategories("t1").forEach { Repo.prefs.removeOwnCategory("t1", it.id) }
    }

    @Test fun o_firetv_install() {
        // The key and signature have to be what Android's debugging service expects
        val raw = android.util.Base64.decode(String(Adb.publicKey()).substringBefore(' '), 0); val bb = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(524, raw.size); assertEquals(64, bb.getInt(0)); assertEquals(65537, bb.getInt(520)); assertEquals("n0inv", -1, bb.getInt(4) * bb.getInt(8))
        val n = java.math.BigInteger(1, raw.copyOfRange(8, 264).reversedArray()); val token = ByteArray(20) { it.toByte() }
        val plain = java.math.BigInteger(1, Adb.sign(token)).modPow(java.math.BigInteger.valueOf(65537), n).toByteArray(); assertTrue(plain.copyOfRange(plain.size - 20, plain.size).contentEquals(token)); assertEquals(1, plain[0].toInt())
        assertFalse("not in this build", Updates.canSelfUpdate(ctx))
        // This device's own debugging service stands in for a Fire TV
        val adb = runCatching { Adb("127.0.0.1", onAsk = { println("ADB asked") }) }.onFailure { println("ADB no connection: $it") }.getOrNull()
        println("ADB connected=${adb != null}")
        adb?.use {
            assertEquals("hello", it.run("shell:echo hello"))
            // Any small built-in app will do: putting the same version back changes nothing
            val apk = it.run("shell:pm list packages -s -f").lines().filter { l -> "/app/" in l && "priv-app" !in l && ".shell" !in l }
                .map { l -> File(l.removePrefix("package:").substringBeforeLast('=')) }.filter { f -> f.canRead() && f.length() in 10_000..5_000_000 }.minBy { f -> f.length() }; var p = 0f; println("ADB using $apk")
            it.install(apk) { x -> p = x }; assertEquals(1f, p); println("ADB installed ${apk.length()} bytes")
            val junk = File(ctx.cacheDir, "junk.apk").apply { writeBytes(ByteArray(100_000)) }; try { it.install(junk) { }; fail("junk installed") } catch (e: java.io.IOException) { println("ADB junk: ${e.message}") }
        }
        home(); desc("Settings")!!.click(); tap("Install on a Fire TV"); see("Do this once"); shot("70_firetv")
    }

    @Test fun j_fold() {
        d.executeShellCommand("wm size 2076x2152"); d.executeShellCommand("wm density 390"); Thread.sleep(3000)
        try {
            home(); shot("23_fold_home"); tap("LIVE TV"); tap("Sports"); see("Hockey Channel 1"); shot("24_fold_guide"); tap("Hockey Channel 2")
            until("playing") { Watching.playing }; see("Presets")
            if (desc("Pause", 800) == null) d.click(d.displayWidth / 4, d.displayHeight / 3); shot("25_fold_player")
            Repo.prefs.saveMulti("t1", MultiSetup(listOf(Preset("1", "Hockey Channel 1"), Preset("2", "Hockey Channel 2"), Preset("3", "Hockey Channel 3")), big = 0)); d.pressBack(); home(); tap("LIVE TV"); tap("Multiscreen"); tapExact("Watch 3"); until("fold multi") { Watching.playing }; Thread.sleep(2500); shot("26_fold_multi")
        } finally { d.pressBack(); d.executeShellCommand("wm size reset"); d.executeShellCommand("wm density reset") }
    }

    private fun get(path: String): String = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8765$path").build()).execute().use { it.body!!.string() }
}
