package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.AvatarAssets

/**
 * Command routing when both account profiles keep a live control link.
 *
 * The display, speaker, microphone and wake-word settings belong to the
 * profile currently shown. Profile-scoped data (its chats, work/notify
 * status, pinned card and Space settings) may be updated by the hidden
 * profile too; it is restored from that profile's snapshot on switch.
 * Device-global actions from the hidden profile are refused explicitly
 * instead of silently acting on the other Muse's screen.
 */
internal object ProfileCommandPolicy {
    private val profileScoped = setOf(
        "echomuse.health",
        "display.card",
        "status.set_work",
        "status.set_notify",
        "status.get_notify",
        "camera.check",
        "settings.get_space_state",
        "settings.apply_space",
    )

    fun isProfileScoped(name: String): Boolean =
        name in profileScoped || name.startsWith("chat.")

    fun mayRun(name: String, callerIsActiveProfile: Boolean): Boolean =
        callerIsActiveProfile || isProfileScoped(name)
}

/** Display-only fields remembered per profile while the other is shown. */
internal data class ProfileDisplaySnapshot(
    val ownerKey: String = "",
    val museName: String = "Muse",
    val pairedUsername: String = "",
    val chats: ChatTargets? = null,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val pinnedNotice: String = "",
    val workStatus: WorkStatus? = null,
    val notifyStatus: NotifyStatus? = null,
    val notifyResult: NotifyResult? = null,
    val suspendedVmId: String? = null,
)
