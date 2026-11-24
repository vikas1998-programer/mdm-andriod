package com.rrv.mdm.dpc.util

import com.rrv.mdm.dpc.domain.model.InstallStatus

/** What a launcher tile tells the user about tapping it (AND-004). Pure so it can be unit tested. */
enum class AppTileHint {
    NONE,
    TAP_TO_INSTALL,
    TAP_TO_RETRY,
    NOT_AVAILABLE;

    companion object {
        fun forApp(status: InstallStatus, hasInstallSource: Boolean): AppTileHint = when (status) {
            InstallStatus.AVAILABLE -> if (hasInstallSource) TAP_TO_INSTALL else NOT_AVAILABLE
            InstallStatus.FAILED -> if (hasInstallSource) TAP_TO_RETRY else NOT_AVAILABLE
            else -> NONE
        }
    }
}
