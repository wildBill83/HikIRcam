package app.ircam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity with the Windows implementation (windows/ircam/thermal.py), using a real
 * default-stream frame captured from the camera. Reference values were computed in Python.
 */
class ThermalTest {
    private val frame: ByteArray = javaClass.classLoader!!.getResourceAsStream("frame_default.bin")!!.readBytes()
    private val cal = Calibrator()
    private val fr = Thermal.parse(frame, cal)!!
    private val t = fr.temps

    @Test fun calibrationMatchesPython() {
        assertTrue(fr.calibrated)
        assertEquals(0.029014813279427204, cal.slope, 1e-9)
        assertEquals(-120.52772854462205, cal.intercept, 1e-6)
    }

    @Test fun temperaturesMatchPython() {
        assertEquals(256, t.w); assertEquals(192, t.h)
        assertEquals(23.966049f, t.data.min(), 1e-3f)
        assertEquals(34.353348f, t.data.max(), 1e-3f)
        assertEquals(27.745909, t.data.average(), 1e-3)
        assertEquals(26.606384f, t[200, 100], 1e-3f)
        assertEquals(25.939056f, t[0, 0], 1e-3f)
    }

    @Test fun rejectsOtherFrameFormats() {
        assertNull(Thermal.parse(ByteArray(150_000)))
        assertNull(Thermal.parse(ByteArray(196_608)))
    }

    @Test fun noMetadataMeansRelativeScale() {
        val noMeta = frame.copyOf().also { it[388 * 512] = 0 }
        assertFalse(Thermal.parse(noMeta)!!.calibrated)
    }

    @Test fun blurMatchesPython() {
        val b = Thermal.blur(t)
        assertEquals(25.929361f, b[0, 0], 0.01f)
        assertEquals(26.478208f, b[200, 100], 0.01f)
    }

    @Test fun orientMatchesPython() {
        val o = Thermal.orient(t, 90, flipH = true, flipV = false)
        assertEquals(192, o.w); assertEquals(256, o.h)
        assertEquals(31.277771f, o[0, 0], 1e-3f)
        assertEquals(31.393829f, o[20, 10], 1e-3f)
        var r = t
        repeat(4) { r = Thermal.orient(r, 90, false, false) }
        assertTrue(r.data.contentEquals(t.data))
    }

    @Test fun ironPaletteMatchesPython() {
        val lut = Thermal.palettes.getValue("Iron")
        val expect = intArrayOf(0x000000, 0x5b007b, 0xd22d3a, 0xffa70d, 0xffffff)
        intArrayOf(0, 64, 128, 200, 255).forEachIndexed { k, i ->
            for (sh in intArrayOf(16, 8, 0)) {
                val a = (lut[i] shr sh) and 0xFF; val b = (expect[k] shr sh) and 0xFF
                assertTrue("index $i channel $sh: $a vs $b", kotlin.math.abs(a - b) <= 1)
            }
        }
    }
}
