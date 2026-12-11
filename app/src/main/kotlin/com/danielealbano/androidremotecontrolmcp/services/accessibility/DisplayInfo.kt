package com.danielealbano.androidremotecontrolmcp.services.accessibility

import kotlinx.serialization.Serializable

/**
 * One display known to DisplayManager: the default (physical) display and any
 * virtual displays (e.g. created by scrcpy for background control).
 *
 * Produced by [McpAccessibilityService.listDisplays] and returned by the
 * `virtual_display_list` MCP tool. Use the display_id with `get_screen_state`
 * to read that display's windows.
 *
 * @property displayId DisplayManager id (0 is the default display).
 * @property name Display name as reported by the system (virtual displays
 *   created by scrcpy are named after the client, e.g. "scrcpy").
 * @property width Width in pixels (real metrics).
 * @property height Height in pixels (real metrics).
 * @property densityDpi Density in dots per inch.
 * @property isDefault True for the default (physical) display.
 */
@Serializable
data class DisplayInfo(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val isDefault: Boolean,
)
