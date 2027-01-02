package com.streambox.app.player

import android.content.Context
import android.view.accessibility.CaptioningManager
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.streambox.app.data.Repo
import com.streambox.app.data.SubsFile
import com.streambox.app.data.SubsFor
import com.streambox.app.data.Subtitles
import com.streambox.app.data.subsFor
import com.streambox.app.ui.Pal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

/**
 * Subtitles found online for the movie or episode that's playing. They're drawn over the picture rather than
 * given to the player, which would have to open the movie again to take them, and which can't shift their timing.
 */
@OptIn(UnstableApi::class)
class PlayerSubs(private val c: PlayerController, private val scope: CoroutineScope) {
    private val prefs get() = Repo.prefs
    private var job: Job? = null
    private var item: PlayItem? = null
    private var target: File? = null

    var file by mutableStateOf<SubsFile?>(null); private set
    /** What to say about them under Subtitles & audio. */
    var note by mutableStateOf<String?>(null); private set
    var busy by mutableStateOf(false); private set
    /** They're the ones showing, rather than some in the movie itself. */
    var on by mutableStateOf(false); private set
    var shift by mutableLongStateOf(0L); private set
    val lang get() = prefs.subsLang
    /** Recordings of live channels have none to find. */
    val fits get() = item != null

    fun text(pos: Long): String = if (on) file?.at(pos - shift).orEmpty() else ""

    private fun clear() { job?.cancel(); file = null; note = null; busy = false; on = false; shift = 0; item = null; target = null }

    fun load(i: PlayItem, pid: String) {
        clear()
        c.player.trackSelectionParameters = c.player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setPreferredTextLanguage(lang.substringBefore('-').ifEmpty { null }.takeIf { prefs.subsShow }).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
        if (c.casting || !i.resumable || i.kind == "local" && prefs.download(i.id) == null) return
        item = i
        if (lang.isEmpty()) return
        target = if (i.kind == "local") Subtitles.besides(prefs.download(i.id)!!.path, lang) else Subtitles.forStream(Repo.app, pid, i.kind, i.id, lang)
        job = scope.launch {
            // The movie may have its own. That's known once it has opened.
            while (c.player.playbackState != Player.STATE_READY) delay(200)
            if (own()) return@launch
            if (target?.exists() == true) use(prefs.subsShow)
            else if (prefs.subsShow) get(pid, false)
        }
    }

    private fun own() = c.player.currentTracks.groups.any { g ->
        g.type == C.TRACK_TYPE_TEXT && (0 until g.length).any { g.isTrackSupported(it) && g.getTrackFormat(it).language?.let { l -> Locale.forLanguageTag(l).language } == lang.substringBefore('-') }
    }

    private fun use(show: Boolean) {
        val f = target?.let { SubsFile.read(it) } ?: return
        file = f; shift = f.shift; note = null
        if (show) turnOn()
    }

    private suspend fun what(i: PlayItem, pid: String): SubsFor {
        if (i.kind == "local") return prefs.download(i.id)!!.let { subsFor(it.name, it.tmdb) }
        val client = Repo.client(pid)
        if (i.kind == "movie") {
            val info = runCatching { client?.vodInfo(i.id) }.getOrNull()
            return subsFor(i.name, info?.tmdb).let { it.copy(year = it.year ?: info?.releaseDate?.take(4)?.toIntOrNull()) }
        }
        val info = i.seriesId?.let { runCatching { client?.seriesInfo(it) }.getOrNull() }
        val e = info?.seasons?.values?.flatten()?.firstOrNull { it.id == i.id }
        val said = Regex("^S(\\d+) E(\\d+)").find(i.name)?.groupValues
        return subsFor(info?.name?.ifBlank { null } ?: i.subtitle ?: i.name, info?.tmdb).copy(season = e?.season ?: said?.get(1)?.toInt(), episode = e?.num ?: said?.get(2)?.toInt())
    }

    private suspend fun get(pid: String, another: Boolean) {
        val i = item ?: return; val to = target ?: return
        busy = true; note = if (another) "Looking for another version…" else "Looking for subtitles…"
        try {
            val w = what(i, pid)
            if (i.kind == "episode" && w.episode == null) { note = "No ${Subtitles.nameOf(lang)} subtitles were found"; return }
            val video = if (i.kind == "local") prefs.download(i.id)?.let { File(it.path) } else null
            if (Subtitles.fetch(w, lang, to, another, video)) use(true) else note = "No ${Subtitles.nameOf(lang)} subtitles were found"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Subtitles.Trouble) {
            note = e.message
        } catch (e: Exception) {
            note = "Couldn't reach OpenSubtitles"
        } finally {
            busy = false
        }
    }

    /** Shows these instead of any in the movie, finding them first if need be. */
    fun choose(pid: String) {
        prefs.subsShow = true
        if (file != null) turnOn() else if (!busy) job = scope.launch { get(pid, false) }
    }
    fun another(pid: String) { if (!busy) job = scope.launch { get(pid, true) } }

    private fun turnOn() {
        on = true
        c.player.trackSelectionParameters = c.player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    }

    /** Off, or [show] some in the movie itself. */
    fun turnOff(show: Boolean) { on = false; prefs.subsShow = show }

    fun later(ms: Long) { shift = (shift + ms).coerceIn(-600_000, 600_000); file?.shift = shift }
}

/** The words, over the bottom of the picture. */
@Composable
fun SubsOver(c: PlayerController, modifier: Modifier = Modifier) {
    if (!c.subs.on || c.casting) return
    var text by remember { mutableStateOf("") }
    LaunchedEffect(c) { while (true) { text = c.subs.text(c.position()); delay(80) } }
    if (text.isEmpty()) return
    val ctx = LocalContext.current
    val scale = remember { (ctx.getSystemService(Context.CAPTIONING_SERVICE) as? CaptioningManager)?.fontScale ?: 1f }
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val size = with(LocalDensity.current) { (minOf(maxHeight, maxWidth * 9f / 16f) * 0.062f).coerceAtLeast(9.dp).toSp() } * scale
        // Above the buttons while they're up
        Text(
            text, color = Color.White, fontSize = size, lineHeight = size * 1.25f, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center,
            style = TextStyle(shadow = Shadow(Color.Black, Offset(0f, 2f), 8f)),
            modifier = Modifier.padding(bottom = if (c.overlay) minOf(150.dp, maxHeight * 0.4f) else maxHeight * 0.05f).widthIn(max = maxWidth * 0.86f),
        )
    }
}

/** Under Subtitles & audio, for the ones found online. */
@Composable
fun SubsOptions(c: PlayerController) {
    val s = c.subs
    if (!s.fits || c.casting) return
    if (s.lang.isEmpty()) { Text("Choose a language under Settings to have subtitles found for you.", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 6.dp)); return }
    TrackOption("${Subtitles.nameOf(s.lang)} · ${if (s.file != null) "from OpenSubtitles" else "find online"}", s.on) { s.choose(c.pid) }
    s.note?.let { Text(it, color = if (s.busy) Pal.Muted else Pal.Yellow, fontSize = 14.sp, modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 6.dp)) }
    if (!s.on) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { s.later(-500) }) { Text("Earlier", color = Pal.Blue) }
        Text(if (s.shift == 0L) "Timing" else String.format(Locale.ROOT, "%+.1f s", s.shift / 1000f), color = Color.White, fontSize = 15.sp)
        TextButton(onClick = { s.later(500) }) { Text("Later", color = Pal.Blue) }
    }
    TextButton(onClick = { s.another(c.pid) }) { Text("Wrong or out of time? Try another", color = Pal.Blue) }
}
