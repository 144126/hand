package me.red9.hand

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/** The one service: eyes, fingers, floating button, and the process that keeps a call alive. */
class HandService : AccessibilityService() {
    companion object { @Volatile var it: HandService? = null }

    val main = Handler(Looper.getMainLooper())
    val eyes = Eyes(this)
    val hands = Hands(this, eyes)
    val phone by lazy { Phone(this) }
    var orb: Orb? = null
        private set

    @Volatile var last_event = 0L
    @Volatile var last_window = 0L
    @Volatile var last_scroll = 0L
    private var toast_text = ""
    private var toast_at = 0L
    /** When each app last showed a message or notification: the only way some of them say "done". */
    val spoke = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val names = java.util.concurrent.ConcurrentHashMap<String, String>()

    class Note(val app: String, val text: String, val at: Long, val n: Notification?)
    /** Notifications since the service started, newest first. */
    val notes = ArrayDeque<Note>()

    override fun onServiceConnected() {
        it = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("call", "live call", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("ask", "questions and results", NotificationManager.IMPORTANCE_HIGH))
        orb = Orb(this); phone.forget_apps()
        Loops.load(); Link.start()
        registerReceiver(apps, IntentFilter().apply { listOf(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_REPLACED).forEach(::addAction); addDataScheme("package") })
        Hub.scope.launch { // one place decides if we are in the foreground
            combine(Hub.call, Hub.task) { c, t -> (c != Call.OFF) to t }.collect { (calling, task) -> foreground(calling, task) }
        }
    }

    override fun onDestroy() {
        it = null
        runCatching { unregisterReceiver(apps) }
        Later.clear()
        Voice.end()
        Worker.stop("")
        orb?.remove()
        super.onDestroy()
    }

