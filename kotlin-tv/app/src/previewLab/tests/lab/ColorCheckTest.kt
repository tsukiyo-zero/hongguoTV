// SPDX-License-Identifier: GPL-3.0-only
package lab

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ColorCheckTest {
    @Test fun referenceAndMinorChangesPassButLocalStripesFail() {
        repeat(5) { sample ->
            val ref = File("../../outputs/preview-lab/$sample.rgb").readBytes()
            val values = IntArray(160*160) { i ->
                (0..2).fold(0) { v,c -> (v shl 8) or (ref[3*i+c].toInt() and 255) }
            }
            assertFalse(ColorCheck.suspicious(ref, values))
            for (i in values.indices) values[i] = values[i] xor 0x070707
            assertFalse(ColorCheck.suspicious(ref, values))
            for (y in 16..31) for (x in 0..15) values[160*y+x] = if (y%2 == 0) 0xff00ff else 0x00ff00
            assertTrue(ColorCheck.suspicious(ref, values))
        }
    }
}
