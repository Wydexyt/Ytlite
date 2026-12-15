package by.hradovich.ytlite

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal object MusicFallbackSettings {
    internal fun primaryAddress(saved: String?) = saved?.takeIf { it.isNotBlank() } ?: "https://yt.chocolatemoo53.com"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("audio_servers", Context.MODE_PRIVATE)

    fun init(ctx: Context) {
        val p = prefs(ctx)
        if (!p.getBoolean("enabled", false)) return
        MusicFallback.current = runCatching {
            config(p.getString("primary", "").orEmpty(), p.getString("secondary", "").orEmpty(),
                p.getBoolean("piped", false))
        }.getOrElse { MusicFallback(emptyList()) }
    }

    private fun config(primary: String, secondary: String, piped: Boolean) = MusicFallback(buildList {
        add(AudioServer.parse(primary))
        if (secondary.isNotBlank()) add(AudioServer.parse(secondary, piped))
    })

    fun show(act: MainActivity, changed: () -> Unit) {
        val p = prefs(act)
        val fields = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(TextView(act).apply { setText(R.string.music_fallback_description) })
        }
        fun field(key: String, hint: Int) = EditText(act).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setHint(hint)
            val saved = p.getString(key, null)
            setText(if (key == "primary") primaryAddress(saved) else saved.orEmpty())
            fields.addView(this)
        }
        val primary = field("primary", R.string.music_fallback_primary)
        val secondary = field("secondary", R.string.music_fallback_secondary)
        val piped = CheckBox(act).apply {
            setText(R.string.music_fallback_piped)
            isChecked = p.getBoolean("piped", false)
            fields.addView(this)
        }
        val dialog = AlertDialog.Builder(act)
            .setTitle(R.string.music_fallback_title)
            .setView(ScrollView(act).apply { addView(fields) })
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.music_proxy_disable) { _, _ ->
                p.edit().putBoolean("enabled", false).apply()
                MusicFallback.current = MusicFallback(emptyList())
                changed()
            }
            .setPositiveButton(R.string.save, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val first = primary.text.toString().trim()
            val second = secondary.text.toString().trim()
            val config = runCatching { config(first, second, piped.isChecked) }.getOrElse {
                val bad = if (runCatching { AudioServer.parse(first) }.isFailure) primary else secondary
                bad.error = act.getString(R.string.music_fallback_invalid)
                bad.requestFocus()
                return@setOnClickListener
            }
            p.edit().putString("primary", first).putString("secondary", second)
                .putBoolean("piped", piped.isChecked).putBoolean("enabled", true).apply()
            if (config.servers != MusicFallback.current.servers) {
                MusicFallback.current = config
                changed()
            }
            dialog.dismiss()
        }
    }
}
