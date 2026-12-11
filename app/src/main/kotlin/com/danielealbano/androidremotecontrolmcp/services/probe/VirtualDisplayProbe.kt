package com.danielealbano.androidremotecontrolmcp.services.probe

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.danielealbano.androidremotecontrolmcp.services.accessibility.McpAccessibilityService
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume

/**
 * One-shot probe for the virtual-display background-control approach.
 *
 * Runs on the real device (triggered from [ProbeVirtualDisplayActivity] via adb):
 *  1. creates a virtual display with [DisplayManager.createVirtualDisplay]
 *     (skipped in external-display mode, where the display already exists,
 *     e.g. created by scrcpy),
 *  2. launches a target app on it with [ActivityOptions.setLaunchDisplayId]
 *     (skipped in external-display mode; the app is launched via adb shell),
 *  3. checks whether the accessibility service exposes the virtual display's
 *     windows. The public [AccessibilityService.getWindows] only returns the
 *     default display's windows (verified 2026-12-11); DSB reads virtual
 *     displays via the hidden getWindowsOnAllDisplays() (reflection in
 *     McpAccessibilityService), so the probe polls that too,
 *  4. tries a node click ([AccessibilityNodeInfo.ACTION_CLICK]) on a node of the virtual display,
 *  5. tries a node scroll ([AccessibilityNodeInfo.ACTION_SCROLL_FORWARD]),
 *  6. captures the virtual display with [AccessibilityService.takeScreenshot] (displayId variant),
 *  7. dispatches a coordinate tap gesture aimed at a virtual-display button and verifies the
 *     virtual display is unaffected (gestures have no displayId parameter, so they must land on
 *     the default display only — unless setDisplayId is used, as DSB does).
 *
 * The virtual display is always released in a `finally` block. The probe never starts the
 * app's MCP server, so it cannot collide with the production v0.4 server on port 8080.
 */
object VirtualDisplayProbe {
    private const val TAG = "PROBE_VD"
    private const val PROBE_WIDTH = 720
    private const val PROBE_HEIGHT = 1560
    private const val PROBE_DENSITY_DPI = 320
    private const val LAUNCH_WAIT_MS = 10_000L
    private const val POLL_INTERVAL_MS = 500L
    private const val SETTLE_MS = 1_200L
    private const val GESTURE_TIMEOUT_MS = 5_000L
    private const val MAX_TRAVERSAL_NODES = 1_000

    const val FALLBACK_TARGET_PACKAGE = "com.android.settings"

    @Serializable
    data class ProbeWindowInfo(
        val displayId: Int,
        val windowId: Int,
        val type: Int,
        val isActive: Boolean,
        val isFocused: Boolean,
        val title: String?,
        val packageName: String?,
        val nodeCount: Int,
    )

    @Serializable
    data class NodeClickResult(
        val nodeText: String?,
        val nodeClass: String?,
        val boundsInScreen: List<Int>,
        val actionReturned: Boolean,
        val windowTitleAfter: String?,
        val windowNodeCountAfter: Int?,
    )

    @Serializable
    data class NodeScrollResult(
        val nodeText: String?,
        val nodeClass: String?,
        val actionReturned: Boolean,
    )

    @Serializable
    data class ScreenshotResult(
        val success: Boolean,
        val width: Int?,
        val height: Int?,
        val byteCount: Int?,
        val error: String?,
    )

    @Serializable
    data class GestureTestResult(
        val dispatched: Boolean,
        val completed: Boolean,
        val signatureBefore: String?,
        val signatureAfter: String?,
        val virtualDisplayUnaffected: Boolean,
    )

