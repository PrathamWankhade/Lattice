package mesh.ui.lattice

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * Keeps the launcher icon background aligned with the in-app appearance.
 *
 * Android launcher icons are static resources, so the app ships two
 * activity-aliases (dark = true black background, light = true white
 * background). Exactly one is enabled at a time and the manifest default
 * points at the dark variant, so a fresh install has no flash.
 */
object LatticeLauncherIcon {
    private const val ALIAS_DARK = "LauncherDark"
    private const val ALIAS_LIGHT = "LauncherLight"

    fun sync(context: Context, dark: Boolean) {
        val app = context.applicationContext
        val pm = app.packageManager
        val pkg = app.packageName
        val darkComponent = ComponentName(pkg, "$pkg.$ALIAS_DARK")
        val lightComponent = ComponentName(pkg, "$pkg.$ALIAS_LIGHT")

        // Enable the desired icon first so the launcher never sees zero
        // enabled entries for the package.
        if (dark) {
            setAliasEnabled(pm, darkComponent, enabled = true, manifestDefault = true)
            setAliasEnabled(pm, lightComponent, enabled = false, manifestDefault = false)
        } else {
            setAliasEnabled(pm, lightComponent, enabled = true, manifestDefault = false)
            setAliasEnabled(pm, darkComponent, enabled = false, manifestDefault = true)
        }
    }

    private fun setAliasEnabled(
        pm: PackageManager,
        component: ComponentName,
        enabled: Boolean,
        manifestDefault: Boolean
    ) {
        val current = try {
            pm.getComponentEnabledSetting(component)
        } catch (_: Exception) {
            return
        }
        val currentlyEnabled = when (current) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> manifestDefault
        }
        if (currentlyEnabled == enabled) return
        val desired = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        try {
            pm.setComponentEnabledSetting(component, desired, PackageManager.DONT_KILL_APP)
        } catch (_: Exception) {
            // Some OEM launchers restrict component toggles; the in-app mark
            // and About badge still follow the active palette.
        }
    }
}
