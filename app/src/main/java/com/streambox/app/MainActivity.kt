package com.streambox.app

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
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
import com.streambox.app.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            StreamboxTheme { AppNav() }
        }
    }
}

private fun NavBackStackEntry.arg(name: String): String = arguments?.getString(name).orEmpty()
private fun enc(s: String) = Uri.encode(s)

@Composable
fun AppNav() {
    val nav = rememberNavController()
    val start = remember { Repo.prefs.defaultProfile()?.let { "home/${it.id}" } ?: "profiles" }

    fun goProfiles(nav: NavHostController) {
        if (nav.previousBackStackEntry?.destination?.route == "profiles") nav.popBackStack()
        else nav.navigate("profiles") { popUpTo(nav.graph.id) { inclusive = true } }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).navigationBarsPadding().imePadding()) {
        NavHost(navController = nav, startDestination = start) {

            composable("profiles") {
                ProfilesScreen(
                    onOpen = { nav.navigate("home/${it.id}") },
                    onEdit = { id -> nav.navigate(if (id == null) "edit" else "edit?id=${enc(id)}") },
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

            composable("downloads") { DownloadsScreen(onBack = { nav.popBackStack() }) }
            composable("settings") { SettingsScreen(onBack = { nav.popBackStack() }) }
        }
    }
}