    @Serializable
    data class ProbeResult(
        val targetPackageRequested: String,
        val targetPackageUsed: String?,
        val virtualDisplayCreated: Boolean,
        val virtualDisplayId: Int?,
        val virtualDisplayError: String?,
        val allDisplayIdsSeen: List<Int>,
        /** DisplayIds seen via the hidden getWindowsOnAllDisplays() (DSB's API). */
        val hiddenApiDisplayIds: List<Int>,
        val virtualDisplayWindowFound: Boolean,
        val virtualDisplayWindows: List<ProbeWindowInfo>,
        val nodeClick: NodeClickResult?,
        val nodeScroll: NodeScrollResult?,
        val screenshot: ScreenshotResult?,
        val gestureTest: GestureTestResult?,
        val virtualDisplayReleased: Boolean,
        val durationMs: Long,
        val serviceConnected: Boolean,
    ) {
        /** True only when every probe item that decides viability passed. */
        val passed: Boolean
            get() = serviceConnected &&
                virtualDisplayCreated &&
                virtualDisplayWindowFound &&
                nodeClick?.actionReturned == true &&
                screenshot?.success == true &&
                gestureTest?.virtualDisplayUnaffected == true
    }

    /**
     * Runs the whole probe. Never throws: every failure is recorded in the returned result.
     * Must be called from a coroutine (it suspends while polling).
     *
     * @param externalDisplayId when set, the probe does NOT create its own display
     *   and does NOT launch the target app: it uses the already-existing display
     *   (e.g. a scrcpy-created one, app launched on it via `adb shell am start
     *   --display <id>`) and probes it directly. This is the DSB setup.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun run(
        context: Context,
        service: McpAccessibilityService,
        targetPackage: String,
        externalDisplayId: Int? = null,
    ): ProbeResult {
        val startedAt = System.currentTimeMillis()
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        var imageReader: ImageReader? = null
        var virtualDisplay: android.hardware.display.VirtualDisplay? = null
        var virtualDisplayId: Int? = null
        var virtualDisplayError: String? = null
        var targetUsed: String? = null
        var allDisplayIds = emptyList<Int>()
        var hiddenApiDisplayIds = emptyList<Int>()
        var virtualWindows = emptyList<ProbeWindowInfo>()
        var virtualWindowFound = false
        var clickResult: NodeClickResult? = null
        var scrollResult: NodeScrollResult? = null
        var screenshotResult: ScreenshotResult? = null
        var gestureResult: GestureTestResult? = null
        var released = false

        try {
            if (externalDisplayId != null) {
                // External display mode (DSB/scrcpy setup): the display already
                // exists and the target app was launched on it via adb shell.
                // Skip creation (step 1) and launch (step 2) entirely.
                virtualDisplayId = externalDisplayId
                targetUsed = targetPackage
                Log.i(TAG, "external display mode: displayId=$virtualDisplayId target=$targetPackage")
            } else {
                // 1. Create the virtual display.
                imageReader = ImageReader.newInstance(PROBE_WIDTH, PROBE_HEIGHT, PixelFormat.RGBA_8888, 2)
                // NOTE: VIRTUAL_DISPLAY_FLAG_PUBLIC requires CAPTURE_VIDEO_OUTPUT
                // (signature permission) or a MediaProjection token, which a regular
                // app cannot obtain (SecurityException on 2026-12-11 probe run).
                // A private display (flags = 0) needs no such permission; other apps
                // can still be launched onto it via ActivityOptions.setLaunchDisplayId.
                virtualDisplay =
                    displayManager.createVirtualDisplay(
                        "MCP Probe",
                        PROBE_WIDTH,
                        PROBE_HEIGHT,
                        PROBE_DENSITY_DPI,
                        imageReader.surface,
                        0,
                    )
                virtualDisplayId = virtualDisplay.display.displayId
                Log.i(TAG, "step1 virtual display created: displayId=$virtualDisplayId")

                // 2. Launch the target app on the virtual display (fall back to Settings).
                val candidates = listOf(targetPackage, FALLBACK_TARGET_PACKAGE).distinct()
                for (candidate in candidates) {
                    val launched = launchOnDisplay(context, candidate, virtualDisplayId)
                    if (launched) {
                        targetUsed = candidate
                        break
                    }
                    Log.w(TAG, "step2 launch failed for $candidate, trying next candidate")
                }
                if (targetUsed == null) {
                    virtualDisplayError = "Could not launch any target app on display $virtualDisplayId"
                    Log.e(TAG, "step2 $virtualDisplayError")
                } else {
                    Log.i(TAG, "step2 launched $targetUsed on display $virtualDisplayId")
                }
            }

            // 3. Poll windows for the virtual display. The public getWindows()
            // only sees the default display; the hidden getWindowsOnAllDisplays()
            // (DSB's API, via reflection in McpAccessibilityService) is what
            // exposes virtual-display windows. Record both.
            val deadline = System.currentTimeMillis() + LAUNCH_WAIT_MS
            var foundWindow: AccessibilityWindowInfo? = null
            while (System.currentTimeMillis() < deadline) {
                val windows = service.getAccessibilityWindows()
                allDisplayIds = windows.map { it.displayId }.distinct().sorted()
                hiddenApiDisplayIds = service.getWindowsOnAllDisplaysReflective()
                    .map { it.displayId }.distinct().sorted()
                Log.i(TAG, "step3 poll: ${windows.size} windows, displayIds=$allDisplayIds, hiddenApiDisplayIds=$hiddenApiDisplayIds")
                foundWindow = windows.firstOrNull { it.displayId == virtualDisplayId }
                if (foundWindow != null) break
                delay(POLL_INTERVAL_MS)
            }
            val windowsNow = service.getAccessibilityWindows()
            allDisplayIds = windowsNow.map { it.displayId }.distinct().sorted()
            hiddenApiDisplayIds = service.getWindowsOnAllDisplaysReflective()
                .map { it.displayId }.distinct().sorted()
            virtualWindows = windowsNow.map { describeWindow(it) }
            virtualWindowFound = windowsNow.any { it.displayId == virtualDisplayId }
            Log.i(
                TAG,
                "step3 virtual display window found=$virtualWindowFound " +
                    "(windows=${windowsNow.size}, displayIds=$allDisplayIds, " +
                    "hiddenApiDisplayIds=$hiddenApiDisplayIds)",
            )

            if (virtualWindowFound) {
                // 4. Node click on a node of the virtual display.
                clickResult = tryNodeClick(service, virtualDisplayId)
                Log.i(TAG, "step4 node click: $clickResult")
                delay(SETTLE_MS)

                // 5. Node scroll on a scrollable node of the virtual display.
                scrollResult = tryNodeScroll(service, virtualDisplayId)
                Log.i(TAG, "step5 node scroll: $scrollResult")
                delay(SETTLE_MS)

                // 6. Screenshot of the virtual display.
                screenshotResult = tryScreenshot(service, virtualDisplayId)
                Log.i(TAG, "step6 screenshot: $screenshotResult")

                // 7. Coordinate gesture aimed at the virtual-display button: must NOT affect it.
                gestureResult = tryGestureNegativeTest(service, virtualDisplayId, clickResult)
                Log.i(TAG, "step7 gesture negative test: $gestureResult")
            }
        } catch (e: Exception) {
            virtualDisplayError = (virtualDisplayError ?: "") + " probe exception: ${e::class.simpleName}: ${e.message}"
            Log.e(TAG, "probe failed with exception", e)
        } finally {
            try {
                virtualDisplay?.release()
                released = true
                Log.i(TAG, "virtual display released")
            } catch (e: Exception) {
                Log.e(TAG, "failed to release virtual display", e)
            }
            try {
                imageReader?.close()
            } catch (e: Exception) {
                Log.e(TAG, "failed to close ImageReader", e)
            }
        }

        return ProbeResult(
            targetPackageRequested = targetPackage,
            targetPackageUsed = targetUsed,
            virtualDisplayCreated = virtualDisplayId != null,
            virtualDisplayId = virtualDisplayId,
            virtualDisplayError = virtualDisplayError,
            allDisplayIdsSeen = allDisplayIds,
            hiddenApiDisplayIds = hiddenApiDisplayIds,
            virtualDisplayWindowFound = virtualWindowFound,
            virtualDisplayWindows = virtualWindows,
            nodeClick = clickResult,
            nodeScroll = scrollResult,
            screenshot = screenshotResult,
            gestureTest = gestureResult,
            virtualDisplayReleased = released,
            durationMs = System.currentTimeMillis() - startedAt,
            serviceConnected = true,
        )
    }

    private fun launchOnDisplay(
        context: Context,
        packageName: String,
        displayId: Int,
    ): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val options = ActivityOptions.makeBasic().apply { setLaunchDisplayId(displayId) }
            context.startActivity(intent, options.toBundle())
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchOnDisplay($packageName) failed", e)
            false
        }
    }

    private fun describeWindow(window: AccessibilityWindowInfo): ProbeWindowInfo {
        val root = window.root
        val nodeCount = if (root != null) countNodes(root, MAX_TRAVERSAL_NODES) else 0
        val packageName = root?.packageName?.toString()
        root?.recycle()
        return ProbeWindowInfo(
            displayId = window.displayId,
            windowId = window.id,
            type = window.type,
            isActive = window.isActive,
            isFocused = window.isFocused,
            title = window.title?.toString(),
            packageName = packageName,
            nodeCount = nodeCount,
        )
    }

    /** Counts nodes in the subtree rooted at [node] (recycling as it goes). Caps at [cap]. */
    private fun countNodes(node: AccessibilityNodeInfo, cap: Int): Int {
        var count = 1
        for (i in 0 until node.childCount) {
            if (count >= cap) break
            val child = node.getChild(i) ?: continue
            count += countNodes(child, cap - count)
            child.recycle()
        }
        return count
    }

