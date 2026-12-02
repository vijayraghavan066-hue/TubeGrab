package com.vj.tidy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Connected cloud accounts, kept on this phone only, encrypted with a key held in Android's Keystore
 * (the key can't be copied off the phone). Access is READ-ONLY: Phone Tidy can list your cloud files
 * and their fingerprints, but can't change or delete anything there.
 */
data class CloudAccount(
    val id: String,
    val provider: String,      // "google"
    val email: String,
    val refreshToken: String,
    val accessToken: String = "",
    val expiresAt: Long = 0,
    val lastIndexed: Long = 0,
    val fileCount: Int = 0,
) {
    fun toJson() = JSONObject().put("id", id).put("provider", provider).put("email", email)
        .put("refresh", refreshToken).put("access", accessToken).put("exp", expiresAt)
        .put("indexed", lastIndexed).put("count", fileCount)

    companion object {
        fun fromJson(o: JSONObject) = CloudAccount(
            o.getString("id"), o.getString("provider"), o.getString("email"), o.getString("refresh"),
            o.optString("access"), o.optLong("exp"), o.optLong("indexed"), o.optInt("count"),
        )
    }
}

object SecureStore {
    private const val ALIAS = "phone-tidy-cloud"
    private const val PREFS = "cloud_secure"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun put(c: Context, name: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val enc = cipher.doFinal(value.toByteArray())
        val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(enc, Base64.NO_WRAP)
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(name, blob).apply()
    }

    fun get(c: Context, name: String): String? = runCatching {
        val blob = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(name, null) ?: return null
        val (iv, enc) = blob.split(":").map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        String(cipher.doFinal(enc))
    }.getOrNull()
}

object CloudAccounts {
    private val _list = MutableStateFlow<List<CloudAccount>>(emptyList())
    val list: StateFlow<List<CloudAccount>> = _list.asStateFlow()

    fun load(c: Context) {
        val raw = SecureStore.get(c, "accounts") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        _list.value = (0 until arr.length()).map { CloudAccount.fromJson(arr.getJSONObject(it)) }
    }

    @Synchronized
    fun save(c: Context, a: CloudAccount) {
        val next = _list.value.filter { it.id != a.id && !(it.provider == a.provider && it.email == a.email) } + a
        persist(c, next)
    }

    @Synchronized
    fun remove(c: Context, a: CloudAccount) {
        persist(c, _list.value.filter { it.id != a.id })
        CloudIndex.delete(c, a)
    }

    private fun persist(c: Context, accounts: List<CloudAccount>) {
        _list.value = accounts
        SecureStore.put(c, "accounts", JSONArray(accounts.map { it.toJson() }).toString())
    }
}

/** The OAuth "app" identity you create once in Google Cloud Console (Desktop app type). Stored encrypted. */
object GoogleClient {
    fun id(c: Context) = SecureStore.get(c, "google_client_id").orEmpty()
    fun secret(c: Context) = SecureStore.get(c, "google_client_secret").orEmpty()
    fun isSet(c: Context) = id(c).endsWith(".apps.googleusercontent.com") && secret(c).isNotBlank()
    fun set(c: Context, id: String, secret: String) {
        SecureStore.put(c, "google_client_id", id.trim())
        SecureStore.put(c, "google_client_secret", secret.trim())
    }
}

/**
 * Google sign-in through your normal browser (no Google SDK in the app):
 * OAuth 2.0 with PKCE, redirect to a one-time listener on this phone (127.0.0.1).
 */
object GoogleAuth {
    /** Read-only scopes. Drive: file names, sizes and fingerprints only (no file contents). */
    const val SCOPES = "openid email https://www.googleapis.com/auth/drive.metadata.readonly"

    private const val AUTH = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN = "https://oauth2.googleapis.com/token"

    suspend fun signIn(c: Context): CloudAccount = withContext(Dispatchers.IO) {
        require(GoogleClient.isSet(c)) { "Set up the Google client first" }
        val verifier = randomString(64)
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val state = randomString(24)

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val redirect = "http://127.0.0.1:${server.localPort}"
            val url = AUTH + "?" + form(
                "client_id" to GoogleClient.id(c),
                "redirect_uri" to redirect,
                "response_type" to "code",
                "scope" to SCOPES,
                "code_challenge" to challenge,
                "code_challenge_method" to "S256",
                "state" to state,
                "access_type" to "offline",
                "prompt" to "consent select_account",
            )
            NetLog.add(c, "Google sign-in → accounts.google.com (in your browser)")
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

            // Wait (up to 5 min) for the browser to come back with the code
            val params = withTimeout(5 * 60_000L) { awaitRedirect(server) }
            check(params["state"] == state) { "Sign-in didn't match — try again" }
            params["error"]?.let { error("Google said: $it") }
            val code = params["code"] ?: error("No code from Google")

            NetLog.add(c, "Google sign-in → oauth2.googleapis.com (token)")
            val tok = post(
                TOKEN,
                "client_id" to GoogleClient.id(c),
                "client_secret" to GoogleClient.secret(c),
                "code" to code,
                "code_verifier" to verifier,
                "redirect_uri" to redirect,
                "grant_type" to "authorization_code",
            )
            val refresh = tok.optString("refresh_token").ifBlank { error("Google didn't give offline access — try again") }
            val email = emailFromIdToken(tok.optString("id_token")) ?: "Google account"
            CloudAccount(
                id = UUID.randomUUID().toString(),
                provider = "google",
                email = email,
                refreshToken = refresh,
                accessToken = tok.getString("access_token"),
                expiresAt = System.currentTimeMillis() + tok.optLong("expires_in", 3600) * 1000,
            ).also { CloudAccounts.save(c, it) }
        }
    }

    /** Returns a valid access token, refreshing it if needed. */
    fun accessToken(c: Context, a: CloudAccount): String {
        if (a.accessToken.isNotBlank() && a.expiresAt > System.currentTimeMillis() + 60_000) return a.accessToken
        NetLog.add(c, "Google → oauth2.googleapis.com (refresh sign-in for ${a.email})")
        val tok = post(
            TOKEN,
            "client_id" to GoogleClient.id(c),
            "client_secret" to GoogleClient.secret(c),
            "refresh_token" to a.refreshToken,
            "grant_type" to "refresh_token",
        )
        val access = tok.getString("access_token")
        CloudAccounts.save(c, a.copy(accessToken = access, expiresAt = System.currentTimeMillis() + tok.optLong("expires_in", 3600) * 1000))
        return access
    }

    private fun awaitRedirect(server: ServerSocket): Map<String, String> {
        while (true) {
            server.accept().use { s ->
                val line = s.getInputStream().bufferedReader().readLine().orEmpty() // GET /?code=...&state=... HTTP/1.1
                val target = line.split(" ").getOrNull(1).orEmpty()
                val query = target.substringAfter('?', "")
                val body = "<html><body style='font-family:sans-serif;padding:40px'><h2>✅ Done</h2>" +
                    "<p>You can close this tab and go back to Phone Tidy.</p></body></html>"
                s.getOutputStream().write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n$body").toByteArray()
                )
                if (query.isNotEmpty()) {
                    return query.split('&').associate {
                        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                    }
                }
                // e.g. a favicon request: keep waiting
            }
        }
    }

    private fun post(url: String, vararg fields: Pair<String, String>): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.outputStream.use { it.write(form(*fields).toByteArray()) }
        val code = conn.responseCode
        val ok = code in 200..299
        val text = (if (ok) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        if (!ok) {
            val err = runCatching { JSONObject(text).optString("error") }.getOrNull()
            if (err == "invalid_grant") throw SignInExpired()
            error("Google sign-in failed ($code${if (err.isNullOrBlank()) "" else ": $err"})")
        }
        return JSONObject(text)
    }

    private fun emailFromIdToken(jwt: String): String? = runCatching {
        val payload = jwt.split('.')[1]
        JSONObject(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))).getString("email")
    }.getOrNull()

    private fun form(vararg p: Pair<String, String>) =
        p.joinToString("&") { (k, v) -> URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8") }

    private fun randomString(bytes: Int): String = b64url(ByteArray(bytes).also { SecureRandom().nextBytes(it) })
    private fun b64url(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}

/** Google revoked or expired the sign-in (e.g. password changed, or the 7-day limit in Testing mode). */
class SignInExpired : Exception("Sign-in expired — remove the account and add it again")
