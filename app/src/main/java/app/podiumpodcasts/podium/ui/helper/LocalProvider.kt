package app.podiumpodcasts.podium.ui.helper

import androidx.compose.runtime.compositionLocalOf
import app.podiumpodcasts.podium.SettingsRepository
import app.podiumpodcasts.podium.api.db.AppDatabase
import app.podiumpodcasts.podium.api.http.ContentHttp
import app.podiumpodcasts.podium.api.http.auth.LoginManager

val LocalDatabase = compositionLocalOf<AppDatabase> { null!! }
val LocalSettingsRepository = compositionLocalOf<SettingsRepository> { null!! }
val LocalContentHttp = compositionLocalOf<ContentHttp> { null!! }
val LocalLoginManager = compositionLocalOf<LoginManager> { null!! }