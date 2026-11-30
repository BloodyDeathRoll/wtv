package com.wtv.app.ui.settings

import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.wtv.app.R
import com.wtv.app.WtvApplication
import com.wtv.app.data.Category
import com.wtv.app.data.Kind
import com.wtv.app.data.PlaylistException
import com.wtv.app.data.Source
import com.wtv.app.player.ProviderLogin
import com.wtv.app.ui.components.ChoiceChip
import com.wtv.app.ui.components.Sideways
import com.wtv.app.ui.theme.WtvColors
import kotlinx.coroutines.launch

/**
 * Adding a playlist (G1-8): an Xtream account or an M3U link. Its lists are read once here, then it becomes the
 * active one and the app is rebuilt on it; matching runs in the background. `firstRun`: the app's first page.
 */
@Composable
fun AddPlaylistScreen(firstFocus: FocusRequester, firstRun: Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext as WtvApplication
    val scope = rememberCoroutineScope()
    var m3u by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var link by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val incomplete = stringResource(R.string.provider_incomplete)

    fun add() {
        if (busy) return
        val login = if (m3u) null else ProviderLogin(server, user, password)
        if (login?.isComplete == false || (m3u && link.isBlank())) {
            error = incomplete
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                app.playlists.add(name, login, link.takeIf { m3u })
                app.switchTo()
                (context as? Activity)?.recreate()
            } catch (e: PlaylistException) {
                error = e.message
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 88.dp, top = 48.dp, bottom = 48.dp, end = 48.dp)) {
        Text(stringResource(R.string.add_playlist), style = MaterialTheme.typography.displayMedium, color = WtvColors.TextPrimary)
        if (firstRun) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.add_playlist_welcome), style = MaterialTheme.typography.bodyLarge, color = WtvColors.TextSecondary)
        }
        Spacer(Modifier.height(32.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ChoiceChip(selected = !m3u, onClick = { m3u = false; error = null }, modifier = Modifier.focusRequester(firstFocus)) {
                Text(stringResource(R.string.playlist_xtream))
            }
            ChoiceChip(selected = m3u, onClick = { m3u = true; error = null }) { Text(stringResource(R.string.playlist_m3u)) }
        }
        Spacer(Modifier.height(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingField(stringResource(R.string.playlist_name), name, { name = it })
            if (m3u) {
                SettingField(stringResource(R.string.playlist_link), link, { link = it; error = null })
            } else {
                SettingField(stringResource(R.string.provider_server), server, { server = it; error = null })
                SettingField(stringResource(R.string.provider_user), user, { user = it; error = null })
                SettingField(stringResource(R.string.provider_password), password, { password = it; error = null }, secret = true)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = ::add) { Text(stringResource(R.string.add)) }
                val status = when {
                    busy -> stringResource(R.string.playlist_adding)
                    error != null -> stringResource(R.string.playlist_failed, error!!)
                    else -> null
                }
                status?.let {
                    Spacer(Modifier.width(16.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = WtvColors.TextSecondary)
                }
            }
        }
    }
}

/**
 * The saved playlists, with the active one selected: selecting another switches to it and rebuilds the app. Today's
 * catalog is one more choice on a device that has its login. Delete asks once more: it takes the playlist's watch
 * history with it.
 */
@Composable
internal fun PlaylistsSection(onAdd: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as WtvApplication
    val saved = remember { app.playlists.list() }
    val source = app.source
    val legacy = remember { ProviderLogin.load(context)?.isComplete == true }
    var confirmDelete by remember { mutableStateOf(false) }

    fun switch(id: Long?) {
        app.playlists.activate(id)
        app.switchTo()
        (context as? Activity)?.recreate()
    }

    Text(stringResource(R.string.setting_playlists), style = MaterialTheme.typography.titleMedium, color = WtvColors.TextPrimary)
    Spacer(Modifier.height(12.dp))
    if (saved.isNotEmpty() || legacy) {
        Sideways {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(end = 48.dp)) {
                items(saved, key = { it.id }) { p ->
                    val active = (source as? Source.Local)?.id == p.id
                    ChoiceChip(selected = active, onClick = { if (!active) switch(p.id) }) { Text(p.name) }
                }
                if (legacy) {
                    item(key = "server") {
                        ChoiceChip(selected = source == Source.Server, onClick = { if (source != Source.Server) switch(null) }) {
                            Text(stringResource(R.string.playlist_wtv))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = onAdd) { Text(stringResource(R.string.add_playlist)) }
        if (source is Source.Local) {
            Spacer(Modifier.width(16.dp))
            Button(onClick = {
                if (!confirmDelete) {
                    confirmDelete = true
                } else {
                    app.playlists.delete(source.id)
                    app.switchTo()
                    (context as? Activity)?.recreate()
                }
            }) { Text(stringResource(if (confirmDelete) R.string.delete_playlist_confirm else R.string.delete_playlist)) }
        }
    }
}

/** The active playlist's movie and series categories: an unselected one is hidden from Home and the category lists. */
@Composable
internal fun CategoriesSection() {
    val app = LocalContext.current.applicationContext as WtvApplication
    if (app.source !is Source.Local) return
    val catalog = app.catalog
    val scope = rememberCoroutineScope()
    var choices by remember { mutableStateOf<Map<Kind, List<Pair<Category, Boolean>>>>(emptyMap()) }
    LaunchedEffect(Unit) { choices = Kind.entries.associateWith { runCatching { catalog.categoryChoices(it) }.getOrDefault(emptyList()) } }

    fun toggle(kind: Kind, category: Category, hidden: Boolean) {
        fun set(to: Boolean) {
            choices = choices + (kind to choices[kind].orEmpty().map { if (it.first.id == category.id) it.first to to else it })
        }
        set(hidden)
        // A failed save undoes only its own change.
        scope.launch { runCatching { catalog.setCategoryHidden(category.id, hidden) }.onFailure { set(!hidden) } }
    }

    Text(stringResource(R.string.setting_categories), style = MaterialTheme.typography.titleMedium, color = WtvColors.TextPrimary)
    Spacer(Modifier.height(12.dp))
    for (kind in Kind.entries) {
        val list = choices[kind].orEmpty()
        if (list.isEmpty()) continue
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (kind == Kind.Movie) R.string.tab_movies else R.string.tab_series),
                style = MaterialTheme.typography.bodyLarge,
                color = WtvColors.TextSecondary,
                modifier = Modifier.width(140.dp),
            )
            Sideways {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(end = 48.dp)) {
                    items(list, key = { it.first.id }) { (c, hidden) ->
                        ChoiceChip(selected = !hidden, onClick = { toggle(kind, c, !hidden) }) { Text(c.name) }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
    Text(stringResource(R.string.setting_categories_hint), style = MaterialTheme.typography.bodySmall, color = WtvColors.TextMuted, modifier = Modifier.padding(start = 140.dp))
    Spacer(Modifier.height(32.dp))
}
