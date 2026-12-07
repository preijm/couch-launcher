package nl.reijm.banklaunchtv

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

/**
 * Makes the remote's YouTube button open our YouTube (TizenTube) instead of the official app,
 * and the green and yellow buttons open NOS and NPO Start (except while watching TV channels,
 * where they keep doing teletext and the broadcasters' red-button pages).
 *
 * The TV hands that button to a Sony service that always opens the official YouTube. An
 * accessibility service sees keys before that happens, so it can take the button over.
 * Turned on once from the PC: scripts/tv.sh keys-on
 */
class RemoteKeys : AccessibilityService() {

    /** The app in front, from window changes: the colour buttons leave the TV channels alone. */
    private var inFront: String? = null

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val intent = when (event.keyCode) {
            YOUTUBE_KEY -> youtubeIntent()
            KeyEvent.KEYCODE_PROG_GREEN -> if (watchingChannels()) null else appIntent("nos")
            KeyEvent.KEYCODE_PROG_YELLOW -> if (watchingChannels()) null else appIntent("npo")
            else -> null
        } ?: return false // not ours, or nothing installed: let the TV handle it
        if (event.action == KeyEvent.ACTION_UP) {
            Log.i(TAG, "Remote button ${event.keyCode}: opening ${intent.`package` ?: intent.component?.packageName}")
            try {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                Log.w(TAG, "Could not open the app for button ${event.keyCode}", e)
            }
        }
        return true
    }

    /**
     * Our YouTube: the YouTube entry in the home list (TizenTube first), and the known ad-free
     * apps after that, so an older saved list without TizenTube still finds it. Never the official one.
     */
    private fun youtubeIntent(): Intent? {
        val listed = AppList.load(this).firstOrNull { it.iconKey == "youtube" }?.packages.orEmpty()
        val pm = packageManager
        val intent = (listed + AD_FREE_YOUTUBE).distinct().asSequence()
            .filter { it != OFFICIAL_YOUTUBE }
            .mapNotNull { pm.getLeanbackLaunchIntentForPackage(it) ?: pm.getLaunchIntentForPackage(it) }
            .firstOrNull()
        if (intent == null) Log.w(TAG, "YouTube button: no TizenTube or SmartTube installed, the TV opens its own YouTube")
        return intent
    }

    /** The first installed app of an entry in the home list, by its icon (e.g. "nos"). */
    private fun appIntent(icon: String): Intent? {
        val spec = AppList.load(this).firstOrNull { it.iconKey == icon } ?: return null
        val pm = packageManager
        return spec.packages.asSequence()
            .mapNotNull { pm.getLeanbackLaunchIntentForPackage(it) ?: pm.getLaunchIntentForPackage(it) }
            .firstOrNull()
    }

    private fun watchingChannels() = inFront?.startsWith("com.sony.dtv.tv") == true

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { if (it != "android" && !it.startsWith("com.android.systemui")) inFront = it }
        }
    }
    override fun onServiceConnected() {
        Log.i(TAG, "Remote buttons: on")
        ButtonService.wanted(this, true)
    }
    override fun onInterrupt() {}

    companion object {
        private const val TAG = "BankLaunch"
        /** What the BRAVIA remote's YouTube button sends (seen in logcat: GlobalKeyManager keyCode=196). */
        const val YOUTUBE_KEY = 196
        private const val OFFICIAL_YOUTUBE = "com.google.android.youtube.tv"
        private val AD_FREE_YOUTUBE = listOf("io.gh.reisxd.tizentube.cobalt", "org.smarttube.stable", "org.smarttube.beta")
    }
}

/**
 * Keeps the button service running. The TV can drop it (after an update of this app, a crash, or
 * a restart of the TV) and then quietly opens its own YouTube again. With the permission from
 * tv.sh keys-on the home screen switches the service off and on, which makes Android connect it again.
 */
object ButtonService {
    private const val TAG = "BankLaunch"
    private var lastTry = 0L

    /** Remembered once the service ran, so it also comes back when the TV wiped the setting. */
    fun wanted(c: Context, on: Boolean) =
        c.getSharedPreferences("keys", Context.MODE_PRIVATE).edit().putBoolean("wanted", on).apply()

    private fun running(c: Context): Boolean {
        val am = c.getSystemService(AccessibilityManager::class.java) ?: return false
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo?.serviceInfo?.packageName == c.packageName }
    }

    fun repair(c: Context) {
        if (c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) return
        if (running(c)) return
        val me = ComponentName(c, RemoteKeys::class.java)
        val cr = c.contentResolver
        val all = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            .split(':').filter { it.isNotBlank() && it != "null" }
        val others = all.filter { ComponentName.unflattenFromString(it) != me }
        val inSetting = others.size < all.size
        val wanted = c.getSharedPreferences("keys", Context.MODE_PRIVATE).getBoolean("wanted", false)
        if (!inSetting && !wanted) return // switched off on purpose (or never on)
        // Connecting takes a moment: don't keep switching while Android is still on it.
        val now = System.currentTimeMillis()
        if (now - lastTry < 60_000) return
        lastTry = now
        Log.i(TAG, "Remote buttons were not running: switching them on again")
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":").ifEmpty { null })
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others + me.flattenToShortString()).joinToString(":"))
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }
}
