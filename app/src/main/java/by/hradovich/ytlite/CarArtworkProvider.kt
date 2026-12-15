package by.hradovich.ytlite

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.FileNotFoundException
import java.util.UUID

/** Android Auto читает локальные обложки. Во входящем URI нет URL, путей или данных аккаунта. */
class CarArtworkProvider : ContentProvider() {
    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" || (Binder.getCallingUid() != android.os.Process.myUid() &&
                callingPackage != "com.google.android.projection.gearhead")) throw FileNotFoundException()
        val src = images.get(uri) ?: throw FileNotFoundException()
        val ctx = requireNotNull(context)
        return openPipeHelper(uri, getType(uri), null, src) { pipe, _, _, _, url ->
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe).use { output ->
                    val request = ImageRequest.Builder(ctx).data(url).size(320).allowHardware(false).build()
                    val image = runBlocking { ctx.imageLoader.execute(request) }.drawable ?: return@use
                    image.toBitmap().compress(Bitmap.CompressFormat.JPEG, 90, output)
                }
            }
        }
    }

    companion object {
        private val images = LruCache<Uri, String>(2048)

        fun uri(source: String): Uri? {
            val url = source.toHttpUrlOrNull() ?: return null
            if (!url.isHttps || listOf(".ytimg.com", ".ggpht.com", ".googleusercontent.com").none {
                    url.host.endsWith(it)
                }) return null
            val key = UUID.nameUUIDFromBytes(source.toByteArray())
            return Uri.parse("content://${BuildConfig.APPLICATION_ID}.art/$key").also {
                images.put(it, Music.sized(source, 320))
            }
        }
    }
}
