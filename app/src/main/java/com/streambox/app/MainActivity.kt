package com.streambox.app

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.lifecycleScope
import com.streambox.app.player.PlayItem
import com.streambox.app.player.play
import kotlinx.coroutines.launch
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.streambox.app.data.Repo
import com.streambox.app.data.SendTarget
import com.streambox.app.ui.*

class MainActivity : ComponentActivity() {
    /** Set when the TV's setup page asked this phone to send its profiles. */
    private val sendTo = mutableStateOf<SendTarget?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.streambox.app.player.CastManager.init(this)
        com.streambox.app.data.Recordings.resume(this)
        setContent {
            StreamboxTheme {
                AppNav(searchKey.intValue)
                sendTo.value?.let { SendToTvDialog(it) { sendTo.value = null } }
                TvAlerts()
                TvPairPrompt()
            }
        }
        if (savedInstanceState == null) { playFromAlert(intent); sendTo.value = SendTarget.from(intent.data) }
    }

    override fun onDestroy() { super.onDestroy(); if (isFinishing) com.streambox.app.player.Mini.stop() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        playFromAlert(intent)
        SendTarget.from(intent.data)?.let { sendTo.value = it }
    }

    /** A watch-alert notification was tapped: start the channel it named. */
    private fun playFromAlert(i: Intent?) {
        val pid = i?.getStringExtra(EXTRA_PID) ?: return
        val ids = i.getStringArrayListExtra(EXTRA_STREAMS) ?: return
        val first = i.getIntExtra(EXTRA_INDEX, 0)
        i.removeExtra(EXTRA_PID)
        lifecycleScope.launch {
            val client = Repo.client(pid) ?: return@launch
            val streams = runCatching { client.liveStreams() }.getOrNull() ?: return@launch
            val byId = streams.associateBy { it.id }
            val fmt = Repo.prefs.liveFormat
            val items = ids.mapNotNull { byId[it] }.map {
                PlayItem("live", it.id, it.name, it.icon, client.liveUrl(it.id, fmt), favType = "live")
            }
            if (items.isNotEmpty()) play(pid, items, first.coerceIn(0, items.lastIndex))
        }
    }

    /** Counts presses of ☰, which opens search from anywhere in the app. */
    private val searchKey = androidx.compose.runtime.mutableIntStateOf(0)

    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (Tv.on && event.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) searchKey.intValue++
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    companion object {
        const val EXTRA_PID = "alert_pid"
        const val EXTRA_STREAMS = "alert_streams"
        const val EXTRA_INDEX = "alert_index"
    }
}

private fun NavBackStackEntry.arg(name: String): String = arguments?.getString(name).orEmpty()
private fun enc(s: String) = Uri.encode(s)

