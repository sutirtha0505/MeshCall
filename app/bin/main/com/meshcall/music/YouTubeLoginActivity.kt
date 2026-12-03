package com.meshcall.music

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.meshcall.meshGraph
import com.meshcall.ui.theme.MeshCallTheme
import java.io.File

/**
 * Sign in to YouTube once so yt-dlp can get past "confirm you're not a bot". The sign-in happens on
 * Google's own page; afterwards the youtube.com cookies are written to a cookies.txt that only this
 * app reads and passes to yt-dlp. Signing out deletes it.
 */
class YouTubeLoginActivity : ComponentActivity() {

    private var signedIn by mutableStateOf(false)

    @OptIn(ExperimentalMaterial3Api::class)
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        setContent {
            MeshCallTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(if (signedIn) "Signed in" else "Sign in to YouTube") },
                            navigationIcon = {
                                IconButton(onClick = { finish() }) { Icon(Icons.Rounded.Close, contentDescription = "Close") }
                            },
                            actions = {
                                TextButton(onClick = { saveAndFinish() }, enabled = signedIn) { Text("Done") }
                            },
                        )
                    },
                ) { padding ->
                    Column(Modifier.padding(padding).fillMaxSize()) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    // Google refuses sign-in from pages that announce an embedded WebView.
                                    settings.userAgentString = settings.userAgentString
                                        .replace("; wv", "")
                                        .replace(Regex("Version/\\d+\\.\\d+ "), "")
                                    cookies.setAcceptThirdPartyCookies(this, true)
                                    webViewClient = object : WebViewClient() {
                                        override fun onPageFinished(view: WebView, url: String) {
                                            signedIn = hasLoginCookies()
                                            // Back on YouTube with a session: done.
                                            if (signedIn && url.contains("youtube.com") && !url.contains("accounts.google")) saveAndFinish()
                                        }
                                    }
                                    loadUrl(LOGIN_URL)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    private fun hasLoginCookies(): Boolean {
        val c = CookieManager.getInstance().getCookie(YOUTUBE).orEmpty()
        return c.contains("SAPISID=") || c.contains("LOGIN_INFO=") || c.contains("__Secure-3PSID=")
    }

    private var saved = false

    private fun saveAndFinish() {
        if (saved) return
        saved = true
        CookieManager.getInstance().flush()
        val raw = CookieManager.getInstance().getCookie(YOUTUBE).orEmpty()
        val yt = meshGraph.music.youtube
        writeNetscapeCookies(raw, yt.cookiesFile)
        yt.signInChanged()
        finish()
    }

    private companion object {
        const val YOUTUBE = "https://www.youtube.com"
        const val LOGIN_URL = "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F"

        /**
         * WebView only hands out "name=value; ..." for a URL, without domains or expiry, so every
         * cookie is written for .youtube.com with a far-off expiry (yt-dlp refreshes what it needs).
         */
        fun writeNetscapeCookies(raw: String, file: File) {
            val expiry = System.currentTimeMillis() / 1000 + 365L * 24 * 3600
            val lines = raw.split(";").mapNotNull { part ->
                val kv = part.trim()
                val eq = kv.indexOf('=')
                if (eq <= 0) null else ".youtube.com\tTRUE\t/\tTRUE\t$expiry\t${kv.substring(0, eq)}\t${kv.substring(eq + 1)}"
            }
            if (lines.isEmpty()) return
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText("# Netscape HTTP Cookie File\n" + lines.joinToString("\n") + "\n")
            tmp.renameTo(file)
        }
    }
}
