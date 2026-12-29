package com.streambox.app

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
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
import kotlin.math.abs

/** The whole app driven with nothing but a TV remote's buttons: no taps anywhere. */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class TvTest {
    companion object {
        val inst = InstrumentationRegistry.getInstrumentation()
        val d: UiDevice = UiDevice.getInstance(inst)
        val ctx = inst.targetContext
        val p = Profile(id = "t1", name = "Test TV", serverUrl = "http://10.0.2.2:8765", username = "u", password = "p", isDefault = true)
        @BeforeClass @JvmStatic fun setup() { Configurator.getInstance().waitForIdleTimeout = 0 }
        const val UP = KeyEvent.KEYCODE_DPAD_UP; const val DOWN = KeyEvent.KEYCODE_DPAD_DOWN
        const val LEFT = KeyEvent.KEYCODE_DPAD_LEFT; const val RIGHT = KeyEvent.KEYCODE_DPAD_RIGHT
        const val OK = KeyEvent.KEYCODE_DPAD_CENTER; const val BACK = KeyEvent.KEYCODE_BACK
    }

    fun stream(id: String, name: String) = LiveStream(id, 1, name, null, null, null, false, 0, 0)
    fun shot(n: String) { val f = File(ctx.filesDir, "shots"); f.mkdirs(); Thread.sleep(700); d.takeScreenshot(File(f, "$n.png")) }
    fun <T> fail2(m: String): T { println("FAIL $m"); shot("FAIL_" + m.filter { it.isLetterOrDigit() }.take(30)); throw AssertionError(m) }
    fun see(t: String, ms: Long = 15000): UiObject2 = d.wait(Until.findObject(By.textContains(t)), ms) ?: fail2("text \"$t\" not found")
    fun gone(t: String, ms: Long = 8000) = until("\"$t\" gone", ms) { d.findObject(By.textContains(t)) == null }
    fun until(what: String, ms: Long = 30000, f: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (f()) return; Thread.sleep(150) }
        fail2<Unit>("timed out: $what")
    }
    fun key(k: Int, times: Int = 1, gap: Long = 250) = repeat(times) { d.pressKeyCode(k); Thread.sleep(gap) }
    fun hold(k: Int, ms: Long = 900) {
        val t = SystemClock.uptimeMillis(); var n = 0
        fun send(a: Int, r: Int, flags: Int = 0) = inst.uiAutomation.injectInputEvent(
            KeyEvent(t, SystemClock.uptimeMillis(), a, k, r, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD), true)
        send(KeyEvent.ACTION_DOWN, 0); Thread.sleep(400)
        while (SystemClock.uptimeMillis() - t < ms) { n++; send(KeyEvent.ACTION_DOWN, n); Thread.sleep(50) }
        send(KeyEvent.ACTION_UP, 0); Thread.sleep(300)
    }
    /** Bounds of whatever has the remote's focus. */
    fun focus(): Rect? = try { d.findObjects(By.focused(true)).map { it.visibleBounds }.minByOrNull { it.width().toLong() * it.height() } } catch (e: StaleObjectException) { null }
    fun find(t: String): Rect? = try {
        (d.findObject(By.text(t)) ?: d.findObject(By.desc(Pattern.compile(Pattern.quote(t) + ".*"))) ?: d.findObject(By.textContains(t)))?.visibleBounds
    } catch (e: StaleObjectException) { null }
    fun on(t: String): Boolean { val f = focus() ?: return false; val r = find(t) ?: return false; return f.contains(r.centerX(), r.centerY()) && f.height() < d.displayHeight * 0.75 }
    fun expectFocus(t: String, ms: Long = 8000) = until("focus on $t (is ${focus()})", ms) { on(t) }
    /** Walks there with the arrow keys, as a person would, or fails if the remote can't reach it. */
    fun go(t: String, max: Int = 30) {
        for (i in 0..18) { if (d.wait(Until.hasObject(By.textContains(t)), if (i == 0) 5000L else 200L) || find(t) != null) break; key(DOWN) } // further down the page
        until("$t on screen", 3000) { find(t) != null }
        var last: Rect? = null; var stuck = 0
        repeat(max) {
            if (on(t)) return
            val f = focus(); val r = find(t)
            if (f == null || r == null) { key(DOWN); return@repeat }
            val dx = r.centerX() - f.centerX(); val dy = r.centerY() - f.centerY()
            val vertical = if (r.top < f.bottom && r.bottom > f.top) false else if (r.left < f.right && r.right > f.left) true else abs(dy) >= 20
            val alt = stuck % 2 == 1
            if (vertical != alt) key(if (dy > 0) DOWN else UP) else key(if (dx > 0) RIGHT else LEFT)
            stuck = if (f == last) stuck + 1 else 0; last = f
        }
        if (!on(t)) fail2<Unit>("remote can't reach $t from ${focus()}")
    }
    fun ok(t: String) { go(t); key(OK) }
    fun open(vararg route: String) = route.forEach { ok(it) }
    fun home() {
        if (Repo.prefs.profiles.value.none { it.id == "t1" }) Repo.prefs.upsert(p)
        if (Repo.prefs.defaultProfile()?.id != "t1") Repo.prefs.upsert(p.copy(isDefault = true)).also { Repo.prefs.profiles.value.filter { it.id != "t1" }.forEach { o -> Repo.prefs.upsert(o.copy(isDefault = false)) } }
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        see("LIVE TV", 25000)
    }
    fun ctl(): PlayerController { until("player") { CastManager.listener != null }; return CastManager.listener as PlayerController }
    fun type(s: String) { (d.wait(Until.findObject(By.clazz("android.widget.EditText")), 8000) ?: fail2("no text box")).text = s; Thread.sleep(500) }
    fun http(url: String, form: Map<String, String>? = null): Pair<Int, String> {
        val rq = okhttp3.Request.Builder().url(url)
        if (form != null) rq.post(okhttp3.FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build())
        return okhttp3.OkHttpClient().newCall(rq.build()).execute().use { it.code to it.body!!.string() }
    }
    fun setupUrl(): Pair<String, String> { // address and code, read off the screen
        val url = see("http://").text; val code = d.findObjects(By.text(Pattern.compile("[A-Z2-9]{6}"))).first().text
        return url to code
    }

    @Test fun a_first_run_from_phone_browser() {
        assertTrue("detected as a TV", Tv.on)
        val i = ctx.packageManager.getLeanbackLaunchIntentForPackage(ctx.packageName); assertNotNull("TV launcher entry", i)
        ctx.startActivity(i!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        see("Welcome to Streambox", 40000); expectFocus("Set up from your phone"); shot("t01_welcome"); key(OK)
        val (url, code) = setupUrl(); shot("t02_code")
        assertEquals(403, http("$url/?k=AAAAAA").first); assertEquals(404, http("$url/other?k=$code").first)
        val page = http("$url/?k=$code"); assertEquals(200, page.first); assertTrue(page.second.contains("streambox://send?to="))
        assertEquals(403, http("$url/login?k=AAAAAA", mapOf("server" to "x", "user" to "u", "pass" to "p")).first)
        assertEquals(400, http("$url/login?k=$code", mapOf("server" to "http://10.0.2.2:1", "user" to "u", "pass" to "p")).first)
        assertTrue(Repo.prefs.profiles.value.isEmpty())
        val r = http("$url/login?k=$code", mapOf("name" to "Living <room>", "server" to "http://10.0.2.2:8765", "user" to "u", "pass" to "p"))
        assertEquals(r.second, 200, r.first)
        see("LIVE TV", 25000); expectFocus("LIVE TV"); shot("t03_home")
        assertEquals("Living <room>", Repo.prefs.profiles.value.single().name)
    }

    @Test fun b_send_from_phone_app() {
        home(); open("Settings"); see("Your phone"); shot("t04_settings"); ok("Set up from your phone")
        val (url, code) = setupUrl(); val host = url.removePrefix("http://")
        assertNull("not a home address", SendTarget.parse("8.8.8.8:80", code)); assertNull(SendTarget.parse("example.com:80", code))
        Repo.prefs.delete(Repo.prefs.profiles.value.first { it.name.startsWith("Living") }.id)
        runBlocking { SendTarget.parse(host, code)!!.send() }
        see("Use your phone's setup?"); shot("t05_replace"); ok("Replace"); see("LIVE TV", 25000)
        assertEquals(listOf("t1"), Repo.prefs.profiles.value.map { it.id })
        assertTrue("closed", runCatching { http("$url/?k=$code") }.getOrNull()?.first != 200)
    }

    @Test fun c_browse_live() {
        Repo.prefs.liveLayout = "list"
        home(); expectFocus("LIVE TV"); key(OK); see("Sports"); ok("Sports"); expectFocus("Hockey Channel 1")
        go("Hockey Channel 3"); shot("t06_list"); hold(OK); until("favourite added", 4000) { "3" in Repo.prefs.favorites("t1", "live") }
        assertNull("holding didn't also play", CastManager.listener)
        key(KeyEvent.KEYCODE_MENU); until("menu button removes it", 4000) { "3" !in Repo.prefs.favorites("t1", "live") }
        key(OK); until("playing") { Watching.playing }; key(BACK); expectFocus("Hockey Channel 3"); shot("t07_back_on_channel")
        key(BACK); expectFocus("Sports"); key(BACK); expectFocus("LIVE TV")
    }

    @Test fun d_guide() {
        Repo.prefs.liveLayout = "guide"
        home(); open("LIVE TV", "Sports"); expectFocus("Hockey Channel 1"); see("The Office", 25000); shot("t08_guide")
        key(RIGHT); shot("t09_guide_now"); key(DOWN, 2); shot("t09_guide_moved"); key(RIGHT, 3); Thread.sleep(500); shot("t10_guide_later")
        hold(OK); until("alert saved from the guide", 4000) { Repo.prefs.eventAlerts.value.isNotEmpty() }
        key(OK); Thread.sleep(800); shot("t11_guide_detail"); key(BACK); key(LEFT, 6); shot("t12_guide_back_left")
        Repo.prefs.eventAlerts.value.forEach { e -> AlertAlarms.toggleEvent(ctx, "t1", stream(e.channels[0].streamId, "x"), EpgEntry(e.title, "", e.start, e.end)) }
    }

    @Test fun e_live_player() {
        Repo.prefs.liveLayout = "list"
        home(); open("LIVE TV", "Sports", "Hockey Channel 2"); until("playing") { Watching.playing }; val c = ctl()
        shot("t13_banner"); assertFalse(c.inControls)
        key(DOWN); assertEquals("Hockey Channel 3", c.current!!.name); key(UP, 2); assertEquals("Hockey Channel 1", c.current!!.name)
        until("playing 1") { Watching.playing }; key(DOWN); until("playing 2") { Watching.playing }
        until("banner hides", 12000) { !c.overlay }
        key(OK); assertTrue(c.inControls); expectFocus("Pause"); shot("t14_controls"); key(OK); until("paused", 4000) { !c.isPlaying }; key(OK); until("on again") { c.isPlaying }
        ok("Programme guide"); see("ON NOW"); shot("t15_dialog_guide"); key(DOWN, 5); shot("t16_dialog_scrolled"); key(BACK); gone("ON NOW")
        assertTrue("still in the player", CastManager.listener === c)
        ok("Add to favourites"); until("favourite", 4000) { "2" in Repo.prefs.favorites("t1", "live") }; key(OK)
        ok("Sleep timer"); see("30 minutes"); shot("t17_sleep"); Thread.sleep(9000); assertTrue("controls wait for the pop-up", c.inControls); ok("30 minutes"); assertNotNull(c.sleepAt); c.cancelSleep()
        ok("Subtitles and audio"); see("No subtitles"); shot("t18_tracks"); key(BACK); gone("No subtitles")
        key(BACK); until("controls hidden", 3000) { !c.overlay }; assertTrue(CastManager.listener === c)
        key(KeyEvent.KEYCODE_MENU); see("Presets"); Thread.sleep(500); shot("t19_presets"); key(OK); see("Preset 1"); ok("Set to Hockey Channel 2")
        until("preset saved", 4000) { Repo.prefs.presets("t1")[0]?.id == "2" }
        Repo.prefs.setPreset("t1", 1, Preset("5", "Hockey Channel 5")); key(BACK); gone("Presets"); key(KeyEvent.KEYCODE_MENU); see("Presets")
        go("2 · Hockey Channel 5"); key(OK); until("switched", 5000) { c.current?.id == "5" }; hold(OK); see("Clear this preset"); shot("t20_preset_edit"); ok("Clear this preset")
        until("cleared", 4000) { Repo.prefs.presets("t1")[1] == null }
        key(BACK); gone("Presets"); key(BACK); until("left", 5000) { CastManager.listener == null }; expectFocus("Hockey Channel 2")
    }

    @Test fun f_search_and_movie() {
        home(); ok("Search everything"); type("hockey"); see("On TV", 20000); shot("t21_search"); key(BACK); Thread.sleep(500)
        if (d.findObject(By.textContains("LIVE TV")) != null) { ok("Search everything"); type("hockey"); see("On TV", 20000); key(KeyEvent.KEYCODE_ENTER) }
        ok("Hockey Movie"); see("A film."); shot("t22_movie"); expectFocus("Play"); key(OK)
        until("streaming") { Watching.playing }; val c = ctl()
        until("hidden", 12000) { !c.overlay }
        val at = c.let { var p = 0L; inst.runOnMainSync { p = it.position() }; p }
        key(RIGHT, 5); shot("t23_skipping"); until("skipped 50 s", 6000) { var p = 0L; inst.runOnMainSync { p = c.position() }; p in at + 48_000..at + 62_000 }
        until("playing after skip") { Watching.playing }
        key(OK); expectFocus("Pause"); key(UP); key(LEFT, 2); shot("t24_seekbar"); until("seek bar skips back", 6000) { var p = 0L; inst.runOnMainSync { p = c.position() }; p < at + 45_000 }
        key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); until("paused", 4000) { !c.isPlaying }; key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); until("plays", 8000) { c.isPlaying }
        key(BACK); assertNotNull(CastManager.listener); key(BACK); until("left", 5000) { CastManager.listener == null }
        see("Resume"); assertTrue(Repo.prefs.progressFor("t1", "movie", "100")!!.pos > 20_000)
        key(BACK); Thread.sleep(800); shot("t25_back_to_results"); home(); see("Continue watching"); shot("t26_home_continue")
        go("Hockey Movie"); hold(OK); see("Remove Hockey Movie?"); ok("Remove"); gone("Continue watching")
    }

    @Test fun g_series_downloads() {
        home(); open("SERIES", "All"); ok("Hockey Stories"); see("Part 1"); shot("t27_series"); go("Part 2"); shot("t28_episode"); key(RIGHT); key(OK)
        until("download queued", 5000) { Repo.prefs.downloads.value.isNotEmpty() }; go("Season 2"); key(OK); see("Part 1")
        go("Part 3"); key(DOWN, 3); shot("t29_series_text")
        until("downloaded", 60000) { Repo.prefs.downloads.value.single().status == "done" }
        home(); ok("Downloads"); see("Ready"); expectFocus("Hockey Stories"); shot("t30_downloads"); go("Delete download"); key(OK); see("No downloads")
    }

    @Test fun h_alerts() {
        home(); ok("Watch alerts"); see("Add topic"); ok("Add topic"); see("Leagues"); shot("t31_add_topic"); key(BACK); if (d.findObject(By.text("Leagues & events")) != null) key(BACK)
        Repo.prefs.addTopic(Topic(label = "Vancouver Canucks", query = "x")); see("Vancouver Canucks"); shot("t32_alerts")
        go("Vancouver Canucks"); key(OK); until("switched off", 4000) { !Repo.prefs.topics.value.single().enabled }
        ok("Remove Vancouver"); until("removed", 4000) { Repo.prefs.topics.value.isEmpty() }
        val now = nowSec(); AlertAlarms.toggleEvent(ctx, "t1", stream("4", "Hockey Channel 4"), EpgEntry("Big Game", "", now + 600, now + 7200))
        see("Starts in", 40000); shot("t33_popup"); ok("Watch"); until("plays it") { Watching.playing }; assertEquals("4", ctl().current!!.id); key(BACK)
    }

    @Test fun i_settings_profiles() {
        home(); ok("Settings"); go("24-hour clock"); val b = Repo.prefs.use24h; key(OK); until("clock switched", 3000) { Repo.prefs.use24h != b }; key(OK)
        key(DOWN, 6); assertTrue("update button", on("How to update") || on("Check for updates")); shot("t34_settings_bottom"); key(BACK); ok("Profiles"); see("Test TV"); shot("t35_profiles"); ok("Type it in"); see("Server"); shot("t36_edit")
        key(BACK); if (d.findObject(By.textContains("Server")) != null) key(BACK); see("Test TV")
        home(); ok("More"); see("Account info"); ok("Account info"); see("Connections"); shot("t37_account"); key(BACK); gone("Connections:"); ok("Replay"); see("No catch-up")
    }
}
