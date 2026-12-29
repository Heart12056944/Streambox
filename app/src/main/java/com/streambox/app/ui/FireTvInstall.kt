package com.streambox.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.data.Adb
import com.streambox.app.data.Repo
import com.streambox.app.data.Updates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Puts Streambox on a Fire TV, or updates it, straight from the phone. */
@Composable
fun FireTvInstallScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf(Repo.prefs.fireTvAddress) }
    var found by remember { mutableStateOf<List<String>?>(null) }
    var looking by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf<String?>(null) }
    var part by remember { mutableStateOf<Float?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var done by remember { mutableStateOf(false) }

    fun look() { looking = true; scope.launch { found = Adb.look(ctx); if (address.isBlank() && found!!.size == 1) address = found!![0]; looking = false } }
    LaunchedEffect(Unit) { look() }

    fun go() {
        problem = null; done = false
        val host = address.trim()
        scope.launch {
            try {
                step = "Connecting…"
                withContext(Dispatchers.IO) {
                    val apk = File(ctx.cacheDir, "firetv.apk")
                    Adb(host, onAsk = { step = "On the TV, tick \"Always allow\" and press OK" }).use { adb ->
                        step = "Downloading the newest version…"
                        Updates.downloadTo(Updates.APK_URL, apk) { part = it }
                        part = 0f
                        step = "Installing…"
                        adb.install(apk) { part = it }
                        adb.run("shell:monkey -p com.streambox.app -c android.intent.category.LEANBACK_LAUNCHER 1")
                    }
                    apk.delete()
                }
                Repo.prefs.fireTvAddress = host
                done = true
            } catch (e: java.net.SocketTimeoutException) {
                problem = "No answer. Check the address, and that you pressed OK on the TV's prompt."
            } catch (e: java.net.ConnectException) {
                problem = "Couldn't connect. Check that ADB debugging is on and both are on the same Wi-Fi."
            } catch (e: IOException) {
                problem = e.message ?: "The connection dropped"
            }
            step = null
            part = null
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AppBar("Install on a Fire TV", onBack)
        Column(Modifier.padding(20.dp)) {
            Text("Do this once on the Fire TV", color = Pal.Red, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            listOf(
                "1.  Settings > My Fire TV > About: press OK on the device name 7 times.",
                "2.  Settings > My Fire TV > Developer options: turn on ADB debugging.",
                "3.  Keep this phone on the same Wi-Fi.",
            ).forEach { Text(it, color = Color.White, fontSize = 15.sp, modifier = Modifier.padding(vertical = 4.dp)) }
            Spacer(Modifier.height(16.dp))
            Text("Your Fire TV", color = Pal.Red, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            found.orEmpty().forEach { ip ->
                Row(Modifier.fillMaxWidth().clickable { address = ip }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = address == ip, onClick = { address = ip }, colors = RadioButtonDefaults.colors(selectedColor = Pal.Red))
                    Text(ip, color = Color.White, fontSize = 17.sp)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (looking) "Looking on this Wi-Fi…" else if (found.isNullOrEmpty()) "None found. Check the steps above, or type its address." else "", color = Pal.Muted, fontSize = 14.sp, modifier = Modifier.weight(1f))
                TextButton(enabled = !looking, onClick = { look() }) { Text("Look again", color = Pal.Blue) }
            }
            OutlinedTextField(address, { address = it }, singleLine = true, label = { Text("Address") }, supportingText = { Text("On the TV: Settings > My Fire TV > About > Network") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            Button(enabled = step == null && address.isNotBlank(), onClick = { go() }, colors = ButtonDefaults.buttonColors(containerColor = Pal.Red), modifier = Modifier.fillMaxWidth()) {
                Text("Install or update Streambox on it", fontSize = 16.sp)
            }
            step?.let {
                Text(it, color = Pal.Yellow, fontSize = 16.sp, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                val p = part
                if (p != null) LinearProgressIndicator(progress = { p }, color = Pal.Red, modifier = Modifier.fillMaxWidth()) else LinearProgressIndicator(color = Pal.Red, modifier = Modifier.fillMaxWidth())
            }
            if (done) Text("Done. Streambox is open on the TV. If it's new there, choose \"Set up from your phone\".", color = Pal.Blue, fontSize = 16.sp, modifier = Modifier.padding(top = 14.dp))
            problem?.let { Text(it, color = Pal.Red, fontSize = 15.sp, modifier = Modifier.padding(top = 14.dp)) }
            Text("ADB debugging lets devices you've allowed control the Fire TV. You can turn it off again after installing, and back on for the next update.",
                color = Pal.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 20.dp))
        }
    }
}
