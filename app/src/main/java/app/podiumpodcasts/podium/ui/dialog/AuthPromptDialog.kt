package app.podiumpodcasts.podium.ui.dialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.api.http.auth.AuthPrompt
import app.podiumpodcasts.podium.api.http.auth.AuthPromptAnswer
import app.podiumpodcasts.podium.api.http.auth.BasicCredentials
import app.podiumpodcasts.podium.ui.component.common.PasswordField
import app.podiumpodcasts.podium.ui.component.common.UsernameField
import app.podiumpodcasts.podium.ui.helper.LocalLoginManager

// Realms are server-controlled text; keep a hostile or verbose one from taking over the dialog.
private const val MAX_REALM_LENGTH = 80

@Composable
fun AuthPromptDialogHost() {
    val logins = LocalLoginManager.current
    val prompt by logins.current.collectAsState()

    prompt?.let { current ->
        key(current.id) {
            CredentialsDialog(
                prompt = current,
                onLogIn = { logins.answer(current, AuthPromptAnswer.LogIn(it)) },
                onCancel = { logins.answer(current, AuthPromptAnswer.Cancel) }
            )
        }
    }
}

@Composable
private fun CredentialsDialog(
    prompt: AuthPrompt,
    onLogIn: (BasicCredentials) -> Unit,
    onCancel: () -> Unit
) {
    var username by rememberSaveable { mutableStateOf(prompt.username.orEmpty()) }
    // Not saveable: the password stays out of the saved instance state.
    var password by remember { mutableStateOf("") }

    val validUsername = BasicCredentials.isValidUsername(username)
    val usernameError = if(validUsername) null else stringResource(R.string.dialog_auth_username_invalid)
    val canLogIn = validUsername && (username.isNotEmpty() || password.isNotEmpty())
    val logIn = { if(canLogIn) onLogIn(BasicCredentials(username, password)) }

    AlertDialog(
        // Cancel pauses prompts for this host, so an outside tap must not trigger it.
        properties = DialogProperties(dismissOnClickOutside = false),
        onDismissRequest = onCancel,
        icon = { Icon(if(prompt.unencrypted) Icons.Rounded.LockOpen else Icons.Rounded.Lock, null) },
        title = { Text(stringResource(R.string.dialog_auth_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PromptExplanation(prompt)
                UsernameField(username, { username = it }, Modifier.fillMaxWidth(), usernameError)
                PasswordField(password, { password = it }, Modifier.fillMaxWidth(), onDone = logIn)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.common_action_abort)) }
        },
        confirmButton = {
            Button(enabled = canLogIn, onClick = logIn) { Text(stringResource(R.string.common_action_login)) }
        }
    )
}

@Composable
private fun PromptExplanation(prompt: AuthPrompt) {
    Text(stringResource(R.string.dialog_auth_text, prompt.host.displayName))

    prompt.realm?.trim()?.takeIf { it.isNotEmpty() }?.let { realm ->
        val shown = if(realm.length > MAX_REALM_LENGTH) realm.take(MAX_REALM_LENGTH) + "…" else realm
        Text(stringResource(R.string.dialog_auth_server_message, shown))
    }

    if(prompt.unencrypted) Text(
        text = stringResource(R.string.dialog_auth_unencrypted),
        color = MaterialTheme.colorScheme.error
    )

    if(prompt.previousRejected) Text(
        text = stringResource(R.string.dialog_auth_previous_rejected),
        color = MaterialTheme.colorScheme.error
    )
}
