package me.red9.hand

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioManager
import android.media.ImageReader
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Display
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

/**
 * A second screen that nobody sees, so hand can work in one app while they use another. Android lets no normal app put others on such
 * a screen, but it does let its own shell. So a small helper holds it, [FarShell]: the same APK, started as the shell by a linked computer.
 * Reading and tapping there is still done by hand's own service. Without the helper everything happens on their screen.
 */
object Far {
    const val OPEN = 1; const val START = 2; const val KEY = 3; const val REST = 4; const val QUIT = 5
    @Volatile private var helper: IBinder? = null
    /** The hidden screen's number, 0 while there is none. */
    @Volatile private var id = 0
    @Volatile private var awake = false
    private var tired: Job? = null
    val ready get() = helper != null

    /** The helper has started and says hello. The one before it, if any, may go. */
    @Synchronized fun came(b: IBinder) {
        val old = helper
        gone(old); helper = b
        runCatching { b.linkToDeath({ gone(b) }, 0) }.onFailure { return gone(b) }
        if (old != null) runCatching { ask(old, QUIT) }
        if (BuildConfig.DEBUG) Log.i("hand", "far: the helper is here")
    }
    @Synchronized private fun gone(b: IBinder?) { if (b !== helper) return; helper = null; id = 0; awake = false; HandService.it?.at = 0 }

    private fun ask(b: IBinder, what: Int, vararg n: Int, text: String = ""): Pair<Int, String> {
        val i = Parcel.obtain(); val o = Parcel.obtain()
        try { i.writeInt(n.size); n.forEach(i::writeInt); i.writeString(text); b.transact(what, i, o, 0); o.readException(); return o.readInt() to o.readString().orEmpty() } finally { i.recycle(); o.recycle() }
    }
    private fun ask(what: Int, vararg n: Int, text: String = "") = helper?.let { b -> runCatching { ask(b, what, *n, text = text) }.onFailure { if (BuildConfig.DEBUG) Log.w("hand", "far", it) }.getOrNull() }

    /** Makes sure the hidden screen is there and on. Its number, or 0 when it cannot be had. */
    @Synchronized fun up(): Int {
        if (helper == null) return 0
        if (!awake) {
            val d = App.it.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val p = Point().also { @Suppress("DEPRECATION") d.getRealSize(it) }; val w = minOf(p.x, p.y); val h = maxOf(p.x, p.y)
            val k = minOf(1f, 720f / w) // everything keeps its place, with far fewer dots to draw
            val dpi = App.it.createDisplayContext(d).resources.configuration.densityDpi * k
            id = ask(OPEN, (w * k).toInt(), (h * k).toInt(), dpi.toInt())?.first ?: 0
            awake = id != 0
        }
        used()
        return id
    }
    fun box(): Rect? = App.it.getSystemService(DisplayManager::class.java).getDisplay(id)?.let { d -> Point().also { @Suppress("DEPRECATION") d.getRealSize(it) }.let { Rect(0, 0, it.x, it.y) } }

    /** Opens something on the hidden screen, or on theirs. An app that is open already moves there as it is. */
    fun start(i: Intent, theirs: Boolean): Boolean = ask(START, if (theirs) 0 else id, text = i.toUri(Intent.URI_INTENT_SCHEME))?.let { (ok, said) -> if (BuildConfig.DEBUG) Log.i("hand", "far: start ${i.component ?: i.data} $ok $said"); ok == 1 } == true
    fun key(code: Int) = ask(KEY, id, code)?.first == 1

    /** Two minutes after the last step the screen goes dark, so nothing is drawn for nobody. What was open there waits. */
    private fun used() {
        tired?.cancel()
        tired = Hub.scope.launch {
            do delay(120_000) while (Hub.task.value.isNotEmpty() || Hub.ask.value != null || Later.shown.value.isNotEmpty())
            HandService.it?.at = 0
            while (App.it.getSystemService(AudioManager::class.java).isMusicActive) delay(30_000) // it may be what they hear
            rest()
        }
    }
    @Synchronized fun rest() { if (awake) { ask(REST); awake = false } }

