package jp.nuits.echomuse.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * How the standby UI gets to the foreground after BOOT_COMPLETED.
 *
 * Android 10+ blocks activity starts from the background, so the plain
 * startActivity() in BootReceiver is silently dropped on Android 11
 * (observed on the Echo Spot: the service ran, Launcher3 stayed on top).
 * Two user-granted states exempt an app from that block:
 *
 *  - being the default HOME app: the system itself shows the home
 *    activity after boot, and the Home button returns to standby.
 *    Opt-in only (the HOME category alone changes nothing), which makes
 *    it the right choice for a dedicated display but too intrusive to
 *    force on a general-purpose device.
 *  - holding SYSTEM_ALERT_WINDOW ("draw over other apps"): apps with a
 *    visible overlay window / the overlay permission may start
 *    activities from the background. Less visible than becoming the
 *    launcher, but it is a powerful permission, so it stays opt-in too.
 *
 * With neither granted there is no silent way to foreground the UI:
 * a full-screen-intent notification launches the activity only while
 * the device is locked/asleep and degrades to a heads-up the user can
 * tap while unlocked. That is the fallback, not the primary path.
 */
enum class BootLaunchPlan {
    /** Direct start is exempt from the background-launch block. */
    DIRECT,

    /** Try the direct start anyway, plus a full-screen-intent fallback. */
    DIRECT_WITH_FULLSCREEN_FALLBACK,
}

enum class BootLaunchStatus { HOME, OVERLAY, UNCONFIGURED }

object BootLaunch {
    fun plan(isDefaultHome: Boolean, canDrawOverlays: Boolean): BootLaunchPlan =
        if (isDefaultHome || canDrawOverlays) {
            BootLaunchPlan.DIRECT
        } else {
            BootLaunchPlan.DIRECT_WITH_FULLSCREEN_FALLBACK
        }

    fun status(isDefaultHome: Boolean, canDrawOverlays: Boolean): BootLaunchStatus = when {
        isDefaultHome -> BootLaunchStatus.HOME
        canDrawOverlays -> BootLaunchStatus.OVERLAY
        else -> BootLaunchStatus.UNCONFIGURED
    }

    fun isDefaultHome(context: Context): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = context.packageManager.resolveActivity(
            home,
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        return resolved?.activityInfo?.packageName == context.packageName
    }

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun plan(context: Context): BootLaunchPlan =
        plan(isDefaultHome(context), canDrawOverlays(context))

    fun status(context: Context): BootLaunchStatus =
        status(isDefaultHome(context), canDrawOverlays(context))
}