    private val apps = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val pkg = i.data?.schemeSpecificPart ?: return
            names.remove(pkg); phone.forget_apps()
            val newer = i.getBooleanExtra(Intent.EXTRA_REPLACING, false)
            if (i.action == Intent.ACTION_PACKAGE_REMOVED && !newer) Later.removed(pkg)
            if (pkg != packageName && (i.action == Intent.ACTION_PACKAGE_REPLACED || i.action == Intent.ACTION_PACKAGE_ADDED && !newer)) Later.installed(pkg, app_name(pkg), i.action == Intent.ACTION_PACKAGE_REPLACED)
        }
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return note_or_toast(e)
        if (e.packageName == packageName && !Hub.app_open.value) return // our button and caption; with the app open they are gone, and it counts like any app
        if (e.displayId >= 0 && e.displayId != at) return // the other screen has nothing to do with it
        last_event = SystemClock.uptimeMillis()
        when (e.eventType) { AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> last_window = last_event; AccessibilityEvent.TYPE_VIEW_SCROLLED -> last_scroll = last_event }
    }

    private fun note_or_toast(e: AccessibilityEvent) {
        val text = e.text.joinToString(" ").trim()
        e.packageName?.let { spoke[it.toString()] = SystemClock.uptimeMillis() }
        if (e.className?.contains("Toast") == true) { toast_text = text; toast_at = SystemClock.uptimeMillis(); return }
        val n = e.parcelableData as? Notification
        if (n != null && (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 || e.packageName == packageName) return
        val x = n?.extras
        val title = x?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (x?.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x?.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val full = listOf(title, body).filter { it.isNotBlank() }.joinToString(": ").ifEmpty { text }
        if (full.isBlank()) return
        synchronized(notes) {
            val app = app_name(e.packageName?.toString().orEmpty())
            notes.removeAll { it.app == app && it.text == full }
            notes.addFirst(Note(app, full, System.currentTimeMillis(), n))
            while (notes.size > 40) notes.removeLast()
        }
        Later.noted(app_name(e.packageName?.toString().orEmpty()), full)
    }

    fun toast(): String? = toast_text.takeIf { it.isNotEmpty() && SystemClock.uptimeMillis() - toast_at < 3500 }

    fun app_name(pkg: String): String = names.getOrPut(pkg) {
        runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
    }

    /** Which screen hand works on: 0 is theirs, anything else the hidden one, see [Far]. */
    @Volatile var at = 0
    /** Does something on one of the screens and goes back to where it was. Only with the hands busy. */
    inline fun <T> on(place: Int, f: () -> T): T { val was = at; at = place; try { return f() } finally { if (at == place) at = was } }

    fun display_box(): Rect = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    /** The size of the screen hand works on. */
    fun box(): Rect = (if (at == 0) null else Far.box()) ?: display_box()
    /** What is on it, top first. */
    fun wins(place: Int = at): List<AccessibilityWindowInfo> = if (place == 0) windows else windowsOnAllDisplays.get(place).orEmpty()
    fun locked() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    fun top_root(place: Int = at): AccessibilityNodeInfo? = wins(place).firstOrNull {
        it.type == AccessibilityWindowInfo.TYPE_APPLICATION && !it.isInPictureInPictureMode ||
            it.type == AccessibilityWindowInfo.TYPE_SYSTEM && !is_bar(Rect().also(it::getBoundsInScreen), if (place == at) box() else display_box())
    }?.root

    /** The app they are using this moment. */
    fun theirs(): String? = if (locked() || !getSystemService(PowerManager::class.java).isInteractive) null else top_root(0)?.packageName?.toString()

    /** The status bar or navigation bar: thin and stuck to an edge. A small system pop-up is neither. */
    fun is_bar(b: Rect, full: Rect) = b.isEmpty || b.height() < full.height() / 4 && (b.top <= full.top || b.bottom >= full.bottom) || b.width() < full.width() / 4 && (b.left <= full.left || b.right >= full.right)

    fun focused_field(): AccessibilityNodeInfo? = (if (at == 0) findFocus(AccessibilityNodeInfo.FOCUS_INPUT) else wins().firstNotNullOfOrNull { w -> w.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) })?.takeIf { it.isEditable && it.packageName != packageName }

    /** A small tick, felt rather than heard. */
    fun buzz() = getSystemService(VibratorManager::class.java).defaultVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))

    fun copy(text: String) = getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("hand", text))

    /** For opening something: on the hidden screen if there is one, and then it does not matter that the phone is locked. */
    suspend fun reach(): Boolean { if (at == 0) at = Far.up(); return wake() }

    /** Turns the screen on and slides away a lock with no code. True if apps can be used. */
    suspend fun wake(): Boolean {
        if (at != 0) { if (Far.up() == at) return true; at = 0 }
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isInteractive) {
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "hand:wake").acquire(8000)
            for (i in 1..20) { if (pm.isInteractive) break; delay(100) }
            delay(400)
        }
        if (locked() && !getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            val b = display_box()
            hands.swipe(PointF(b.width() / 2f, b.height() * 0.85f), PointF(b.width() / 2f, b.height() * 0.2f))
            for (i in 1..15) { if (!locked()) break; delay(100) }
        }
        return !locked()
    }

    /** The last picture in one number, without what the list knows anyway. The same number: nothing has moved there. */
    @Volatile var sight = 0
        private set

    /** A JPEG of the screen. With numbers, each item from the last list wears its number. */
    suspend fun picture(numbers: Screen? = null, wide: Int = 720): ByteArray? {
        for (i in 1..4) {
            val shot = shoot()
            if (shot != null) return encode(shot, numbers, wide)
            delay(340) // Android allows about three pictures a second
        }
        return null
    }

    private suspend fun shoot(): Bitmap? = suspendCancellableCoroutine { c ->
        val cb = object : TakeScreenshotCallback {
            override fun onSuccess(r: ScreenshotResult) {
                val b = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                r.hardwareBuffer.close()
                if (c.isActive) c.resume(b)
            }
            override fun onFailure(code: Int) { if (c.isActive) c.resume(null) }
        }
        // when one full window is all there is, take that one alone: our own button and caption stay out of it
        if (at != 0) return@suspendCancellableCoroutine takeScreenshot(at, { it.run() }, cb)
        val top = windows.firstOrNull { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && Rect().also(it::getBoundsInScreen).height() > display_box().height() / 6 }
        val whole = top?.type == AccessibilityWindowInfo.TYPE_APPLICATION && Rect().also(top::getBoundsInScreen) == display_box()
        if (Build.VERSION.SDK_INT >= 34 && whole) takeScreenshotOfWindow(top!!.id, { it.run() }, cb) else takeScreenshot(Display.DEFAULT_DISPLAY, { it.run() }, cb)
    }

    private fun encode(hard: Bitmap, numbers: Screen?, wide: Int): ByteArray {
        val soft = hard.copy(Bitmap.Config.ARGB_8888, false)
        hard.recycle()
        val k = minOf(1f, wide.toFloat() / minOf(soft.width, soft.height))
        val out = Bitmap.createScaledBitmap(soft, (soft.width * k).toInt(), (soft.height * k).toInt(), true).let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
        if (numbers != null) {
            val w = out.width; val h = out.height
            val dots = IntArray(w * h); out.getPixels(dots, 0, w, 0, 0, w, h)
            for (i in numbers.items) if (i.label.isNotEmpty() && i.kind !in Match.STILL)
                for (y in (i.box.top * k).toInt().coerceIn(0, h) until (i.box.bottom * k).toInt().coerceIn(0, h)) { val a = (i.box.left * k).toInt().coerceIn(0, w); dots.fill(0, y * w + a, y * w + (i.box.right * k).toInt().coerceIn(a, w)) }
            sight = dots.contentHashCode()
            val c = Canvas(out)
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 20f; isFakeBoldText = true; color = Color.BLACK }
            val back = Paint().apply { color = Color.YELLOW }
            for (i in numbers.items) {
                if (i.kind == "text" || i.kind == "row") continue
                val t = i.n.toString()
                val x = i.box.left * k; val y = i.box.top * k
                c.drawRect(x, y, x + ink.measureText(t) + 6, y + 24, back)
                c.drawText(t, x + 3, y + 19, ink)
            }
        }
        val o = ByteArrayOutputStream(160_000)
        out.compress(Bitmap.CompressFormat.JPEG, 72, o)
        return o.toByteArray()
    }

    private fun open_app() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    private fun foreground(calling: Boolean, task: String) {
        if (!calling) { stopForeground(STOP_FOREGROUND_REMOVE); return }
        val n = Notification.Builder(this, "call").setSmallIcon(R.drawable.ic_note).setContentTitle("hand is listening")
            .setContentText(task.ifEmpty { "talk to me from any app" }).setOngoing(true).setContentIntent(open_app()).build()
        runCatching { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }.onFailure { Hub.note("android would not let the call run in the background: ${it.message}") }
    }

    /** A buzz and a banner for questions and results. Quiet when Ed can already see the words, nothing when he is on the call or in the app. */
    fun tell_ed(text: String) {
        val looking = getSystemService(PowerManager::class.java).isInteractive && !locked()
        if (Hub.call.value != Call.OFF || looking && Hub.app_open.value || !hasPerm(android.Manifest.permission.POST_NOTIFICATIONS)) return
        val on_screen = looking && Cfg.orb && (Cfg.captions || Hub.ask.value != null)
        if (on_screen) buzz()
        val n = Notification.Builder(this, if (on_screen) "call" else "ask").setSmallIcon(R.drawable.ic_note).setContentTitle("hand").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(open_app()).build()
        getSystemService(NotificationManager::class.java).notify(2, n)
    }

    fun untell() = getSystemService(NotificationManager::class.java).cancel(2)
}
