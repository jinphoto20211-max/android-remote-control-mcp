package com.danielealbano.androidremotecontrolmcp.services.probe

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Headless-ish probe trigger, following the [AdbServiceTrampolineActivity] pattern:
 * exported + gated on `android.permission.DUMP`, so only `adb shell am start` can launch it.
 *
 * Shows a plain "probe running" screen (the coordinate-gesture negative test taps this
 * screen on the default display, which is harmless), waits for the accessibility service,
 * runs [VirtualDisplayProbe], writes the JSON result to logcat (`PROBE_VD_RESULT`) and to
 * `getExternalFilesDir()/probe-virtual-display-result.json`, then finishes.
 *
 * **Usage** (from adb):
 * ```
 * adb shell am start -n <app-id>/com.danielealbano.androidremotecontrolmcp.services.probe.ProbeVirtualDisplayActivity \
 *   --es target com.coupang.mobile
 * adb logcat -d | grep PROBE_VD_RESULT
 * adb pull /storage/emulated/0/Android/data/<app-id>/files/probe-virtual-display-result.json
 * ```
 * External-display mode (DSB/scrcpy setup): the display already exists
 * (created by scrcpy) and the target app was launched on it via adb shell.
 * Pass its id and the probe skips display creation + app launch:
 * ```
 * adb shell am start -n <app-id>/...ProbeVirtualDisplayActivity \
 *   --es target com.coupang.mobile --ei displayId 261
 * ```
 * Where `<app-id>` is `com.danielealbano.androidremotecontrolmcp.gms.debug` for the probe build.
 * The accessibility service of the probe build must be enabled first (via adb
 * `settings put secure enabled_accessibility_services ...` or in Settings).
 */
class ProbeVirtualDisplayActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val statusView = TextView(this).apply {
            text = "Virtual display probe running…\nDo not touch the screen."
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        setContentView(statusView)

        val target = intent.getStringExtra(EXTRA_TARGET) ?: DEFAULT_TARGET
        val externalDisplayId =
            if (intent.hasExtra(EXTRA_DISPLAY_ID)) {
                intent.getIntExtra(EXTRA_DISPLAY_ID, -1).takeIf { it >= 0 }
            } else {
                null
            }
        scope.launch {
            val result = runProbeWithServiceWait(target, externalDisplayId)
            val json = Json { prettyPrint = true; encodeDefaults = true }
                .encodeToString<VirtualDisplayProbe.ProbeResult>(result)
            Log.i(TAG_RESULT, json)
            writeResultFile(json)
            Log.i(TAG, "probe finished: passed=${result.passed} durationMs=${result.durationMs}")
            finish()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runProbeWithServiceWait(
        target: String,
        externalDisplayId: Int?,
    ): VirtualDisplayProbe.ProbeResult {
        val deadline = System.currentTimeMillis() + SERVICE_WAIT_MS
        var service: McpAccessibilityService? = null
        while (System.currentTimeMillis() < deadline) {
            service = McpAccessibilityService.instance
            if (service != null) break
            delay(SERVICE_POLL_MS)
        }
        if (service == null) {
            Log.e(TAG, "accessibility service not connected after ${SERVICE_WAIT_MS}ms")
            return VirtualDisplayProbe.ProbeResult(
                targetPackageRequested = target,
                targetPackageUsed = null,
                virtualDisplayCreated = false,
                virtualDisplayId = null,
                virtualDisplayError = "Accessibility service not connected " +
                    "(enable it for the probe build first)",
                allDisplayIdsSeen = emptyList(),
                hiddenApiDisplayIds = emptyList(),
                virtualDisplayWindowFound = false,
                virtualDisplayWindows = emptyList(),
                nodeClick = null,
                nodeScroll = null,
                screenshot = null,
                gestureTest = null,
                virtualDisplayReleased = false,
                durationMs = SERVICE_WAIT_MS,
                serviceConnected = false,
            )
        }
        Log.i(TAG, "accessibility service connected, starting probe for target=$target externalDisplayId=$externalDisplayId")
        return VirtualDisplayProbe.run(this, service, target, externalDisplayId)
    }

    private fun writeResultFile(json: String) {
        try {
            val dir = getExternalFilesDir(null) ?: run {
                Log.w(TAG, "getExternalFilesDir returned null, result file not written")
                return
            }
            val file = File(dir, RESULT_FILE_NAME)
            file.writeText(json)
            Log.i(TAG, "probe result written to ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "failed to write probe result file", e)
        }
    }

    companion object {
        private const val TAG = "PROBE_VD"
        private const val TAG_RESULT = "PROBE_VD_RESULT"
        private const val RESULT_FILE_NAME = "probe-virtual-display-result.json"
        private const val SERVICE_WAIT_MS = 15_000L
        private const val SERVICE_POLL_MS = 500L
        const val EXTRA_TARGET = "target"
        const val EXTRA_DISPLAY_ID = "displayId"
        const val DEFAULT_TARGET = "com.coupang.mobile"
    }
}
