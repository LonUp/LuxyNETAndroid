package com.example.vpn

import android.app.Application
import com.example.xraycore.XrayEngine
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CoreStatusLogTest {
    @Test
    fun logcatContainsOnlyFixedCallbackMessages() {
        ShadowLog.clear()
        val callback = XrayEngine.Callback {}
        callback.startup()
        callback.onEmitStatus(0, "native status")
        callback.onEmitStatus(17, "opaque-marker: locked.example.test:8443 /private/path token=unique-value")
        callback.shutdown()
        assertEquals(
            listOf("core callback: startup", "core callback: error", "core callback: shutdown"),
            ShadowLog.getLogsForTag("XrayEngine").map { it.msg }
        )
    }
}
