package me.red9.hand

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/** Asks our own server for a newer hand when the app is opened. Android only takes it when it is signed with the same key. */
object Update {
    var from = "https://fdroid.red9.me/hand"
    class New(val code: Int, val name: String, val file: String)
    val new = MutableStateFlow<New?>(null)
    /** What it is busy with, or what went wrong. */
    val state = MutableStateFlow("")
    private var job: Job? = null

    /** No internet, or nothing new: then there is nothing to say. */
    fun check() { Hub.scope.launch(Dispatchers.IO) { runCatching {
        val o = get("latest.json").use { JSONObject(it.body!!.string()) }
        new.value = New(o.getInt("code"), o.getString("name"), o.getString("file")).takeIf { it.code > BuildConfig.VERSION_CODE }
    } } }

    private fun get(file: String) = Hub.http.newCall(Request.Builder().url("$from/$file").build()).execute().also { if (!it.isSuccessful) { it.close(); throw IOException("the server said ${it.code}") } }

    fun go(c: Context) {
        val n = new.value ?: return
        if (job?.isActive == true) return
        if (Hub.call.value != Call.OFF || Hub.task.value.isNotEmpty()) { state.value = "finish the call or job first, then tap again"; return }
        val pm = App.it.packageManager
        if (!pm.canRequestPackageInstalls()) {
            state.value = "allow hand to install apps, come back and tap again"
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")))
            return
        }
        state.value = "downloading"
        job = Hub.scope.launch(Dispatchers.IO) {
            val all = pm.packageInstaller; var id = -1
            try {
                val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                p.setAppPackageName(App.it.packageName); p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                id = all.createSession(p)
                all.openSession(id).use { s ->
                    get(n.file).use { r ->
                        val body = r.body!!; val size = body.contentLength(); val b = ByteArray(1 shl 16); var at = 0L
                        s.openWrite("hand", 0, size).use { out -> body.byteStream().let { i -> while (true) { val k = i.read(b); if (k < 0) break; out.write(b, 0, k); at += k; if (size > 0) state.value = "downloading, ${at * 100 / size}%" } }; s.fsync(out) }
                    }
                    state.value = "installing. hand closes for a moment"
                    s.commit(answer().intentSender)
                }
            } catch (e: Exception) { if (id >= 0) runCatching { all.abandonSession(id) }; state.value = "stopped: ${e.message}. tap to try again" }
        }
    }

    /** Android says how it went. When it wants a yes from them, it brings its own window. */
    private fun answer(): PendingIntent {
        val a = "${App.it.packageName}.UPDATE"
        App.it.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, 1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    state.value = "android asks if you want it"
                    i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                } else { c.unregisterReceiver(this); state.value = "not installed: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "android said no"}. tap to try again" }
            }
        }, IntentFilter(a), Context.RECEIVER_NOT_EXPORTED)
        return PendingIntent.getBroadcast(App.it, 0, Intent(a).setPackage(App.it.packageName), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }
}
