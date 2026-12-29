package com.streambox.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.cancellation.CancellationException

object Pal {
    val Bg = Color.Black
    val Bar = Color(0xFF141414)
    val Card = Color(0xFF232323)
    val CardFocused = Color(0xFF3A3A3A)
    val Blue = Color(0xFF8AB4F8)
    val Muted = Color(0xFFB4B4B4)
    val Red = Color(0xFFFF5252)
    val Pink = Color(0xFFFF4F81)
    val Yellow = Color(0xFFFFC107)
    val Slate = Color(0xFF263238)
    val EditBlue = Color(0xFF29B6F6)
}

@Composable
fun StreamboxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Pal.Red,
            onPrimary = Color.White,
            secondary = Pal.Blue,
            background = Pal.Bg,
            onBackground = Color.White,
            surface = Color(0xFF1C1C1C),
            onSurface = Color.White,
            surfaceVariant = Color(0xFF2A2A2A),
            onSurfaceVariant = Pal.Muted,
        ),
        content = content,
    )
}

// ---------- Loading state ----------

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ok<T>(val value: T) : Load<T>
    data class Err(val message: String) : Load<Nothing>
}

class Loader<T>(val state: Load<T>, val retry: () -> Unit) {
    val value: T? get() = (state as? Load.Ok<T>)?.value
}

fun friendlyError(e: Throwable): String = when (e) {
    is UnknownHostException -> "Can't reach the server. Check the URL and your connection."
    is SocketTimeoutException -> "The server took too long to answer."
    else -> e.message ?: e.javaClass.simpleName
}

@Composable
fun <T> rememberLoader(vararg keys: Any?, block: suspend () -> T): Loader<T> {
    val latest by rememberUpdatedState(block)
    var attempt by remember(*keys) { mutableIntStateOf(0) }
    val state by produceState<Load<T>>(Load.Loading, *keys, attempt) {
        value = Load.Loading
        value = try {
            Load.Ok(latest())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Err(friendlyError(e))
        }
    }
    return Loader(state) { attempt++ }
}

@Composable
fun <T> LoaderBody(loader: Loader<T>, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    when (val s = loader.state) {
        Load.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Pal.Red)
        }
        is Load.Err -> MessageView(Icons.Filled.CloudOff, "Something went wrong", s.message, modifier, "Try again", loader.retry)
        is Load.Ok -> content(s.value)
    }
}

@Composable
fun MessageView(
    icon: ImageVector,
    title: String,
    body: String? = null,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = Color(0xFF5A5A5A), modifier = Modifier.size(72.dp))
        Spacer(Modifier.height(16.dp))
        Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        if (body != null) {
            Spacer(Modifier.height(8.dp))
            Text(body, color = Pal.Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(20.dp))
            Button(onClick = onAction, colors = ButtonDefaults.buttonColors(containerColor = Pal.Red)) {
                Text(actionLabel)
            }
        }
    }
}

// ---------- Bars ----------

@Composable
fun AppBar(
    title: String?,
    onBack: (() -> Unit)?,
    titleContent: (@Composable RowScope.() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Pal.Bar)
            .statusBarsPadding()
            .height(72.dp)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
            }
            Spacer(Modifier.width(12.dp))
        } else {
            Spacer(Modifier.width(20.dp))
        }
        if (titleContent != null) {
            titleContent()
        } else {
            Text(
                title.orEmpty(),
                color = Color.White,
                fontSize = 24.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        actions()
    }
}

/** Search box that sits in the app bar, like the "Canucks" search in the screenshot. */
@Composable
fun RowScope.SearchField(query: String, onChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { if (query.isEmpty()) runCatching { focus.requestFocus() } }
    BasicTextField(
        value = query,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = Color.White, fontSize = 22.sp),
        cursorBrush = SolidColor(Pal.Red),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }), // results are already showing
        modifier = Modifier.weight(1f).focusRequester(focus),
        decorationBox = { inner ->
            Box {
                if (query.isEmpty()) Text("Search", color = Color(0xFF777777), fontSize = 22.sp)
                inner()
            }
        },
    )
}

enum class SortMode(val label: String) { DEFAULT("Default"), AZ("A–Z"), ZA("Z–A"), NEWEST("Recently added") }

@Composable
fun SortButton(current: SortMode, onPick: (SortMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.AutoMirrored.Filled.Sort, "Sort", tint = Color.White)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SortMode.entries.forEach { m ->
                DropdownMenuItem(
                    text = { Text(m.label) },
                    onClick = { onPick(m); open = false },
                    trailingIcon = { if (m == current) Icon(Icons.Filled.Check, null, tint = Pal.Red) },
                )
            }
        }
    }
}

fun <T> List<T>.applySort(mode: SortMode,name: (T) -> String, added: (T) -> Long): List<T> = when (mode) {
    SortMode.DEFAULT -> this
    SortMode.AZ -> sortedBy { name(it).lowercase() }
    SortMode.ZA -> sortedByDescending { name(it).lowercase() }
    SortMode.NEWEST -> sortedByDescending(added)
}

// ---------- Cards and images ----------

/** Card with a yellow border when focused by a remote / keyboard, like the TSN 1 row in the screenshot. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FocusCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    shape: Shape = RoundedCornerShape(16.dp),
    color: Color = Pal.Card,
    content: @Composable BoxScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Box(
        modifier
            .clip(shape)
            .background(if (focused) Pal.CardFocused else color)
            .then(if (focused) Modifier.border(3.dp, Pal.Yellow, shape) else Modifier)
            .combinedClickable(
                interactionSource = source,
                indication = LocalIndication.current,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        content = content,
    )
}

/** Remote image with a grey icon underneath until (or unless) it loads. */
@Composable
fun NetImage(
    url: String?,
    modifier: Modifier = Modifier,
    fallback: ImageVector = Icons.Filled.LiveTv,
    contentScale: ContentScale = ContentScale.Fit,
    background: Color = Color.Black,
) {
    var loaded by remember(url) { mutableStateOf(false) }
    Box(modifier.background(background), contentAlignment = Alignment.Center) {
        if (!loaded) Icon(fallback, null, tint = Color(0xFF555555), modifier = Modifier.fillMaxSize(0.55f))
        if (!url.isNullOrBlank()) {
            AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { loaded = true },
            )
        }
    }
}

/** Asks once (Android 13+) for permission to show download progress notifications. */
@Composable
fun rememberNotificationAsk(): () -> Unit {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { }
    return remember(launcher) {
        {
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
