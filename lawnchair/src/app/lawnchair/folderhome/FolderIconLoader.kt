package app.lawnchair.folderhome

import android.content.Context
import android.content.pm.LauncherApps
import android.graphics.drawable.Drawable
import com.android.launcher3.model.data.ItemInfoWithIcon

/**
 * Loads the icon shown for an app in the folder home layers.
 *
 * The cached bitmap behind [ItemInfoWithIcon.newIcon] renders as a plain
 * colored circle for some Google apps (Maps, YT Music, Meet): only the
 * adaptive icon background survives in the cache entry, so the foreground
 * glyph never appears. The same apps render correctly in All Apps, which
 * goes through the activity info. Loading the activity icon directly from
 * [LauncherApps] therefore gives the full adaptive icon here as well, and
 * the cached bitmap remains as a fallback for entries without a resolvable
 * activity (legacy shortcuts, promise icons).
 */
object FolderIconLoader {


    fun loadIcon(context: Context, item: ItemInfoWithIcon): Drawable {
        val component = item.intent?.component
        if (component != null) {
            try {
                val launcherApps =
                    context.getSystemService(LauncherApps::class.java)
                val activity = launcherApps
                    ?.getActivityList(component.packageName, item.user)
                    ?.firstOrNull { it.componentName == component }
                if (activity != null) {
                    return activity.getIcon(context.resources.displayMetrics.densityDpi)
                }
            } catch (e: Exception) {
                // Fall through to the cached bitmap below.
            }
        }
        return item.newIcon(context)
    }
}
