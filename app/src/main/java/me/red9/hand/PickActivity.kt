package me.red9.hand

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/** Picks pictures or files, from the app or on top of any other app. */
class PickActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (b == null) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), 1)
    }

    @Deprecated("the plain platform call needs no extra library")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val clip = data?.clipData
        val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data?.data)
        if (result == RESULT_OK && uris.isNotEmpty()) attach(applicationContext, uris) { if (!intent.getBooleanExtra("in_app", false)) HandService.it?.let { s -> s.main.post { s.orb?.open_bar() } } }
        finish()
    }

    companion object {
        /** Copies each file in, so hand can still open it later. */
        fun attach(c: Context, uris: List<Uri>, then: () -> Unit = {}) = Hub.scope.launch(Dispatchers.IO) {
            for (u in uris.take(6)) runCatching {
                val name = c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
                val dir = File(c.filesDir, "attached").apply { mkdirs() }
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.delete() }
                val f = File(dir, name.replace(Regex("[^\\w.\\- ]"), "_").takeLast(80))
                c.contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
                val pic = c.contentResolver.getType(u)?.startsWith("image/") == true
                synchronized(Hub.attached) { Hub.attached += Attachment(name, f.path, if (pic) Pics.shrink(f.readBytes()) else null); while (Hub.attached.size > 12) Hub.attached.removeAt(0) }
                Hub.add('s', "attached $name")
            }.onFailure { Hub.note("could not attach that file: ${it.message}") }
            then()
        }
    }
}
