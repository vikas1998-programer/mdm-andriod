package com.rrv.mdm.dpc

import com.rrv.mdm.dpc.domain.model.InstallStatus
import com.rrv.mdm.dpc.util.AppTileHint
import org.junit.Assert.assertEquals
import org.junit.Test

/** AND-004: an AVAILABLE tile must say whether tapping it can actually install the app. */
class AppTileHintTest {

    @Test
    fun `available app with an install source offers install`() {
        assertEquals(AppTileHint.TAP_TO_INSTALL, AppTileHint.forApp(InstallStatus.AVAILABLE, hasInstallSource = true))
    }

    @Test
    fun `available app without an install source says it is not available`() {
        assertEquals(AppTileHint.NOT_AVAILABLE, AppTileHint.forApp(InstallStatus.AVAILABLE, hasInstallSource = false))
    }

    @Test
    fun `failed install offers retry when a source exists`() {
        assertEquals(AppTileHint.TAP_TO_RETRY, AppTileHint.forApp(InstallStatus.FAILED, hasInstallSource = true))
    }

    @Test
    fun `installed and in-progress apps show no hint`() {
        assertEquals(AppTileHint.NONE, AppTileHint.forApp(InstallStatus.INSTALLED, hasInstallSource = true))
        assertEquals(AppTileHint.NONE, AppTileHint.forApp(InstallStatus.DOWNLOADING, hasInstallSource = true))
        assertEquals(AppTileHint.NONE, AppTileHint.forApp(InstallStatus.INSTALLING, hasInstallSource = false))
    }
}
