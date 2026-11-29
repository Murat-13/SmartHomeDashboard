package com.example.smarthomedashboard

import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Подложка новой плитки той же камеры: со своим временем и не старше пяти минут. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecentFramesTest {
    private var clock = 1_000_000L

    @After fun restore() { RecentFrames.clear(); RecentFrames.now = System::currentTimeMillis }

    @Test fun frameKeepsItsTimeAndExpires() {
        RecentFrames.now = { clock }
        val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        RecentFrames.put("rtsp://cam/sub", bitmap, clock - 1_000)
        val got = RecentFrames["rtsp://cam/sub"]!!
        assertSame(bitmap, got.bitmap)
        assertEquals("время кадра, а не время показа", clock - 1_000, got.at)
        clock += RecentFrames.MAX_AGE_MS
        assertNull("давний кадр не подставляется", RecentFrames["rtsp://cam/sub"])
    }
}
