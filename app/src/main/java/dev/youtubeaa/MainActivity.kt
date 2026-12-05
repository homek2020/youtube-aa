package dev.youtubeaa

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.youtubeaa.auth.AuthManager
import dev.youtubeaa.debug.BrowserConnection
import dev.youtubeaa.debug.DebugScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var authManager: AuthManager
    private lateinit var connection: BrowserConnection

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        authManager = AuthManager(applicationContext)
        connection = BrowserConnection(this)

        // Without this the playback notification is hidden (playback itself still works)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AuthScreen(authManager, connection)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        connection.connect()
    }

    // Stay bound while the activity lives so audio keeps playing when it's in the background
    override fun onDestroy() {
        connection.disconnect()
        super.onDestroy()
    }
}

@Composable
fun AuthScreen(authManager: AuthManager, connection: BrowserConnection) {
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<AuthState>(AuthState.Checking) }

    LaunchedEffect(Unit) {
        state = if (authManager.isLoggedIn()) AuthState.LoggedIn else AuthState.LoggedOut
    }

    if (state == AuthState.LoggedIn) {
        DebugScreen(connection, onLogout = {
            scope.launch {
                authManager.logout()
                state = AuthState.LoggedOut
            }
        })
    } else Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        when (val s = state) {
            AuthState.Checking -> CircularProgressIndicator()

            AuthState.LoggedIn -> Unit

            AuthState.LoggedOut -> {
                Text("YouTube для Android Auto", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                Spacer(Modifier.height(32.dp))
                Button(onClick = {
                    scope.launch {
                        state = AuthState.Loading
                        try {
                            val dc = authManager.requestDeviceCode()
                            state = AuthState.AwaitingCode(
                                userCode = dc.userCode,
                                url = dc.verificationUrl,
                                interval = dc.interval,
                                deviceCode = dc.deviceCode
                            )

                            var interval = dc.interval.coerceAtLeast(1)
                            val deadline = System.currentTimeMillis() + dc.expiresIn * 1000L
                            while (System.currentTimeMillis() < deadline) {
                                delay(interval * 1000L)
                                val token = authManager.pollForToken(dc.deviceCode)
                                val access = token.accessToken
                                val refresh = token.refreshToken
                                if (access != null && refresh != null) {
                                    authManager.saveTokens(access, refresh, token.expiresIn ?: 3600)
                                    state = AuthState.LoggedIn
                                    return@launch
                                }
                                when (token.error) {
                                    null, "authorization_pending" -> Unit
                                    "slow_down" -> interval += 5
                                    else -> {
                                        state = AuthState.Error("Ошибка: ${token.error}")
                                        return@launch
                                    }
                                }
                            }
                            state = AuthState.Error("Время ожидания вышло")
                        } catch (e: Exception) {
                            state = AuthState.Error(e.message ?: "Неизвестная ошибка")
                        }
                    }
                }) { Text("Войти через Google") }
            }

            AuthState.Loading -> {
                CircularProgressIndicator()
                Spacer(Modifier.height(16.dp))
                Text("Получение кода...")
            }

            is AuthState.AwaitingCode -> {
                Text("Перейдите на:", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    s.url,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodyLarge
                )
                Spacer(Modifier.height(24.dp))
                Text("и введите код:", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    s.userCode,
                    fontSize = 48.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                    letterSpacing = 8.sp
                )
                Spacer(Modifier.height(24.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Ожидание подтверждения...", style = MaterialTheme.typography.bodyMedium)
                }
            }

            is AuthState.Error -> {
                Text(s.message, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                Spacer(Modifier.height(16.dp))
                Button(onClick = { state = AuthState.LoggedOut }) { Text("Попробовать снова") }
            }
        }
    }
}

sealed class AuthState {
    object Checking : AuthState()
    object LoggedIn : AuthState()
    object LoggedOut : AuthState()
    object Loading : AuthState()
    data class AwaitingCode(val userCode: String, val url: String, val interval: Int, val deviceCode: String) : AuthState()
    data class Error(val message: String) : AuthState()
}
