// SPDX-License-Identifier: GPL-3.0-only
package lab

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DecoderTest {
    @Test fun limitedRangeAndChroma() {
        assertEquals(0xff000000.toInt(), Decoder.rgb(16,128,128))
        assertEquals(0xffffffff.toInt(), Decoder.rgb(235,128,128))
        assertTrue(Decoder.rgb(81,90,240) ushr 16 and 255 >= 250)
        assertTrue(Decoder.rgb(41,240,110) and 255 >= 250)
    }

    @Test fun samplesContainSingleKeyframeAndThreeParameterSets() {
        repeat(5) {
            val data = File("../../outputs/preview-lab/$it.heic").readBytes()
            val (config, frame) = Decoder.split(data)
            assertEquals(1, config.int)
            assertEquals(64, config.get().toInt())
            assertEquals(1, frame.int)
            assertEquals(38, frame.get().toInt())
            assertTrue(runCatching { Decoder.split(data.copyOf(380)) }.isFailure)
        }
    }
}