@Composable
fun AppNav(searchKey: Int = 0) {
    val nav = rememberNavController()
    val start = remember { Repo.prefs.defaultProfile()?.let { "home/${it.id}" } ?: "profiles" }

    val handled = remember { intArrayOf(searchKey) }
    androidx.compose.runtime.LaunchedEffect(searchKey) {
        if (searchKey == handled[0]) return@LaunchedEffect
        handled[0] = searchKey
        val route = nav.currentDestination?.route.orEmpty()
        val pid = nav.currentBackStackEntry?.arg("pid")?.ifEmpty { null } ?: Repo.prefs.defaultProfile()?.id ?: Repo.prefs.profiles.value.firstOrNull()?.id
        if (pid != null && !route.startsWith("search") && !route.startsWith("edit") && route != "pair") nav.navigate("search/$pid")
    }

    fun goProfiles(nav: NavHostController) {
        if (nav.previousBackStackEntry?.destination?.route == "profiles") nav.popBackStack()
        else nav.navigate("profiles") { popUpTo(nav.graph.id) { inclusive = true } }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
    Row(
        Modifier.fillMaxSize()
            .then(if (Tv.on) Modifier.padding(horizontal = 36.dp, vertical = 16.dp) else Modifier) // some TVs cut off the edges
            .navigationBarsPadding().imePadding()
    ) {
    Column(Modifier.weight(1f).fillMaxHeight()) {
        NavHost(navController = nav, startDestination = start, modifier = Modifier.weight(1f)) {

            composable("profiles") {
                ProfilesScreen(
                    onOpen = { nav.navigate("home/${it.id}") },
                    onEdit = { id -> nav.navigate(if (id == null) "edit" else "edit?id=${enc(id)}") },
                    onPair = { nav.navigate("pair") },
                )
            }

            composable(
                "edit?id={id}",
                arguments = listOf(navArgument("id") { type = NavType.StringType; nullable = true; defaultValue = null }),
            ) { e ->
                EditProfileScreen(
                    profileId = e.arguments?.getString("id"),
                    onBack = { nav.popBackStack() },
                    onSaved = { p, isNew ->
                        nav.popBackStack()
                        if (isNew) nav.navigate("home/${p.id}")
                    },
                )
            }

            composable("home/{pid}") { e ->
                val pid = e.arg("pid")
                HomeScreen(
                    pid = pid,
                    onBack = { goProfiles(nav) },
                    onProfiles = { goProfiles(nav) },
                    onSettings = { nav.navigate("settings") },
                    onSection = { type -> nav.navigate("cats/$pid/$type") },
                    onDownloads = { nav.navigate("downloads") },
                    onReplay = { nav.navigate("replay/$pid") },
                    onAlerts = { nav.navigate("alerts/$pid") },
                    onSearch = { nav.navigate("search/$pid") },
                )
            }

            composable("cats/{pid}/{type}") { e ->
                val pid = e.arg("pid")
                val type = e.arg("type")
                CategoriesScreen(pid, type, onBack = { nav.popBackStack() }) { cat ->
                    if (type == "live") nav.navigate("live/$pid/${enc(cat)}")
                    else nav.navigate("posters/$pid/$type/${enc(cat)}")
                }
            }

            composable("live/{pid}/{cat}") { e ->
                LiveChannelsScreen(e.arg("pid"), e.arg("cat"), onBack = { nav.popBackStack() })
            }

            composable("posters/{pid}/{type}/{cat}") { e ->
                val pid = e.arg("pid")
                val type = e.arg("type")
                PosterBrowseScreen(pid, type, e.arg("cat"), onBack = { nav.popBackStack() }) { id ->
                    nav.navigate(if (type == "movie") "movie/$pid/${enc(id)}" else "series/$pid/${enc(id)}")
                }
            }

            composable("movie/{pid}/{id}") { e ->
                MovieDetailScreen(e.arg("pid"), e.arg("id"), onBack = { nav.popBackStack() })
            }

            composable("series/{pid}/{id}") { e ->
                SeriesDetailScreen(e.arg("pid"), e.arg("id"), onBack = { nav.popBackStack() })
            }

            composable("replay/{pid}") { e ->
                val pid = e.arg("pid")
                ReplayChannelsScreen(pid, onBack = { nav.popBackStack() }) { sid -> nav.navigate("replayGuide/$pid/${enc(sid)}") }
            }

            composable("replayGuide/{pid}/{sid}") { e ->
                ReplayGuideScreen(e.arg("pid"), e.arg("sid"), onBack = { nav.popBackStack() })
            }

            composable("alerts/{pid}") { e ->
                AlertsScreen(e.arg("pid"), onBack = { nav.popBackStack() })
            }

            composable("search/{pid}") { e ->
                val pid = e.arg("pid")
                SearchScreen(pid, onBack = { nav.popBackStack() },
                    onMovie = { nav.navigate("movie/$pid/${enc(it)}") },
                    onSeries = { nav.navigate("series/$pid/${enc(it)}") })
            }

            composable("downloads") { DownloadsScreen(onBack = { nav.popBackStack() }) }
            composable("settings") { SettingsScreen(onBack = { nav.popBackStack() }, onPair = { nav.navigate("pair") }, onFireTv = { nav.navigate("firetv") }) }
            composable("firetv") { FireTvInstallScreen(onBack = { nav.popBackStack() }) }
            composable("pair") {
                PairScreen(onBack = { nav.popBackStack() }) { p -> nav.popBackStack(); nav.navigate("home/${p.id}") }
            }
        }
        CastingBar()
    }
    if (Tv.on) com.streambox.app.player.MiniPanel(Modifier.width(290.dp))
    }
    if (!Tv.on) Box(Modifier.fillMaxSize().systemBarsPadding().imePadding()) { com.streambox.app.player.MiniWindow() }
    }
}
