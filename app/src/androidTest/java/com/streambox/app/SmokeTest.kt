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
        }
    }

    fun shot(n: String) { val f = File(ctx.filesDir, "shots"); f.mkdirs(); Thread.sleep(700); d.takeScreenshot(File(f, "$n.png")) }
    fun home() {
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        see("LIVE TV")
    }
    fun see(t: String, ms: Long = 15000): UiObject2 = d.wait(Until.findObject(By.textContains(t)), ms) ?: fail2("text \"$t\" not found")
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
        assertEquals(23, Updates.buildNumber("build-23")); assertNull(Updates.buildNumber("v1"))
        for (bad in listOf("", "{}", "[1]", "{\"app\":\"other\"}", "{\"app\":\"streambox\",\"strings\":{\"profiles\":\"junk\"}}"))
            try { Backup.parse(bad); fail("accepted: $bad") } catch (e: java.io.IOException) { }
    }

    @Test fun b_home_and_search() {
        home(); see("is out", 20000); shot("01_home")
        tap("Later"); until("notice gone", 5000) { d.findObject(By.textContains("is out")) == null }
        until("guide saved", 60000) { GuideCache.ageHours(ctx, "t1") != null || run { if (Alerts.canNotify(ctx)) Alerts.scanNow(ctx, true); Thread.sleep(5000); false } }
        tap("Search everything"); shot("02_search_empty"); type("hockey")
        see("On TV", 20000); see("Channels"); shot("03_search_results")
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
        see("Resumed at", 10000); shot("08_resumed"); d.pressBack(); until("stopped on Back", 5000) { !Watching.playing }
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

    @Test fun j_fold() {
        d.executeShellCommand("wm size 2076x2152"); d.executeShellCommand("wm density 390"); Thread.sleep(3000)
        try {
            home(); shot("23_fold_home"); tap("LIVE TV"); tap("Sports"); see("Hockey Channel 1"); shot("24_fold_guide"); tap("Hockey Channel 2")
            until("playing") { Watching.playing }; see("Presets")
            if (desc("Pause", 800) == null) d.click(d.displayWidth / 4, d.displayHeight / 3); shot("25_fold_player")
        } finally { d.pressBack(); d.executeShellCommand("wm size reset"); d.executeShellCommand("wm density reset") }
    }

    private fun get(path: String): String = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://10.0.2.2:8765$path").build()).execute().use { it.body!!.string() }
}
