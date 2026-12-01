package com.openminis.app.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayProtocolTest {

    @Test
    fun `computeDisplaySpec preserves aspect ratio and aligns to 8px`() {
        val spec = VirtualDisplayProtocol.computeDisplaySpec(1080, 2400, 440, targetShortEdge = 720)
        assertEquals(720, spec.width)
        assertEquals(1600, spec.height)
        assertEquals(0, spec.width % 8)
        assertEquals(0, spec.height % 8)
        assertTrue(spec.dpi in 160..480)
    }

    @Test
    fun `computeDisplaySpec falls back cleanly on invalid physical dimensions`() {
        val spec = VirtualDisplayProtocol.computeDisplaySpec(0, -1, 0)
        assertEquals(VirtualDisplayProtocol.DEFAULT_WIDTH, spec.width)
        assertEquals(VirtualDisplayProtocol.DEFAULT_HEIGHT, spec.height)
        assertEquals(VirtualDisplayProtocol.DEFAULT_DPI, spec.dpi)
    }

    @Test
    fun `parseInfoResponse parses valid OK line and rejects malformed ones`() {
        val info = VirtualDisplayProtocol.parseInfoResponse("OK 7 720 1600 320")
        assertEquals(VirtualDisplayProtocol.DisplayInfo(7, 720, 1600, 320), info)

        assertNull(VirtualDisplayProtocol.parseInfoResponse(null))
        assertNull(VirtualDisplayProtocol.parseInfoResponse("ERR failed"))
        assertNull(VirtualDisplayProtocol.parseInfoResponse("OK 0 720 1600 320"))
        assertNull(VirtualDisplayProtocol.parseInfoResponse("OK 7 720"))
    }

    @Test
    fun `parseCaptureHeader extracts positive byte count`() {
        assertEquals(42190, VirtualDisplayProtocol.parseCaptureHeader("OK 42190"))
        assertNull(VirtualDisplayProtocol.parseCaptureHeader("OK 0"))
        assertNull(VirtualDisplayProtocol.parseCaptureHeader("ERR no_frame"))
    }

    @Test
    fun `buildInputCommand includes display flag only for virtual displays`() {
        assertEquals(
            "input tap 100 200",
            VirtualDisplayProtocol.buildInputCommand(0, "tap", "100", "200"),
        )
        assertEquals(
            "input -d 5 tap 100 200",
            VirtualDisplayProtocol.buildInputCommand(5, "tap", "100", "200"),
        )
        assertEquals(
            "input -d 5 swipe 10 20 30 40 300",
            VirtualDisplayProtocol.buildInputCommand(5, "swipe", "10", "20", "30", "40", "300"),
        )
    }

    @Test
    fun `buildLaunchCommand targets virtual display and prefers explicit component`() {
        assertEquals(
            "am start --user 0 --display 4 -f 0x18000000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.example/.MainActivity",
            VirtualDisplayProtocol.buildLaunchCommand(4, "com.example", "com.example/.MainActivity"),
        )
        assertEquals(
            "am start --user 0 --display 4 -f 0x18000000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.example",
            VirtualDisplayProtocol.buildLaunchCommand(4, "com.example", null),
        )
        assertEquals(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.example",
            VirtualDisplayProtocol.buildLaunchCommand(0, "com.example", null),
        )
    }

    @Test
    fun `mapPreviewTapToDisplay scales and clamps coordinates accurately`() {
        assertEquals(
            360 to 800,
            VirtualDisplayProtocol.mapPreviewTapToDisplay(100f, 200f, 200f, 400f, 720, 1600),
        )
        assertEquals(
            0 to 0,
            VirtualDisplayProtocol.mapPreviewTapToDisplay(-10f, -5f, 200f, 400f, 720, 1600),
        )
        assertEquals(
            719 to 1599,
            VirtualDisplayProtocol.mapPreviewTapToDisplay(250f, 500f, 200f, 400f, 720, 1600),
        )
        assertNull(VirtualDisplayProtocol.mapPreviewTapToDisplay(10f, 10f, 0f, 400f, 720, 1600))
    }
}
