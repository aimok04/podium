package app.podiumpodcasts.podium.ui.route.settings.pane

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.api.http.auth.HostKey
import app.podiumpodcasts.podium.api.http.auth.SavedLogin
import app.podiumpodcasts.podium.ui.component.layout.InfoLayout
import app.podiumpodcasts.podium.ui.component.settings.SettingsListItem
import app.podiumpodcasts.podium.ui.dialog.DeleteConfirmationDialog
import app.podiumpodcasts.podium.ui.helper.LocalLoginManager
import app.podiumpodcasts.podium.ui.route.settings.SettingsPaneKey
import kotlinx.serialization.Serializable

@SuppressLint("ParcelCreator")
@Serializable
class SettingsSavedLoginsKey : SettingsPaneKey()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSavedLoginsPane(
    navigationIcon: @Composable () -> Unit
) {
    val loginManager = LocalLoginManager.current
    val logins by loginManager.savedLogins.collectAsState(initial = null)
    var pendingRemoval by remember { mutableStateOf<HostKey?>(null) }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                navigationIcon = navigationIcon,

                title = {
                    Text(stringResource(R.string.route_settings_saved_logins))
                }
            )
        }
    ) { inset ->
        logins?.let { SavedLogins(it, Modifier.padding(inset), onRemove = { host -> pendingRemoval = host }) }
    }

    pendingRemoval?.let { host ->
        DeleteConfirmationDialog(
            onDismiss = { pendingRemoval = null },
            itemName = host.displayName
        ) {
            loginManager.forget(host)
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SavedLogins(
    entries: List<SavedLogin>,
    modifier: Modifier,
    onRemove: (HostKey) -> Unit
) {
    if(entries.isEmpty()) InfoLayout(
        modifier = modifier,
        icon = Icons.Rounded.Key,
        title = { stringResource(R.string.route_settings_saved_logins_empty_title) }
    ) {
        Text(stringResource(R.string.route_settings_saved_logins_empty_text))
    } else LazyColumn(
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),

        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)
    ) {
        itemsIndexed(
            items = entries,
            key = { _, login -> login.host.toString() }
        ) { index, (host, username) ->
            SettingsListItem(
                icon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                label = host.displayName,
                description = username,
                index = index,
                count = entries.size,
                trailingContent = {
                    Icon(Icons.Rounded.Delete, stringResource(R.string.route_settings_saved_logins_remove))
                },
                onClick = { onRemove(host) }
            )
        }
    }
}