    /** Where the helper finds us. Only the shell gets an answer. */
    class Door : ContentProvider() {
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (Binder.getCallingUid() != 2000 && Binder.getCallingUid() != 0) return null
            came(extras?.getBinder("helper") ?: return null)
            return Bundle().apply { putBinder("hand", me); putString("apk", context!!.applicationInfo.sourceDir) }
        }
        override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun getType(u: Uri) = null
        override fun insert(u: Uri, v: ContentValues?) = null
        override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
        override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
        private companion object { val me = Binder() }
    }
}

/**
 * The helper. It runs as Android's shell, not as hand:
 * CLASSPATH=<hand's apk> app_process / me.red9.hand.FarShell <user>
 * It does five small things, for hand and nobody else.
 */
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi", "DiscouragedPrivateApi")
object FarShell {
    private const val HAND = "me.red9.hand"
    private val shell = AttributionSource.Builder(2000).setPackageName("com.android.shell").build()
    private class Us(c: Context) : ContextWrapper(c) {
        override fun getPackageName() = "com.android.shell"
        override fun getOpPackageName() = "com.android.shell"
        override fun getAttributionSource() = shell
        override fun getApplicationContext() = this
        override fun createPackageContext(p: String?, f: Int) = this
    }
    private var user = 0
    private var hand = -1 // its uid
    private lateinit var c: Context
    private lateinit var main: Handler
    private var screen: VirtualDisplay? = null
    private var reader: ImageReader? = null

    // public, own content only, turns with what is on it, what is on it ends with it, trusted, a group of its own, never locked, its own focus, and it takes no focus from their screen
    private val FLAGS = listOf(0, 3, 7, 8, 10, 11, 12, 14, 16).fold(0) { f, b -> f or (1 shl b) }

    @JvmStatic fun main(a: Array<String>) {
        user = a[0].toInt()
        Looper.prepareMainLooper(); main = Handler(Looper.getMainLooper())
        val t = Class.forName("android.app.ActivityThread")
        c = Us(t.getMethod("getSystemContext").invoke(t.getMethod("systemMain").invoke(null)) as Context)
        if (!hello()) { println("hand did not answer"); exitProcess(1) }
        println("ready"); System.out.flush()
        Looper.loop()
    }

    private fun hello(): Boolean = runCatching {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        val token = Binder()
        val holder = Class.forName("android.app.IActivityManager").getMethod("getContentProviderExternal", String::class.java, Int::class.java, IBinder::class.java, String::class.java).invoke(am, "$HAND.far", user, token, "hand") ?: return false
        val info = holder.javaClass.getField("info").get(holder) as android.content.pm.ProviderInfo
        check(info.packageName == HAND)
        hand = info.applicationInfo.uid
        val door = holder.javaClass.getField("provider").get(holder)
        val r = Class.forName("android.content.IContentProvider").getMethod("call", AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java)
            .invoke(door, shell, "$HAND.far", "hello", null, Bundle().apply { putBinder("helper", ear) }) as Bundle? ?: return false
        val apk = r.getString("apk")!!
        if (apk != System.getenv("CLASSPATH")) { // hand was updated, so the helper is too
            ProcessBuilder("sh", "-c", "exec setsid app_process / ${FarShell::class.java.name} $user >/dev/null 2>&1 </dev/null").apply { environment()["CLASSPATH"] = apk }.start(); exitProcess(0)
        }
        r.getBinder("hand")!!.linkToDeath({ main.post { back(2000) } }, 0)
        true
    }.onFailure { it.printStackTrace() }.getOrDefault(false)

