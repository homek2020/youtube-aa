package dev.youtubeaa.debug

import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.youtubeaa.DebugLog
import dev.youtubeaa.media.MusicService

@Composable
fun DebugScreen(conn: BrowserConnection, onLogout: () -> Unit) {
    val connected by conn.connected.collectAsState()
    val children by conn.children.collectAsState()
    val metadata by conn.metadata.collectAsState()
    val playbackState by conn.playbackState.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val tabs = listOf("Главная", "Подписки", "Поиск", "Лог")

    LaunchedEffect(connected) {
        if (connected) {
            conn.subscribe(MusicService.HOME_ID)
            conn.subscribe(MusicService.SUBS_ID)
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("YouTube AA · отладка", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (!connected) Text("нет связи с сервисом", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            TextButton(onClick = onLogout) { Text("Выйти") }
        }

        TabRow(selectedTabIndex = tab) {
            tabs.forEachIndexed { i, title ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
            }
        }

        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> FeedTab(children[MusicService.HOME_ID], conn::play) { conn.refresh(MusicService.HOME_ID) }
                1 -> FeedTab(children[MusicService.SUBS_ID], conn::play) { conn.refresh(MusicService.SUBS_ID) }
                2 -> SearchTab(conn, children[BrowserConnection.SEARCH_KEY])
                3 -> LogTab()
            }
        }

        HorizontalDivider()
        NowPlayingBar(metadata, playbackState, conn)
    }
}

@Composable
private fun FeedTab(items: List<MediaItem>?, onPlay: (String) -> Unit, onRefresh: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                items?.let { "${it.count { i -> i.mediaId?.startsWith("video:") == true }} видео" } ?: "Загрузка…",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f).padding(start = 8.dp)
            )
            TextButton(onClick = onRefresh) { Text("Обновить") }
        }
        MediaList(items, onPlay)
    }
}

@Composable
private fun SearchTab(conn: BrowserConnection, results: List<MediaItem>?) {
    var query by rememberSaveable { mutableStateOf("") }
    var searched by rememberSaveable { mutableStateOf(false) }
    val submit = {
        if (query.isNotBlank()) {
            searched = true
            conn.search(query.trim())
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Что ищем?") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { submit() }) { Text("Найти") }
        }
        if (searched) MediaList(results, conn::play)
    }
}

@Composable
private fun MediaList(list: List<MediaItem>?, onPlay: (String) -> Unit) {
    when {
        list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        list.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("Пусто. Подробности на вкладке «Лог».")
        }
        else -> LazyColumn(Modifier.fillMaxSize()) {
            items(list) { item ->
                val d = item.description
                val isLoadMore = item.mediaId?.startsWith(MusicService.LOAD_MORE_PREFIX) == true
                ListItem(
                    headlineContent = {
                        Text(
                            d.title?.toString().orEmpty(),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (isLoadMore) FontWeight.Bold else null,
                            color = if (isLoadMore) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    },
                    supportingContent = {
                        val sub = listOfNotNull(
                            d.subtitle?.toString()?.takeIf { it.isNotBlank() },
                            d.description?.toString()?.takeIf { it.isNotBlank() }
                        ).joinToString(" · ")
                        if (sub.isNotEmpty()) Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    modifier = Modifier.clickable { item.mediaId?.let(onPlay) }
                )
            }
        }
    }
}

@Composable
private fun LogTab() {
    val lines by DebugLog.lines.collectAsState()
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()

    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = { clipboard.setText(AnnotatedString(lines.joinToString("\n"))) }) {
                Text("Скопировать всё")
            }
            TextButton(onClick = { DebugLog.clear() }) { Text("Очистить") }
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            items(lines) { line ->
                Text(
                    line,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = if (line.contains(" ERROR ")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(vertical = 2.dp)
                )
            }
        }
    }
}

@Composable
private fun NowPlayingBar(metadata: MediaMetadataCompat?, state: PlaybackStateCompat?, conn: BrowserConnection) {
    val title = metadata?.getString(MediaMetadataCompat.METADATA_KEY_TITLE)
    val artist = metadata?.getString(MediaMetadataCompat.METADATA_KEY_ARTIST)
    val status = when (state?.state) {
        PlaybackStateCompat.STATE_PLAYING -> "Играет"
        PlaybackStateCompat.STATE_PAUSED -> "Пауза"
        PlaybackStateCompat.STATE_BUFFERING -> "Загрузка потока…"
        PlaybackStateCompat.STATE_STOPPED -> "Остановлено"
        PlaybackStateCompat.STATE_ERROR -> "Ошибка: ${state?.errorMessage ?: "?"}"
        else -> null
    }

    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title ?: "Ничего не играет", maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            val line2 = listOfNotNull(artist, status).joinToString(" · ")
            if (line2.isNotEmpty()) {
                Text(
                    line2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state?.state == PlaybackStateCompat.STATE_ERROR) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        TextButton(onClick = conn::previous) { Text("⏮", fontSize = 20.sp) }
        TextButton(onClick = conn::playPause) {
            Text(if (state?.state == PlaybackStateCompat.STATE_PLAYING) "⏸" else "▶", fontSize = 20.sp)
        }
        TextButton(onClick = conn::next) { Text("⏭", fontSize = 20.sp) }
    }
}
