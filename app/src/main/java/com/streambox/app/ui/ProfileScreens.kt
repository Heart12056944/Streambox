package com.streambox.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.streambox.app.FocusMemory
import com.streambox.app.Tv
import com.streambox.app.data.Profile
import com.streambox.app.rememberFocusMemory
import com.streambox.app.remoteTextField
import com.streambox.app.tvFocus
import com.streambox.app.tvRing
import com.streambox.app.data.Repo
import com.streambox.app.data.XtreamClient
import com.streambox.app.data.normalizeServer
import kotlinx.coroutines.launch

// ---------- Select IPTV Profile ----------

@Composable
fun ProfilesScreen(onOpen: (Profile) -> Unit, onEdit: (String?) -> Unit, onPair: () -> Unit) {
    val mem = rememberFocusMemory()
    val profiles by Repo.prefs.profiles.collectAsState()
    var toDelete by remember { mutableStateOf<Profile?>(null) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            AppBar("Select IPTV Profile", onBack = null)
            if (profiles.isEmpty() && Tv.on) {
                Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Welcome to Streambox", color = Color.White, fontSize = 28.sp)
                    Spacer(Modifier.height(8.dp))
                    Text("The easiest way to sign in is with your phone.", color = Pal.Muted, fontSize = 17.sp)
                    Spacer(Modifier.height(24.dp))
                    TvProfileButtons(mem, true, onPair) { onEdit(null) }
                }
            } else if (profiles.isEmpty()) {
                MessageView(
                    Icons.Filled.LiveTv,
                    "No profiles yet",
                    "Add your provider's Xtream Codes server URL, username and password to get started.",
                    actionLabel = "Add profile",
                    onAction = { onEdit(null) },
                )
            } else {
                LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 120.dp)) {
                    itemsIndexed(profiles, key = { _, p -> p.id }) { i, p ->
                        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).tvFocus(mem, p.id, i == 0).clickable { onOpen(p) }.padding(start = 20.dp, top = 14.dp, bottom = 14.dp)) {
                                Text(p.name, color = Color.White, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Spacer(Modifier.height(4.dp))
                                Text(p.base, color = Pal.Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { onEdit(p.id) }) {
                                Icon(Icons.Filled.Edit, "Edit", tint = Pal.EditBlue)
                            }
                            IconButton(onClick = { Repo.prefs.toggleDefault(p.id) }) {
                                Icon(
                                    if (p.isDefault) Icons.Filled.Star else Icons.Filled.StarBorder,
                                    if (p.isDefault) "Opens on launch" else "Open on launch",
                                    tint = Pal.Yellow,
                                )
                            }
                            IconButton(onClick = { toDelete = p }) {
                                Icon(Icons.Filled.Delete, "Delete", tint = Pal.Red)
                            }
                        }
                    }
                    if (Tv.on) item { Box(Modifier.padding(20.dp)) { TvProfileButtons(mem, false, onPair) { onEdit(null) } } }
                }
            }
        }

        if (!Tv.on) FloatingActionButton(
            onClick = { onEdit(null) },
            containerColor = Color(0xFF242424),
            contentColor = Pal.Red,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.align(Alignment.BottomEnd).padding(28.dp).size(64.dp),
        ) {
            Icon(Icons.Filled.Add, "Add profile", modifier = Modifier.size(34.dp))
        }
    }

    toDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete ${p.name}?") },
            text = { Text("This removes the login, favourites and history for this profile from this device.") },
            confirmButton = {
                TextButton(onClick = { Repo.prefs.delete(p.id); toDelete = null }) { Text("Delete", color = Pal.Red) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun TvProfileButtons(mem: FocusMemory, first: Boolean, onPair: () -> Unit, onType: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Button(onClick = onPair, modifier = Modifier.tvRing().tvFocus(mem, "pair", first), colors = ButtonDefaults.buttonColors(containerColor = Pal.Red)) {
            Text("Set up from your phone", fontSize = 17.sp)
        }
        OutlinedButton(onClick = onType, modifier = Modifier.tvRing()) { Text("Type it in with the remote", color = Color.White, fontSize = 17.sp) }
    }
}

// ---------- Edit IPTV Profile ----------

@Composable
fun EditProfileScreen(profileId: String?, onBack: () -> Unit, onSaved: (Profile, isNew: Boolean) -> Unit) {
    val existing = remember(profileId) { profileId?.let { Repo.prefs.profile(it) } }
    var name by rememberSaveable { mutableStateOf(existing?.name ?: "") }
    var server by rememberSaveable { mutableStateOf(existing?.serverUrl ?: "") }
    var user by rememberSaveable { mutableStateOf(existing?.username ?: "") }
    var pass by rememberSaveable { mutableStateOf(existing?.password ?: "") }
    var showPass by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var canSaveAnyway by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun build(): Profile {
        val base = existing ?: Profile(name = "", serverUrl = "", username = "", password = "")
        return base.copy(
            name = name.trim().ifEmpty { "My IPTV" },
            serverUrl = normalizeServer(server),
            username = user.trim(),
            password = pass,
        )
    }

    fun save(p: Profile) {
        Repo.prefs.upsert(p)
        onSaved(p, existing == null)
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AppBar(if (existing != null) "Edit IPTV Profile" else "Add IPTV Profile", onBack)

        Column(Modifier.padding(horizontal = 20.dp, vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            LineField("List Name", name, { name = it })
            LineField("Server URL", server, { server = it }, keyboardType = KeyboardType.Uri, placeholder = "http://provider.example:8080")
            LineField("Username", user, { user = it })
            LineField(
                "Password", pass, { pass = it },
                keyboardType = KeyboardType.Password,
                visual = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    IconButton(onClick = { showPass = !showPass }) {
                        Icon(
                            if (showPass) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            if (showPass) "Hide password" else "Show password",
                            tint = Color.White,
                        )
                    }
                },
            )

            error?.let {
                Text(it, color = Pal.Red, fontSize = 14.sp)
                if (canSaveAnyway) {
                    TextButton(onClick = { save(build()) }) { Text("Save anyway", color = Pal.Blue) }
                }
            }

            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Button(
                    enabled = !busy,
                    onClick = {
                        if (server.isBlank() || user.isBlank() || pass.isBlank()) {
                            error = "Server URL, username and password are all needed."
                            canSaveAnyway = false
                            return@Button
                        }
                        val p = build()
                        busy = true; error = null; canSaveAnyway = false
                        scope.launch {
                            try {
                                val acc = XtreamClient(p, Repo.http).account()
                                if (acc.status != null && !acc.status.equals("Active", ignoreCase = true)) {
                                    error = "Signed in, but the account status is \"${acc.status}\"."
                                    canSaveAnyway = true
                                } else {
                                    Repo.clearCaches()
                                    save(p)
                                }
                            } catch (e: Exception) {
                                error = "Couldn't sign in: ${friendlyError(e)}"
                                canSaveAnyway = true
                            } finally {
                                busy = false
                            }
                        }
                    },
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF242424), contentColor = Pal.Red),
                    contentPadding = PaddingValues(horizontal = 40.dp, vertical = 16.dp),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Pal.Red, strokeWidth = 2.dp)
                    else Text("Save", fontSize = 18.sp)
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                "Your login is checked against the server, then stored only on this device.",
                color = Pal.Muted, fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun LineField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    keyboardType: KeyboardType = KeyboardType.Text,
    visual: VisualTransformation = VisualTransformation.None,
    placeholder: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    TextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it, color = Color(0xFF666666)) } },
        singleLine = true,
        visualTransformation = visual,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false),
        trailingIcon = trailing,
        modifier = Modifier.fillMaxWidth().remoteTextField(),
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 19.sp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.White,
            unfocusedIndicatorColor = Color(0xFF9E9E9E),
            focusedLabelColor = Pal.Muted,
            unfocusedLabelColor = Pal.Muted,
            cursorColor = Pal.Red,
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
        ),
    )
}
