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
        @BeforeClass @JvmStatic fun setup() { Configurator.getInstance().waitForIdleTimeout = 0; Repo.prefs.miniPlayer = false }
        const val UP = KeyEvent.KEYCODE_DPAD_UP; const val DOWN = KeyEvent.KEYCODE_DPAD_DOWN
        const val LEFT = KeyEvent.KEYCODE_DPAD_LEFT; const val RIGHT = KeyEvent.KEYCODE_DPAD_RIGHT
        const val OK = KeyEvent.KEYCODE_DPAD_CENTER; const val BACK = KeyEvent.KEYCODE_BACK
    }

    fun stream(id: String, name: String) = LiveStream(id, 1, name, null, null, null, false, 0, 0)
    fun shot(n: String) { val f = File(ctx.filesDir, "shots"); f.mkdirs(); Thread.sleep(700); d.takeScreenshot(File(f, "$n.png")) }
    fun <T> fail2(m: String): T { println("FAIL $m"); shot("FAIL_" + m.filter { it.isLetterOrDigit() }.take(30)); throw AssertionError(m) }
    /** Forgets what the screen said before: with several videos playing it can miss changes. */
    fun reread() { runCatching { inst.uiAutomation.serviceInfo = inst.uiAutomation.serviceInfo } }
    fun see(t: String, ms: Long = 15000): UiObject2 = d.wait(Until.findObject(By.textContains(t)), ms) ?: run { reread(); d.wait(Until.findObject(By.textContains(t)), 4000) } ?: fail2("text \"$t\" not found")
    fun gone(t: String, ms: Long = 8000) = until("\"$t\" gone", ms) { d.findObject(By.textContains(t)) == null }
    fun until(what: String, ms: Long = 30000, f: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        var n = 0
        while (System.currentTimeMillis() < end) { if (f()) return; Thread.sleep(150); if (++n % 8 == 0) reread() }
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
    fun focus(): Rect? = try { d.findObjects(By.focused(true).pkg("com.streambox.app")).map { it.visibleBounds }.minByOrNull { it.width().toLong() * it.height() } } catch (e: StaleObjectException) { null }
    fun find(t: String): Rect? = try {
        (d.findObject(By.text(t)) ?: d.findObject(By.desc(Pattern.compile(Pattern.quote(t) + ".*"))) ?: d.findObject(By.textContains(t)))?.visibleBounds
    } catch (e: StaleObjectException) { null }
    fun on(t: String): Boolean { val f = focus() ?: return false; val r = find(t) ?: return false; return f.contains(r.centerX(), r.centerY()) && f.height() < d.displayHeight * 0.75 }
    fun expectFocus(t: String, ms: Long = 8000) = until("focus on $t (is ${focus()})", ms) { on(t) }
    /** Walks there with the arrow keys, as a person would, or fails if the remote can't reach it. */
    fun go(t: String, max: Int = 30) {
        for (i in 0..18) { if (find(t) != null) break; if (d.wait(Until.hasObject(By.textContains(t)), if (i == 0) 5000L else 200L) || find(t) != null) break; key(DOWN) } // further down the page
        until("$t on screen", 3000) { find(t) != null }
        var last: Rect? = null; var stuck = 0
        repeat(max) {
            var was = focus(); for (n in 0..12) { Thread.sleep(120); val now = focus(); if (now == was) break; was = now } // let scrolling settle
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
        go("Hockey Channel 3"); shot("t06_list"); hold(OK); see("Your categories"); shot("t06b_menu"); ok("Add to favourites"); until("favourite added", 4000) { "3" in Repo.prefs.favorites("t1", "live") }; gone("Your categories"); Thread.sleep(1500)
        assertNull("holding didn't also play", CastManager.listener)
        key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); until("play/pause removes it", 4000) { "3" !in Repo.prefs.favorites("t1", "live") }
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
        ok("Sleep timer"); see("30 minutes"); shot("t17_sleep"); Thread.sleep(9000); assertTrue("controls wait for the pop-up", c.inControls); ok("30 minutes"); assertNotNull(c.sleepAt); main { c.cancelSleep() }
        gone("30 minutes"); until("the remote is back on the controls (${c.inControls} ${c.overlay})", 4000) { c.inControls && c.overlay && focus() != null && find("● LIVE") != null }; assertEquals("2", c.current?.id)
        go("● LIVE"); main { c.show() }; Thread.sleep(2500); reread(); expectFocus("● LIVE", 4000); ok("Subtitles and audio"); see("Subtitles & audio"); shot("t18_tracks"); key(BACK); gone("Subtitles & audio")
        key(BACK); until("controls hidden", 3000) { !c.overlay }; assertTrue(CastManager.listener === c)
        key(KeyEvent.KEYCODE_MENU); see("Presets"); Thread.sleep(500); shot("t19_presets"); key(OK); see("Preset 1"); ok("Set to Hockey Channel 2")
        until("preset saved", 4000) { Repo.prefs.presets("t1")[0]?.id == "2" }
        Repo.prefs.setPreset("t1", 1, Preset("5", "Hockey Channel 5")); key(BACK); gone("Presets"); key(KeyEvent.KEYCODE_MENU); see("Presets")
        Thread.sleep(1200); fun foc() = d.findObjects(By.focused(true).pkg("com.streambox.app")).map { it.visibleBounds }
        println("PRESETS before ${foc()}"); key(RIGHT); Thread.sleep(600); println("PRESETS after right ${foc()}"); shot("t19b_presets_right")
        key(OK); until("switched", 5000) { c.current?.id == "5" }; hold(OK); see("Clear this preset"); shot("t20_preset_edit"); ok("Clear this preset")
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

    @Test fun g1_search_key_and_back() {
        home(); expectFocus("LIVE TV"); key(KeyEvent.KEYCODE_MENU); (d.wait(Until.findObject(By.clazz("android.widget.EditText")), 8000) ?: fail2("menu opens search")); Thread.sleep(1500); shot("t60_menu_search")
        key(BACK); see("LIVE TV", 5000) // one press leaves an empty search, keyboard open or not
        key(KeyEvent.KEYCODE_MENU); Thread.sleep(1500); type("hockey"); see("On TV", 20000); key(BACK, 1); Thread.sleep(700); shot("t61_after_back"); assertNull("still in search", d.findObject(By.text("LIVE TV")))
        key(BACK); see("LIVE TV", 5000)
        Repo.prefs.liveLayout = "guide"; open("LIVE TV", "NHL Stanley Cup"); see("Columbus Blue Jackets @ Boston Bruins"); shot("t62_games"); Repo.prefs.liveLayout = "list"
        key(KeyEvent.KEYCODE_MENU); (d.wait(Until.findObject(By.clazz("android.widget.EditText")), 8000) ?: fail2("menu from guide")); key(BACK); see("Columbus Blue Jackets")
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

    fun main(f: () -> Unit) = inst.runOnMainSync { f() }
    fun live(i: Int) = PlayItem("live", "$i", "Hockey Channel $i", null, "http://10.0.2.2:8765/live/u/p/$i.m3u8", favType = "live")

    /** The phone's own code talking to this TV over the network. */
    @Test fun j_phone_controls_tv() {
        home(); Repo.prefs.forgetPhones()
        var lost = false; var problem: String? = null
        TvRemote.events = object : TvRemote.Events {
            override fun connected(name: String) {}; override fun lost() { lost = true }
            override fun update(s: LinkStatus) {}; override fun problem(message: String) { problem = message }
        }
        until("link server up", 10000) { runCatching { http("http://127.0.0.1:${TvLink.port}/hello") }.isSuccess }
        assertEquals("not from a web page", 403, http("http://127.0.0.1:${TvLink.port}/hello").first)
        val rq = okhttp3.Request.Builder().url("http://127.0.0.1:${TvLink.port}/status").header("X-Streambox", "1").header("X-Token", "nope").build()
        assertEquals("needs pairing", 401, okhttp3.OkHttpClient().newCall(rq).execute().use { it.code })
        fun <R> net(f: suspend () -> R): R = runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { f() } }
        main { TvRemote.startLooking(ctx) }; val t0 = System.currentTimeMillis(); while (TvRemote.found.isEmpty() && System.currentTimeMillis() - t0 < 12000) Thread.sleep(200)
        println("DISCOVERY found=${TvRemote.found}"); main { TvRemote.stopLooking(ctx) }
        val t = net { TvRemote.findAt("127.0.0.1:${TvLink.port}") }; net { TvRemote.connect(t) }
        see("wants to play things here"); shot("t40_pair_code"); val code = d.findObject(By.text(Pattern.compile("[0-9]{4}"))).text
        val wrong = if (code == "0000") "1111" else "0000"
        try { net { TvRemote.finishPairing(wrong) }; fail("wrong code accepted") } catch (e: TvRefused) { assertEquals(403, e.code) }
        assertNull(TvRemote.tv); net { TvRemote.finishPairing(code) }; assertNotNull(TvRemote.tv); gone("wants to play things here")
        // A second phone with the very same name mustn't push the first one out
        val name = Repo.prefs.linkedPhones.values.first(); Repo.prefs.addPhone("second", name, "other-phone"); assertEquals(2, Repo.prefs.linkedPhones.size); Repo.prefs.addPhone("second-again", name, "other-phone"); assertEquals(2, Repo.prefs.linkedPhones.size)
        fun two(path: String, body: String? = null) = okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://127.0.0.1:${TvLink.port}$path").header("X-Streambox", "1").header("X-Token", "second-again").apply { if (body != null) post(okhttp3.RequestBody.create(null, body)) }.build()).execute().use { it.code to it.body!!.string() }
        main { TvRemote.play("t1", (1..8).map { live(it) }, 3, 0) }
        until("TV plays what the phone chose") { Watching.playing && PlayerController.active?.current?.id == "4" }; assertEquals("same profile found", "t1", PlayerController.active!!.pid)
        until("phone hears it's playing", 6000) { TvRemote.status.playing && TvRemote.status.item?.id == "4" }; shot("t41_from_phone")
        key(DOWN); until("phone follows the TV's remote", 8000) { TvRemote.status.item?.id == "5" }
        until("playing 5") { TvRemote.status.playing }; main { TvRemote.toggle() }; until("paused from the phone", 5000) { PlayerController.active?.isPlaying == false }
        Thread.sleep(1500); assertFalse(TvRemote.status.playing)
        main { TvRemote.play("t1", listOf(PlayItem("movie", "102", "Wizard School 1", null, "http://10.0.2.2:8765/movie/u/p/102.mp4", favType = "movie")), 0, 40_000) }
        until("movie starts where the phone was") { TvRemote.status.playing && TvRemote.status.pos in 40_000..60_000 }
        // Two phones at once: the newest choice plays, and the other phone sees it
        assertEquals(200, two("/play", kotlinx.serialization.json.Json.encodeToString(PlayAsk.serializer(), PlayAsk(77, "t1", p.serverUrl, "u", listOf(live(7)), 0))).first); until("the second phone's choice plays") { PlayerController.active?.current?.id == "7" }; until("the first phone follows", 10000) { TvRemote.status.item?.id == "7" }
        main { TvRemote.play("t1", listOf(PlayItem("movie", "102", "Wizard School 1", null, "http://10.0.2.2:8765/movie/u/p/102.mp4", favType = "movie")), 0, 40_000) }; until("the first takes it back") { TvRemote.status.playing && TvRemote.status.item?.id == "102" }; assertTrue(two("/status").second.contains("Wizard School 1"))
        main { TvRemote.seek(80_000) }; until("seek", 8000) { TvRemote.status.pos in 80_000..95_000 && TvRemote.status.playing }
        main { TvRemote.volume(true) }
        net { TvRemote.multi("t1", MultiSetup(listOf(Preset("1", "Hockey Channel 1"), Preset("2", "Hockey Channel 2")), sound = 1)) }
        until("multiscreen from the phone") { MultiActivity.active?.screens?.count { it.player?.isPlayingNow() == true } == 2 }; shot("t42_multi_from_phone")
        main { TvRemote.play("t1", listOf(live(6)), 0, 0) }; until("back to one picture") { PlayerController.active?.current?.id == "6" && Watching.playing }
        until("multiscreen let go", 8000) { MultiActivity.active == null }
        main { TvRemote.stop() }; until("stopped from the phone", 6000) { PlayerController.active == null }
        until("phone knows", 5000) { TvRemote.status.item == null }; assertNull(problem); assertFalse(lost)
        home(); ok("Settings"); go("Forget phones"); shot("t43_settings_phone"); key(OK); until("phone notices it was forgotten", 8000) { lost }; assertNull(TvRemote.tv)
    }

    @Test fun k_multiscreen() {
        Repo.prefs.saveMulti("t1", MultiSetup())
        home(); open("LIVE TV", "Multiscreen"); see("Tick 2 to 4 channels"); expectFocus("Hockey Channel 1"); ok("Hockey Channel 3"); ok("Hockey Channel 4"); shot("t51_multi_pick"); go("Watch 2"); key(OK)
        until("both playing") { MultiActivity.active?.screens?.let { l -> l.size == 2 && l.all { it.player?.isPlayingNow() == true } } == true }; val c = MultiActivity.active!!; Thread.sleep(1000); key(UP, 2); key(DOWN); shot("t52_multi_two")
        assertEquals(0, c.sound); assertEquals(listOf(true, false), c.hears())
        key(OK); until("sound moves", 4000) { c.sound == 1 }; until("only one with sound", 8000) { c.hears() == listOf(false, true) }; Thread.sleep(700)
        key(OK); see("Watch full screen"); shot("t53_multi_menu"); ok("Choose channels"); see("Tick 2 to 4"); Thread.sleep(800); ok("Hockey Channel 5"); go("Watch 3"); key(OK)
        until("three playing") { c.screens.size == 3 && c.screens.all { it.player?.isPlayingNow() == true } }; shot("t54_multi_three")
        Thread.sleep(1500); key(KeyEvent.KEYCODE_MENU); ok("Choose channels"); see("Tick 2 to 4"); Thread.sleep(800); ok("Hockey Channel 6"); go("Watch 4"); key(OK)
        until("four playing") { c.screens.size == 4 && c.screens.all { it.player?.isPlayingNow() == true } }; shot("t55_multi_four")
        Thread.sleep(1500); hold(OK); ok("Make this one bigger"); until("bigger", 3000) { c.big != null }; Thread.sleep(1000); shot("t56_multi_big")
        hold(OK); ok("Remove this screen"); until("removed", 3000) { c.screens.size == 3 }
        key(OK, 1); if (d.wait(Until.findObject(By.text("Watch full screen")), 1500) == null) key(OK); ok("Open in the normal player")
        until("full screen") { PlayerController.active != null && Watching.playing }; Thread.sleep(2000); key(BACK); until("back in multiscreen") { MultiActivity.active?.screens?.any { it.player?.isPlayingNow() == true } == true }; Thread.sleep(1500)
        key(BACK); until("left", 6000) { MultiActivity.active == null && !Watching.playing }; assertEquals(3, Repo.prefs.multi("t1")!!.channels.size)
        open("Sports"); ok("Hockey Channel 2"); until("playing") { Watching.playing }; val was = ctl().current!!.id; key(OK); ok("Multiscreen"); see("Tick 2 to 4"); Thread.sleep(800); ok(if (was == "3") "Hockey Channel 4" else "Hockey Channel 3"); go("Watch 2"); key(OK); until("from the player") { MultiActivity.active?.screens?.first()?.channel?.id == was }; key(BACK)
    }
    @Test fun k_multiscreen_from_guide() {
        val FF = KeyEvent.KEYCODE_MEDIA_FAST_FORWARD; val RW = KeyEvent.KEYCODE_MEDIA_REWIND
        Repo.prefs.saveMulti("t1", MultiSetup()); Repo.prefs.setMultiCategory("t1", "1"); Repo.prefs.liveLayout = "guide"
        fun saved() = Repo.prefs.multi("t1")!!
        home(); open("LIVE TV", "Sports"); see("Jump to now"); expectFocus("Hockey Channel 1")
        key(FF); see("Where should it go?"); expectFocus("Place 1"); shot("t70_where"); key(OK); see("Added to multiscreen"); shot("t71_added"); ok("Keep looking")
        until("first place", 4000) { saved().channels.map { it?.id } == listOf("1", null) }
        Thread.sleep(800); go("Hockey Channel 2"); key(RW); until("open place", 4000) { saved().channels.map { it?.id } == listOf("1", "2") }; assertTrue(saved().fresh)
        // Something that starts later, on channel 3
        go("Hockey Channel 3"); key(RIGHT, 3, 700); key(RW); until("later", 4000) { saved().next.getOrNull(2)?.channel?.id == "3" }; assertNull(saved().channels[2]); shot("t72_later")
        val x = saved().next[2]!!; assertTrue(x.start > nowSec())
        key(BACK); see("Multiscreen"); ok("Multiscreen")
        until("straight in, two playing") { MultiActivity.active?.screens?.let { l -> l.size == 3 && l.count { it.player?.isPlayingNow() == true } == 2 } == true }; val c = MultiActivity.active!!
        see("Starts at"); Thread.sleep(800); shot("t73_waiting")
        // It starts: the place switches by itself
        main { c.put(2, Preset("3", "Hockey Channel 3"), NextShow(Preset("3", "Hockey Channel 3"), "Soon", nowSec() + 3, nowSec() + 900)) }
        until("switched", 12000) { c.screens[2].channel?.id == "3" && c.screens[2].queue.none { it.title == "Soon" } }; until("three playing") { c.screens.all { it.player?.isPlayingNow() == true } }
        // The guide, with the pictures still playing
        go("Hockey Channel 2"); key(FF); see("Choosing for place 2"); until("remote is in the guide", 8000) { (focus()?.top ?: 0) > d.displayHeight * 0.4 }; Thread.sleep(1500); shot("t74_multi_guide")
        until("still playing", 8000) { c.screens.all { it.player?.isPlayingNow() == true } }
        key(DOWN, 5, 600); key(OK); until("replaced", 6000) { c.screens.map { it.channel?.id } == listOf("1", "6", "3") }; see("Choosing for place 2"); until("plays", 15000) { c.screens.all { it.player?.isPlayingNow() == true } }; shot("t75_replaced")
        key(UP, 1, 700); key(RW, 1, 800); until("four", 6000) { c.screens.map { it.channel?.id } == listOf("1", "6", "3", "5") }
        key(RW, 1, 800); assertEquals(4, c.screens.size); Thread.sleep(1500); shot("t76_four")
        key(UP, 1, 700); key(RW, 1, 800); until("oldest replaced", 6000) { c.screens.map { it.channel?.id } == listOf("4", "6", "3", "5") }
        key(BACK); gone("Choosing for place"); Thread.sleep(800); assertNotNull("remote has something to be on", focus()); shot("t77_closed"); assertNotNull(MultiActivity.active)
        // The queue, with nothing but the remote
        fun queued(): Int { var n = 0; main { n = c.screens.sumOf { it.queue.count { q -> "Junior" in q.title } } }; return n }; val had = queued() // the pretend listings rotate, so another place may hold one already
        key(KeyEvent.KEYCODE_MENU); see("Watch full screen"); ok("Queue"); if (d.wait(Until.findObject(By.textContains("Queue for place")), 2000) != null) ok("Add a program")
        see("Queue a program"); Thread.sleep(900); go("Search programs"); type("world juniors"); see("World Junior"); shot("t78_queue_search"); key(BACK, 1, 800)
        if (d.findObject(By.text("Queue a program")) == null) fail2<Unit>("Back closed the search"); go("Hockey Channel"); key(OK); until("queued with the remote", 6000) { queued() == had + 1 }
        see("Queue for place"); shot("t79_queue"); ok("World Junior"); until("taken off", 5000) { queued() == had }; go("Close"); key(OK); Thread.sleep(800); assertNotNull(focus())
        // OK twice for full size, Back to all of them, which never stopped
        Thread.sleep(600); val players = c.screens.map { it.player }; key(OK, 2, 40); Thread.sleep(900); if (d.hasObject(By.text("Watch full screen"))) { key(BACK, 1, 1200); key(OK, 2, 20) }; until("full size", 4000) { c.fullAt >= 0 && c.sound == c.fullAt }; Thread.sleep(700); shot("t81_full"); val one = c.fullAt; key(RIGHT, 1, 400); key(DOWN, 1, 400); assertEquals(one, c.fullAt); assertNull(d.findObject(By.text("Watch full screen")))
        key(BACK, 1, 800); assertTrue(c.fullAt < 0); assertNotNull(MultiActivity.active); assertEquals(players, c.screens.map { it.player }); until("all still playing", 8000) { c.screens.all { it.player?.isPlayingNow() == true } }; assertNotNull("remote has something to be on", focus()); shot("t82_all")
        key(OK); ok("Watch full screen"); until("from the menu", 4000) { c.fullAt >= 0 }; Thread.sleep(600); key(OK, 2, 40); until("OK twice goes back too", 4000) { c.fullAt < 0 }; Thread.sleep(600)
        // It asks before switching: keep, switch now, and no answer
        fun soon(id: String, t: String, secs: Long) = main { c.put(0, Preset(id, "Hockey Channel $id"), NextShow(Preset(id, "Hockey Channel $id"), t, nowSec() + secs, nowSec() + 3000)) }
        assertEquals("4", c.screens[0].channel!!.id); soon("7", "Overtime", 15); see("Overtime is about to start"); expectFocus("Keep watching"); shot("t80_ask"); key(OK); gone("Overtime is about"); Thread.sleep(14000)
        assertEquals("4", c.screens[0].channel!!.id); assertTrue(c.screens[0].queue.single { it.title == "Overtime" }.hold > nowSec())
        soon("8", "Second", 25); see("Second is about to start"); go("Switch now"); key(OK); until("switched early", 5000) { c.screens[0].channel?.id == "8" && c.screens[0].queue.none { it.title == "Second" || it.title == "Overtime" } }
        soon("7", "Third", 6); see("Third is about to start"); until("switched with no answer", 15000) { c.screens[0].channel?.id == "7" }; gone("Third is about"); Thread.sleep(800); assertNotNull("remote has something to be on", focus()); until("plays", 15000) { c.screens.all { it.player?.isPlayingNow() == true } }
        key(BACK); until("left", 6000) { MultiActivity.active == null }; Repo.prefs.liveLayout = "list"
    }
    /** Subtitles found online, and the remote reaching their options. */
    @Test fun k_subtitles() {
        val s = com.streambox.app.data.Subtitles; val api = s.api; val k = s.key
        try {
            s.api = "http://10.0.2.2:8765/os"; s.key = "test"; Repo.prefs.subsLang = "en"; Repo.prefs.subsShow = true; http("http://10.0.2.2:8765/oslog"); Repo.prefs.clearProgress("t1", "movie", "100")
            home(); main { Foreground.top!!.play("t1", listOf(PlayItem("movie", "100", "Hockey Movie", null, Repo.client("t1")!!.movieUrl("100", "mp4"))), 0) }; until("plays") { PlayerController.active?.isPlaying == true }; val c = PlayerController.active!!
            fun line(): String { var r = ""; main { r = c.subs.text(c.position()) }; return r }
            until("subtitles by themselves") { "File 2, line" in line() }; main { c.hideControls() }; Thread.sleep(800); shot("t88_subtitles")
            main { c.showTracks = true }; until("options") { find("English · from OpenSubtitles") != null }; go("Later"); key(OK, 1, 600); until("half a second") { c.subs.shift == 500L }; shot("t89_sub_options"); go("Off"); key(OK, 1, 600); until("off") { line() == "" }; key(BACK, 1, 800); key(BACK, 2, 800)
        } finally { s.api = api; s.key = k; Repo.prefs.subsShow = true }
        home(); ok("Settings"); go("Find subtitles for movies and shows"); shot("t90_sub_settings"); key(BACK)
    }

    /** Beside the small picture: every other channel with the same game on. */
    @Test fun k_same_game() {
        fun g(t: String) = com.streambox.app.data.gameIn(t)!!
        fun same(a: String, b: String) = com.streambox.app.data.sameGame(g(a), g(b))
        assertEquals(listOf("boston", "bruins") to listOf("chicago", "blackhawks"), g("NHL 02 : Boston Bruins at Chicago Blackhawks — 3:00 PM ET, 01 Jan"))
        val b = "Boston Bruins at Chicago Blackhawks"
        listOf("NHL Hockey : Boston Bruins at Chicago Blackhawks", "Chicago Blackhawks vs. Boston Bruins", "Bruins @ Blackhawks (HD)", "US| NHL: Boston vs Chicago Blackhawks").forEach { assertTrue(it, same(b, it)) }
        listOf("Boston Celtics at Chicago Bulls", "Boston Bruins at Chicago Wolves", "Boston at Chicago", "Florida Panthers at Nashville Predators").forEach { assertFalse(it, same(b, it)) }
        assertTrue(same("NY Rangers at LA Kings", "New York Rangers at Los Angeles Kings")); assertFalse(same("Carolina Panthers at New York Jets", "Florida Panthers at Winnipeg Jets")); assertFalse(same("Manchester United vs Leeds United", "Newcastle United vs West Ham United")); assertNull(com.streambox.app.data.gameIn("The Office"))
        assertEquals(b, com.streambox.app.data.channelEvent("NHL 02 : Boston Bruins at Chicago Blackhawks — 3:00 PM ET, 01 Jan", 1798833600L)?.title)
        Repo.prefs.miniPlayer = true; Repo.prefs.liveLayout = "list"
        try {
            home(); com.streambox.app.data.Alerts.scanNow(ctx, guide = true); until("guide", 60000) { com.streambox.app.data.GuideCache.ageHours(ctx, "t1") != null }
            val names = kotlinx.coroutines.runBlocking { com.streambox.app.data.SameShow.find(ctx, "t1", "22", "NHL 03 : Utah Mammoth @ Vancouver Canucks") }!!; println("SAME ${names.map { it.name }}"); assertEquals(3, names.size); assertEquals("22", names.last().id)
            open("LIVE TV", "NHL Stanley Cup"); ok("NHL 03"); until("plays") { PlayerController.active?.isPlaying == true }; val c = PlayerController.active!!; Thread.sleep(6000); key(BACK); until("small window") { Mini.single === c }; see("On 3 channels"); shot("t85_same_game")
            // its name can be above the list too, as the title
            fun row() = until("on the first in the list (${focus()})", 12000) { val f = focus(); if (f == null) reread(); f != null && runCatching { d.findObjects(By.text(names[0].name)).any { f.contains(it.visibleBounds.centerX(), it.visibleBounds.centerY()) } }.getOrDefault(false) }
            go("Full screen"); println("SAME full ${focus()} first ${find(names[0].name)}"); key(DOWN, 1, 600); println("SAME down ${focus()}"); row(); shot("t86_same_focus"); key(OK); until("switched here") { c.current?.id == names[0].id && c.isPlaying }; assertTrue("still the small picture", Mini.single === c); Thread.sleep(1500); row(); see("On 3 channels"); shot("t87_same_switched")
            key(DOWN, 3, 500); expectFocus("Stop and disconnect", 10000); go("Full screen"); key(UP, 1, 500); expectFocus("Stop and disconnect", 10000)
            key(OK); until("stopped", 6000) { !Mini.on && PlayerController.active == null }
        } finally { main { Mini.stop() }; Repo.prefs.miniPlayer = false }
    }

    /** The Weak Wi-Fi switch, and four pictures with it on: a stick keeps those in memory only. */
    @Test fun k_weak_wifi() {
        fun get(path: String) = http("http://10.0.2.2:8765$path").second
        fun num(f: () -> Long): Long { var r = 0L; main { r = f() }; return r }
        val fmt = Repo.prefs.liveFormat; Repo.prefs.liveFormat = "m3u8"
        try {
            home(); ok("Settings"); go("Weak Wi-Fi"); shot("t97_weak_setting"); key(OK); until("on", 3000) { Repo.prefs.weakWifi }
            home(); main { MultiActivity.open(Foreground.top!!, "t1", MultiSetup(listOf("1", "2").map { Preset(it, "Hockey Channel $it") })) }; until("two") { MultiActivity.active?.screens?.all { it.player?.isPlayingNow() == true } == true }; val m = MultiActivity.active!!
            until("something in hand") { m.screens.all { x -> num { x.live!!.ahead() } > 9_000 } }; Thread.sleep(8000)
            get("/weak?stall=6"); val a = m.screens.map { x -> num { x.live!!.position() } }; Thread.sleep(5500); val b = m.screens.map { x -> num { x.live!!.position() } }; println("WEAK TV moved ${b.zip(a).map { it.first - it.second }}"); assertTrue("rode it out", b.zip(a).all { it.first - it.second > 4000 }); shot("t98_weak_multi")
            Thread.sleep(12000); assertTrue(m.screens.all { it.error == null && it.player?.isPlayingNow() == true })
        } finally { get("/weak?stall=0"); Repo.prefs.weakWifi = false; Repo.prefs.liveFormat = fmt; key(BACK); Thread.sleep(500) }
    }

    @Test fun k_live_rewind() {
        val FF = KeyEvent.KEYCODE_MEDIA_FAST_FORWARD; val RW = KeyEvent.KEYCODE_MEDIA_REWIND; val PP = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        fun get(path: String) = http("http://10.0.2.2:8765$path").second
        fun num(f: () -> Long): Long { var r = 0L; main { r = f() }; return r }
        val fmt = Repo.prefs.liveFormat; Repo.prefs.liveFormat = "ts"; Repo.prefs.liveLayout = "list"; Repo.prefs.setMultiCategory("t1", "1"); get("/allts?on=1")
        try {
            home(); open("LIVE TV", "Sports"); ok("Hockey Channel 2"); until("plays") { PlayerController.active?.isPlaying == true }; val c = PlayerController.active!!; Thread.sleep(16000)
            key(PP); until("⏯ pauses", 4000) { !c.isPlaying }; shot("t95_live_paused"); Thread.sleep(3000); key(PP); until("⏯ plays", 6000) { c.isPlaying }
            key(RW); until("⏪ goes back", 6000) { num { c.live.behind() } > 9000 && c.isPlaying }; shot("t96_live_back"); val b = num { c.live.behind() }; key(FF); until("⏩ goes on", 6000) { num { c.live.behind() } < b - 6000 && c.isPlaying }; assertEquals("same channel", "2", c.current?.id)
            key(FF, 4, 150); until("back to live", 6000) { num { c.live.behind() } == 0L && c.isPlaying }; Thread.sleep(9000); key(BACK); until("left", 6000) { PlayerController.active == null }; Thread.sleep(800)
            // In the lists ⏪ still adds to multiscreen
            Repo.prefs.saveMulti("t1", MultiSetup()); go("Hockey Channel 3"); key(RW); until("added", 4000) { Repo.prefs.multi("t1")!!.channels.any { it?.id == "3" } }
            main { MultiActivity.open(Foreground.top!!, "t1", MultiSetup(listOf("1", "2").map { Preset(it, "Hockey Channel $it") })) }; until("two") { MultiActivity.active?.screens?.all { it.player?.isPlayingNow() == true } == true }; val m = MultiActivity.active!!; Thread.sleep(8000); until("remote is on a picture") { focus() != null }
            key(OK, 2, 40); Thread.sleep(900); if (d.hasObject(By.text("Watch full screen"))) { key(BACK, 1, 1200); key(OK, 2, 20) }; until("full size", 4000) { m.fullAt >= 0 }; Thread.sleep(6000); val s = m.screens[m.fullAt]; key(PP); until("⏯ pauses the full-size one", 4000) { !s.playing }; shot("t97_multi_paused"); key(PP); until("plays", 4000) { s.playing }
            key(RW); until("⏪ goes back there too", 6000) { num { s.live!!.behind() } > 5000 }; assertTrue(m.fullAt >= 0); assertNull(d.findObject(By.textContains("Choosing for place"))); shot("t98_multi_back")
            key(BACK); until("all pictures", 4000) { m.fullAt < 0 }; Thread.sleep(700); key(RW); see("Choosing for place"); shot("t99_guide_again"); key(BACK); gone("Choosing for place"); key(BACK); until("closed", 6000) { MultiActivity.active == null }
        } finally { Repo.prefs.liveFormat = fmt; get("/allts") }
    }
    @Test fun k_small_window() {
        Repo.prefs.miniPlayer = true; Repo.prefs.liveLayout = "list"; Repo.prefs.setMultiCategory("t1", "1")
        try {
            home(); open("LIVE TV", "Sports"); ok("Hockey Channel 2"); until("plays") { PlayerController.active?.isPlaying == true }; val c = PlayerController.active!!; Thread.sleep(6000); key(BACK)
            until("small window") { Mini.single === c }; see("Playing now"); Thread.sleep(1500); assertTrue(c.isPlaying); assertNotNull(focus()); shot("t90_small_one")
            ok("Stop and disconnect"); until("stopped", 5000) { !Mini.on && PlayerController.active == null }; gone("Playing now"); Thread.sleep(800); assertNotNull("remote has something to be on", focus())
            main { MultiActivity.open(Foreground.top!!, "t1", MultiSetup(listOf("1", "2", "3", "4").map { Preset(it, "Hockey Channel $it") })) }
            until("four") { MultiActivity.active?.screens?.all { it.player?.isPlayingNow() == true } == true }; val m = MultiActivity.active!!; Thread.sleep(800)
            // Down goes to the lower pictures first, then to the guide
            key(DOWN, 1, 700); assertNull(d.findObject(By.textContains("Choosing for place"))); key(DOWN, 1, 700); see("Choosing for place 3"); until("remote is in the guide", 8000) { (focus()?.top ?: 0) > d.displayHeight * 0.2 }; shot("t91_down_guide"); key(BACK); gone("Choosing for place"); Thread.sleep(700)
            // Swap: choose the other picture
            key(KeyEvent.KEYCODE_MENU); ok("Swap places with another picture"); see("Choose the picture to swap"); shot("t92_swap"); key(UP, 1, 500); key(OK); until("swapped", 4000) { m.screens.map { it.channel?.id } == listOf("3", "2", "1", "4") }; gone("Choose the picture to swap")
            Thread.sleep(700); key(BACK); until("small window with four") { Mini.multi === m }; see("Playing now"); Thread.sleep(1500); until("still playing", 8000) { m.screens.all { it.player?.isPlayingNow() == true } }; shot("t93_small_four")
            ok("Swap pictures"); until("swapped here", 4000) { m.screens.map { it.channel?.id } != listOf("3", "2", "1", "4") }
            ok("Full screen"); until("full size", 8000) { Mini.multi == null && MultiActivity.active === m }; Thread.sleep(1500); until("remote is on a picture") { focus() != null }; key(KeyEvent.KEYCODE_MENU); see("Watch full screen"); ok("Stop all and disconnect"); until("all stopped", 6000) { MultiActivity.active == null && !Mini.on && !Watching.playing }; Thread.sleep(800); assertNotNull(focus())
        } finally { main { Mini.stop() }; Repo.prefs.miniPlayer = false }
    }
    fun androidx.media3.exoplayer.ExoPlayer.isPlayingNow(): Boolean { var r = false; main { r = isPlaying }; return r }
    fun MultiController.hears(): List<Boolean> { var r = emptyList<Boolean>(); main { r = screens.map { it.player?.currentTracks?.isTypeSelected(1) == true } }; return r }

    @Test fun i_settings_profiles() {
        home(); ok("Settings"); go("24-hour clock"); val b = Repo.prefs.use24h; key(OK); until("clock switched", 3000) { Repo.prefs.use24h != b }; key(OK)
        key(DOWN, 8); assertTrue("last option", on("Keep playing when you go back")); key(UP, 1, 500); assertTrue("weak", on("Weak Wi-Fi")); key(UP, 1, 500); assertTrue("update button", on("How to update") || on("Check for updates")); shot("t34_settings_bottom"); key(BACK); ok("Profiles"); see("Test TV"); shot("t35_profiles"); ok("Type it in"); see("Server"); shot("t36_edit")
        key(BACK); if (d.findObject(By.textContains("Server")) != null) key(BACK); see("Test TV")
        home(); ok("More"); see("Account info"); ok("Account info"); see("Connections"); shot("t37_account"); key(BACK); gone("Connections:"); ok("Replay"); see("No catch-up")
    }
}