    /** First 20 text-bearing nodes of the subtree, joined — a cheap "signature" of the window. */
    private fun windowSignature(root: AccessibilityNodeInfo): String {
        val texts = mutableListOf<String>()
        collectTexts(root, texts, 20)
        val count = countNodes(root, MAX_TRAVERSAL_NODES)
        return "nodes=$count|" + texts.joinToString(";")
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>, cap: Int) {
        if (out.size >= cap) return
        val label = node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        if (label != null) out.add(label.take(40))
        for (i in 0 until node.childCount) {
            if (out.size >= cap) break
            val child = node.getChild(i) ?: continue
            collectTexts(child, out, cap)
            child.recycle()
        }
    }

    /** Finds the first clickable, text-bearing node in the subtree (DFS, recycles dead ends). */
    private fun findClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isClickable && (node.text != null || node.contentDescription != null)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findClickable(child)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    /** Finds the first scrollable node in the subtree (DFS, recycles dead ends). */
    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findScrollable(child)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    private fun virtualWindowRoot(
        service: McpAccessibilityService,
        displayId: Int,
    ): Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>? {
        // Pick the window with the most nodes on the target display: the main
        // app window, not a small overlay/popup. Coupang shows "팝업 창" popups
        // with 3 nodes above the main "쿠팡" window with 89 nodes; firstOrNull
        // grabbed the popup, so node click/scroll found nothing to tap.
        var best: Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>? = null
        var bestCount = -1
        for (window in service.getAccessibilityWindows()) {
            if (window.displayId != displayId) continue
            val root = window.root ?: continue
            val count = countNodes(root, MAX_TRAVERSAL_NODES)
            if (count > bestCount) {
                best?.second?.recycle()
                best = window to root
                bestCount = count
            } else {
                root.recycle()
            }
        }
        return best
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun tryNodeClick(
        service: McpAccessibilityService,
        displayId: Int,
    ): NodeClickResult? {
        val (window, root) = virtualWindowRoot(service, displayId) ?: return null
        try {
            val target = findClickable(root) ?: run {
                Log.w(TAG, "step4: no clickable text node found on virtual display")
                return null
            }
            val bounds = Rect()
            target.getBoundsInScreen(bounds)
            val clicked = try {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (e: Exception) {
                Log.w(TAG, "step4 performAction failed", e)
                false
            }
            val result =
                NodeClickResult(
                    nodeText = target.text?.toString(),
                    nodeClass = target.className?.toString(),
                    boundsInScreen = listOf(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    actionReturned = clicked,
                    windowTitleAfter = null,
                    windowNodeCountAfter = null,
                )
            target.recycle()
            delay(SETTLE_MS)
            val (afterWindow, afterRoot) = virtualWindowRoot(service, displayId)
                ?: return result
            val after = result.copy(
                windowTitleAfter = afterWindow.title?.toString(),
                windowNodeCountAfter = countNodes(afterRoot, MAX_TRAVERSAL_NODES),
            )
            afterRoot.recycle()
            return after
        } finally {
            root.recycle()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun tryNodeScroll(
        service: McpAccessibilityService,
        displayId: Int,
    ): NodeScrollResult? {
        val (_, root) = virtualWindowRoot(service, displayId) ?: return null
        try {
            val target = findScrollable(root) ?: run {
                Log.w(TAG, "step5: no scrollable node found on virtual display")
                return null
            }
            val scrolled = try {
                target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } catch (e: Exception) {
                Log.w(TAG, "step5 performAction failed", e)
                false
            }
            val result =
                NodeScrollResult(
                    nodeText = target.text?.toString(),
                    nodeClass = target.className?.toString(),
                    actionReturned = scrolled,
                )
            target.recycle()
            return result
        } finally {
            root.recycle()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun tryScreenshot(
        service: McpAccessibilityService,
        displayId: Int,
    ): ScreenshotResult {
        return try {
            val bitmap = service.takeScreenshotBitmap(displayId)
            if (bitmap == null) {
                ScreenshotResult(false, null, null, null, "takeScreenshot returned null")
            } else {
                ScreenshotResult(true, bitmap.width, bitmap.height, bitmap.byteCount, null)
            }
        } catch (e: Exception) {
            ScreenshotResult(false, null, null, null, "${e::class.simpleName}: ${e.message}")
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun tryGestureNegativeTest(
        service: McpAccessibilityService,
        displayId: Int,
        clickResult: NodeClickResult?,
    ): GestureTestResult {
        val (_, beforeRoot) = virtualWindowRoot(service, displayId)
            ?: return GestureTestResult(false, false, null, null, false)
        val signatureBefore = try {
            windowSignature(beforeRoot)
        } catch (e: Exception) {
            Log.w(TAG, "step7 signature before failed", e)
            null
        } finally {
            beforeRoot.recycle()
        }

        // Aim the tap at the centre of the button the node click used (virtual-display coords).
        // dispatchGesture has no displayId parameter, so this tap can only land on the
        // default display (the probe activity's own blank screen) — the virtual display
        // must be unaffected.
        val (tapX, tapY) = clickResult?.boundsInScreen?.let { b ->
            ((b[0] + b[2]) / 2) to ((b[1] + b[3]) / 2)
        } ?: (PROBE_WIDTH / 2 to PROBE_HEIGHT / 2)

        val completed = withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val path = Path().apply { moveTo(tapX.toFloat(), tapY.toFloat()) }
                val stroke = GestureDescription.StrokeDescription(path, 0, 100)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val callback =
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    }
                val dispatched = service.dispatchGesture(gesture, callback, null)
                Log.i(TAG, "step7 gesture dispatched=$dispatched at ($tapX,$tapY)")
                if (!dispatched && continuation.isActive) continuation.resume(false)
            }
        } ?: false

        delay(SETTLE_MS)
        val (_, afterRoot) = virtualWindowRoot(service, displayId)
            ?: return GestureTestResult(true, completed, signatureBefore, null, false)
        val signatureAfter = try {
            windowSignature(afterRoot)
        } catch (e: Exception) {
            Log.w(TAG, "step7 signature after failed", e)
            null
        } finally {
            afterRoot.recycle()
        }
        val unaffected = signatureBefore != null && signatureBefore == signatureAfter
        Log.i(TAG, "step7 signature before=$signatureBefore after=$signatureAfter unaffected=$unaffected")
        return GestureTestResult(true, completed, signatureBefore, signatureAfter, unaffected)
    }

    /** Serializes a probe result to JSON (single line, for logcat + the result file). */
    fun toJson(result: ProbeResult): String =
        Json { prettyPrint = false; encodeDefaults = true }.encodeToString(result)
}
