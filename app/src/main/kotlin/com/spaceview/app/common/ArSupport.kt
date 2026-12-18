package com.spaceview.app.common

import android.content.Context
import androidx.core.content.edit
import com.google.ar.core.ArCoreApk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Whether this phone can run SpaceView's AR tools (PLAN v4 §3: AR is Optional).
 * - [SUPPORTED]: ARCore-certified. Google Play Services for AR may still need an install or update; ArGate offers it.
 * - [UNSUPPORTED]: not ARCore-certified. Home shows the Lite tools only and no AR screen ever opens.
 * - [UNKNOWN]: the check failed (often: offline on the very first check). Home shows the Lite tools and a retry.
 * - [CHECKING]: not answered yet.
 */
enum class ArSupport {
    CHECKING, SUPPORTED, UNSUPPORTED, UNKNOWN;

    /** An AR route may open. Only a definite yes: UNKNOWN and CHECKING never open the camera's AR session. */
    val allowsAr: Boolean get() = this == SUPPORTED
}

/** ARCore's raw answer, reduced to what the app acts on (keeps the polling logic JVM-testable). */
enum class RawArAvailability { SUPPORTED, UNSUPPORTED, CHECKING, FAILED }

/** Maps ARCore's availability. Every SUPPORTED_* (installed, too old, not installed) is a certified phone. */
fun ArCoreApk.Availability?.toRaw(): RawArAvailability = when (this) {
    ArCoreApk.Availability.SUPPORTED_INSTALLED,
    ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD,
    ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> RawArAvailability.SUPPORTED
    ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> RawArAvailability.UNSUPPORTED
    ArCoreApk.Availability.UNKNOWN_CHECKING -> RawArAvailability.CHECKING
    else -> RawArAvailability.FAILED
}

/**
 * Polls [check] while it answers CHECKING (ARCore's UNKNOWN_CHECKING: "call again later"), every [intervalMs] for up
 * to [timeoutMs]. A failure or a timeout falls back to [cached] (the last definite answer on this phone) when there
 * is one, else [ArSupport.UNKNOWN]. Pure apart from [check] and [sleep].
 */
suspend fun pollArSupport(
    check: suspend () -> RawArAvailability,
    cached: ArSupport?,
    intervalMs: Long = 200,
    timeoutMs: Long = 10_000,
    sleep: suspend (Long) -> Unit = { delay(it) },
): ArSupport {
    var waited = 0L
    while (true) {
        when (check()) {
            RawArAvailability.SUPPORTED -> return ArSupport.SUPPORTED
            RawArAvailability.UNSUPPORTED -> return ArSupport.UNSUPPORTED
            RawArAvailability.FAILED -> return cached ?: ArSupport.UNKNOWN
            RawArAvailability.CHECKING -> {
                if (waited >= timeoutMs) return cached ?: ArSupport.UNKNOWN
                sleep(intervalMs)
                waited += intervalMs
            }
        }
    }
}

/**
 * App-wide AR availability (one per process, held by AppContainer). Nothing runs at app start: Home calls [refresh]
 * once it is on screen. The last definite answer is cached in a tiny SharedPreferences file (device state, not user
 * data) so the next cold start shows the right Home at once; it is re-checked every time (ARCore's device list grows).
 */
class ArSupportMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow(ArSupport.CHECKING)
    val state: StateFlow<ArSupport> = _state.asStateFlow()
    private val mutex = Mutex()

    /** Re-checks (main-thread safe; the ARCore and disk calls run off it). Concurrent calls share one check. */
    suspend fun refresh() {
        if (mutex.isLocked) return
        mutex.withLock {
            val cached = withContext(Dispatchers.IO) { readCached() }
            if (cached != null && _state.value != ArSupport.SUPPORTED && _state.value != ArSupport.UNSUPPORTED) _state.value = cached
            val result = pollArSupport(
                check = {
                    withContext(Dispatchers.Default) {
                        runCatching { ArCoreApk.getInstance().checkAvailability(appContext).toRaw() }.getOrDefault(RawArAvailability.FAILED)
                    }
                },
                cached = cached,
            )
            _state.value = result
            if (result == ArSupport.SUPPORTED || result == ArSupport.UNSUPPORTED) withContext(Dispatchers.IO) { writeCached(result) }
        }
    }

    private fun prefs() = appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun readCached(): ArSupport? = runCatching {
        prefs().getString(KEY, null)?.let { name -> ArSupport.entries.firstOrNull { it.name == name } }
    }.getOrNull()?.takeIf { it == ArSupport.SUPPORTED || it == ArSupport.UNSUPPORTED }

    private fun writeCached(value: ArSupport) {
        runCatching { prefs().edit { putString(KEY, value.name) } }
    }

    private companion object {
        const val FILE = "spaceview_ar_support"
        const val KEY = "last_answer"
    }
}
