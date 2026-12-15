package by.hradovich.ytlite

import android.app.AlertDialog
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.text.InputType
import android.util.AtomicFile
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object MusicProxySettings {
    private const val KEY_ALIAS = "ytlite.music_proxy"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private val worker = Executors.newSingleThreadExecutor()

    private data class Endpoint(val address: String, val login: String) {
        fun associatedData() = JSONArray().put(address).put(login).toString().toByteArray()
    }

    @Volatile private var endpoint: Endpoint? = null
    val unavailable: Boolean get() = endpoint != null && MusicProxy.route == null

    fun init(ctx: Context) {
        endpoint = null
        MusicProxy.route = runCatching {
            val settings = JSONObject(file(ctx).readFully().toString(Charsets.UTF_8))
            val address = settings.optString("address")
            if (address.isEmpty()) return@runCatching null
            val saved = Endpoint(address, settings.getString("login"))
            endpoint = saved
            val password = if (settings.has("password")) decrypt(saved, settings) else ""
            MusicRoute(saved.address, saved.login, password, settings.optString("playbackAccountId").ifBlank { null })
        }.getOrNull()
    }

    fun show(act: MainActivity, changed: () -> Unit) {
        val saved = endpoint
        val fields = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        fields.addView(TextView(act).apply { setText(R.string.music_proxy_description) })

        fun field(hint: Int, type: Int, value: String = "") = EditText(act).apply {
            setHint(hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or type
            setText(value)
            isSaveEnabled = false
            fields.addView(this)
        }

        val address = field(R.string.music_proxy_address, InputType.TYPE_TEXT_VARIATION_URI, saved?.address.orEmpty())
        val login = field(R.string.music_proxy_login, InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, saved?.login.orEmpty())
        val password = field(R.string.music_proxy_password, InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val account = Auth.active?.takeIf { Auth.loggedIn }
        val useAccount = CheckBox(act).apply {
            text = if (account == null) act.getString(R.string.music_proxy_login_needed)
                else act.getString(R.string.music_proxy_use_account, account.name.ifBlank { act.getString(R.string.account) })
            isEnabled = account != null
            isChecked = MusicProxy.route?.accountFor(account?.id) != null
            isSaveEnabled = false
            fields.addView(this)
        }
        // Согласие на авторизацию для старого адреса нельзя переносить на другой прокси.
        address.doAfterTextChanged { useAccount.isChecked = false }
        login.doAfterTextChanged { useAccount.isChecked = false }
        fields.addView(TextView(act).apply { setText(R.string.music_proxy_account_hint) })
        val status = TextView(act).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            if (saved != null && MusicProxy.route == null) setText(R.string.music_proxy_load_error)
        }
        fields.addView(status)

        val dialog = AlertDialog.Builder(act)
            .setTitle(R.string.music_proxy_title)
            .setView(ScrollView(act).apply { addView(fields) })
            .setPositiveButton(R.string.music_proxy_check_save, null)
            .setNeutralButton(R.string.music_proxy_disable, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        dialog.setOnDismissListener { password.text.clear() }
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val disable = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        disable.isEnabled = saved != null
        val ctx = act.applicationContext

        fun submit(progress: Int, operation: () -> Int?) {
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)
            useAccount.isEnabled = false
            for (view in listOf(save, disable, cancel, address, login, password)) view.isEnabled = false
            status.setText(progress)
            worker.execute {
                val error = operation()
                act.runOnUiThread {
                    if (act.isDestroyed || act.isFinishing || !dialog.isShowing) return@runOnUiThread
                    if (error == null) {
                        dialog.dismiss()
                        changed()
                    } else {
                        status.setText(error)
                        dialog.setCancelable(true)
                        dialog.setCanceledOnTouchOutside(true)
                        for (view in listOf(save, cancel, address, login, password)) view.isEnabled = true
                        disable.isEnabled = endpoint != null
                        useAccount.isEnabled = account != null
                    }
                }
            }
        }

        save.setOnClickListener {
            val candidate = Endpoint(address.text.toString().trim(), login.text.toString())
            val secret = password.text.toString()
            val accountId = account?.id?.takeIf { useAccount.isChecked }
            submit(R.string.music_proxy_checking) { checkAndSave(ctx, candidate, secret, accountId) }
        }
        disable.setOnClickListener {
            submit(R.string.music_proxy_saving) {
                runCatching {
                    write(ctx, JSONObject())
                    endpoint = null
                    MusicProxy.route = null
                }.exceptionOrNull()?.let { R.string.music_proxy_save_error }
            }
        }
    }

    private fun checkAndSave(ctx: Context, candidate: Endpoint, password: String, accountId: String?): Int? {
        val route = runCatching { MusicRoute(candidate.address, candidate.login, password, accountId) }
            .getOrElse { return R.string.music_proxy_invalid }
        runCatching { route.check() }.getOrElse { return R.string.music_proxy_check_error }
        if (accountId != null && (Auth.active?.id != accountId || !Auth.loggedIn)) return R.string.music_proxy_login_needed
        return runCatching {
            val saved = candidate.copy(address = route.address)
            val settings = JSONObject().put("address", saved.address).put("login", saved.login)
            if (accountId != null) settings.put("playbackAccountId", accountId)
            if (password.isNotEmpty()) encrypt(saved, password, settings)
            write(ctx, settings)
            endpoint = saved
            MusicProxy.route = route
        }.exceptionOrNull()?.let { R.string.music_proxy_save_error }
    }

    private fun file(ctx: Context) = AtomicFile(File(ctx.noBackupFilesDir, "music_proxy.json"))

    private fun write(ctx: Context, settings: JSONObject) {
        val file = file(ctx)
        val data = settings.toString().toByteArray()
        val output = file.startWrite()
        try {
            output.write(data)
            output.fd.sync()
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
        file.finishWrite(output)
        check(file.readFully().contentEquals(data))
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private fun encrypt(endpoint: Endpoint, password: String, settings: JSONObject) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        cipher.updateAAD(endpoint.associatedData())
        settings.put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
        settings.put("password", Base64.encodeToString(cipher.doFinal(password.toByteArray()), Base64.NO_WRAP))
    }

    private fun decrypt(endpoint: Endpoint, settings: JSONObject): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val iv = Base64.decode(settings.getString("iv"), Base64.NO_WRAP)
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, iv))
        cipher.updateAAD(endpoint.associatedData())
        return cipher.doFinal(Base64.decode(settings.getString("password"), Base64.NO_WRAP)).toString(Charsets.UTF_8)
    }
}