    /** hand was updated or restarted. Unless they stopped it for good, find it again. */
    private fun back(ms: Long) {
        close()
        main.postDelayed({
            val stopped = runCatching { (c.packageManager.javaClass.getMethod("getApplicationInfoAsUser", String::class.java, Int::class.java, Int::class.java).invoke(c.packageManager, HAND, 0, user) as android.content.pm.ApplicationInfo).flags and android.content.pm.ApplicationInfo.FLAG_STOPPED != 0 }
            if (stopped.getOrNull() == true || ms > 600_000) exitProcess(0)
            if (stopped.isFailure || !hello()) back(ms * 2)
        }, ms)
    }

    private val ear = object : Binder() {
        override fun onTransact(what: Int, i: Parcel, o: Parcel?, flags: Int): Boolean {
            if (getCallingUid() != hand) return false
            val who = clearCallingIdentity()
            try {
                val n = IntArray(i.readInt()) { _ -> i.readInt() }; val text = i.readString().orEmpty()
                val (r, said) = when (what) {
                    Far.OPEN -> open(n[0], n[1], n[2]) to ""
                    Far.START -> run("cmd", "activity", "start-activity", "--user", "$user", "--display", "${n[0]}", text).let { (if (Regex("^(Error|Exception|java\\.|Security)", RegexOption.MULTILINE).containsMatchIn(it)) 0 else 1) to it.take(500) }
                    Far.KEY -> run("cmd", "input", "-d", "${n[0]}", "keyevent", "${n[1]}").let { 1 to it.take(200) }
                    Far.REST -> { screen?.let { s -> power(s.display.displayId, false); s.surface = null }; 1 to "" }
                    Far.QUIT -> { main.post { close(); exitProcess(0) }; 1 to "" }
                    else -> return false
                }
                o?.writeNoException(); o?.writeInt(r); o?.writeString(said)
            } catch (e: Throwable) { e.printStackTrace(); o?.setDataPosition(0); o?.writeNoException(); o?.writeInt(0); o?.writeString("$e") } finally { restoreCallingIdentity(who) }
            return true
        }
    }

    @Synchronized private fun open(w: Int, h: Int, dpi: Int): Int {
        screen?.let { s -> s.surface = reader!!.surface; power(s.display.displayId, true); return s.display.displayId }
        // someone has to take the pictures, or the apps would wait for ever to draw the next one
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply { setOnImageAvailableListener({ x -> runCatching { x.acquireLatestImage()?.close() } }, main) }
        val k = DisplayManager::class.java.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }
        val s = k.newInstance(c).createVirtualDisplay("hand", w, h, dpi, r.surface, FLAGS)
        screen = s; reader = r
        // its keyboard stays away: text goes straight into the field, and theirs must not close
        runCatching { val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!; Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", Int::class.java, Int::class.java).invoke(wm, s.display.displayId, 2) }.onFailure { it.printStackTrace() }
        return s.display.displayId
    }
    /** Dark is not enough: until it sleeps, Android keeps the whole phone awake for it. */
    private fun power(display: Int, on: Boolean) { runCatching {
        val pm = Class.forName("android.os.IPowerManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "power"))!!
        val all = Class.forName("android.os.IPowerManager").methods; val now = android.os.SystemClock.uptimeMillis()
        if (on) all.first { it.name == "wakeUpWithDisplayId" }.invoke(pm, now, 2, "hand", "com.android.shell", display)
        else all.first { it.name == "goToSleepWithDisplayId" }.invoke(pm, display, now, 0, 1)
    }.onFailure { it.printStackTrace(); Class.forName("android.os.IPowerManager").methods.filter { "leep" in it.name || "wakeUp" in it.name }.forEach(::println) } }

    @Synchronized private fun close() { screen?.release(); reader?.close(); screen = null; reader = null }

    private fun run(vararg a: String): String { val p = ProcessBuilder(*a).redirectErrorStream(true).start(); p.outputStream.close(); return p.inputStream.bufferedReader().readText().also { p.waitFor() }.trim() }
}
