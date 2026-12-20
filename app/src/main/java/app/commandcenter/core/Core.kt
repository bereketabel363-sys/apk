package app.commandcenter.core

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** AES-256-GCM with a key that lives in the Android Keystore (never leaves secure hardware/TEE). */
object Crypto {
    private const val ALIAS = "cc_master_key"
    private const val PREFIX = "e1:"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build()
        )
        return g.generateKey()
    }

    fun enc(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            PREFIX + Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
        } catch (t: Throwable) { plain }
    }

    fun dec(s: String): String {
        if (!s.startsWith(PREFIX)) return s
        return try {
            val raw = Base64.decode(s.removePrefix(PREFIX), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            String(c.doFinal(raw, 12, raw.size - 12))
        } catch (t: Throwable) { "" }
    }
}

object Prefs {
    lateinit var sp: SharedPreferences
    fun init(ctx: Context) { sp = ctx.getSharedPreferences("cc_prefs", Context.MODE_PRIVATE) }

    private fun bool(k: String, d: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getBoolean(k, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) { sp.edit().putBoolean(k, value).apply() }
    }
    private fun str(k: String, d: String) = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getString(k, d) ?: d
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) { sp.edit().putString(k, value).apply() }
    }

    var preferredModel by str("preferredModel", "auto")   // auto | qwen | smol | custom | gemini | groq | custom_api
    var autoFallback by bool("autoFallback", true)
    var onlineEnabled by bool("onlineEnabled", true)
    var cloudApproval by bool("cloudApproval", true)        // ask before text leaves the phone
    var approveSensitive by bool("approveSensitive", true)  // ask before every phone-control action
    var privateMode by bool("privateMode", false)
    var appLock by bool("appLock", false)
    var dailySummary by bool("dailySummary", false)
    var alertsOn by bool("alertsOn", false)
    var speakReplies by bool("speakReplies", false)
    var voiceLang by str("voiceLang", "")
    var geminiModel by str("geminiModel", "gemini-2.5-flash")
    var groqModel by str("groqModel", "llama-3.1-8b-instant")
    var customUrl by str("customUrl", "")            // OpenAI-compatible base URL, e.g. https://openrouter.ai/api/v1
    var customModel by str("customModel", "")
    var folders by str("folders", "")                // newline-separated SAF tree URIs

    // API keys are stored AES-GCM-encrypted with the Keystore key.
    fun secret(k: String): String = Crypto.dec(sp.getString("s_$k", "") ?: "")
    fun setSecret(k: String, v: String) { sp.edit().putString("s_$k", Crypto.enc(v.trim())).apply() }

    fun getLong(k: String, d: Long = 0L) = sp.getLong(k, d)
    fun putLong(k: String, v: Long) { sp.edit().putLong(k, v).apply() }
}

object Lock {
    @Volatile var unlocked = false
    private var fails = 0
    private var lockedUntil = 0L

    fun hasPin() = Prefs.sp.getString("pin_hash", "").orEmpty().isNotEmpty()

    private fun hash(pin: String, salt: ByteArray): String {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return Base64.encodeToString(f.generateSecret(PBEKeySpec(pin.toCharArray(), salt, 20000, 256)).encoded, Base64.NO_WRAP)
    }

    fun setPin(pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        Prefs.sp.edit().putString("pin_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("pin_hash", hash(pin, salt)).apply()
        Prefs.appLock = true
    }

    fun clearPin() { Prefs.sp.edit().remove("pin_hash").remove("pin_salt").apply(); Prefs.appLock = false }

    /** returns null on success, otherwise a message. */
    fun verify(pin: String): String? {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return "Too many attempts. Wait ${(lockedUntil - now) / 1000 + 1}s."
        val salt = Base64.decode(Prefs.sp.getString("pin_salt", "") ?: "", Base64.NO_WRAP)
        return if (hash(pin, salt) == Prefs.sp.getString("pin_hash", "")) {
            fails = 0; unlocked = true; null
        } else {
            fails++
            if (fails >= 5) { lockedUntil = now + 30_000; fails = 0 }
            "Wrong PIN"
        }
    }
}

object Net {
    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}

// ---------- Approval gate (tool execution approval + cloud upload approval) ----------

class ApprovalReq(
    val title: String,
    val detail: String,
    val sessionKey: String?,
    val result: CompletableDeferred<Boolean> = CompletableDeferred()
) { var allowSession = false }

object Approvals {
    val pending = MutableStateFlow<ApprovalReq?>(null)
    private val mutex = Mutex()
    private val sessionAllowed = mutableSetOf<String>()

    suspend fun request(title: String, detail: String, sessionKey: String? = null): Boolean {
        if (sessionKey != null && sessionKey in sessionAllowed) return true
        return mutex.withLock {
            val req = ApprovalReq(title, detail, sessionKey)
            pending.value = req
            val ok = req.result.await()
            pending.value = null
            if (ok && req.allowSession && sessionKey != null) sessionAllowed.add(sessionKey)
            ok
        }
    }

    fun resolve(req: ApprovalReq, allow: Boolean, forSession: Boolean) {
        req.allowSession = forSession
        req.result.complete(allow)
    }
}

// ---------- Runtime permission bridge (the Activity registers the launcher) ----------

object Perms {
    var launcher: ((String) -> Unit)? = null
    private var waiting: CompletableDeferred<Boolean>? = null

    fun has(ctx: Context, p: String): Boolean {
        if (p == android.Manifest.permission.POST_NOTIFICATIONS && Build.VERSION.SDK_INT < 33) return true
        return ContextCompat.checkSelfPermission(ctx, p) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    suspend fun ensure(ctx: Context, p: String): Boolean {
        if (has(ctx, p)) return true
        val d = CompletableDeferred<Boolean>()
        waiting = d
        withContext(Dispatchers.Main) { launcher?.invoke(p) ?: d.complete(false) }
        return d.await()
    }

    fun onResult(granted: Boolean) { waiting?.complete(granted); waiting = null }
}
