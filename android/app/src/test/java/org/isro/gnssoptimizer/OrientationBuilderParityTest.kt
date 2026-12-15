package org.isro.gnssoptimizer

import org.isro.gnssoptimizer.model.FeatureEngineering
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the flat-tilt orientation builder to the 20-feature ModelArtifacts contract
 * and the Python reference values produced by the same formulas.
 *
 * Historically this builder emitted the old 17-feature layout (cos_inc at index 0
 * through freq_loss_x_elev at index 16) and left indices 17-19 at 0.0 — exactly the
 * drift this test pins against.
 */
class OrientationBuilderParityTest {

    @Test
    fun case1MatchesPythonReference() {
        val v = FeatureEngineering.buildOrientationFeatures(38.4, 87.3, 1_575_420_000.0, 1, 42.0)
        assertEquals(20, v.size)
        assertEquals(0.557048897144913, v[0], 1e-12)   // s_body_x
        assertEquals(0.551245826510246, v[1], 1e-12)   // s_body_y
        assertEquals(0.621147780278310, v[2], 1e-12)   // s_body_z
        assertEquals(0.621147780278310, v[3], 1e-12)   // cos_inc
        assertEquals(0.621147780278310, v[4], 1e-12)   // elevation_sin
        assertEquals(1.0, v[5], 1e-12)                 // is_above_horizon
        assertEquals(0.710799473872992, v[6], 1e-12)   // rel_az_sin
        assertEquals(0.703394702810504, v[7], 1e-12)   // rel_az_cos
        assertEquals(1.606325374578246, v[8], 1e-12)   // airmass_ky
        assertEquals(0.0, v[9], 1e-12)                 // freq_loss_db (GPS L1)
        assertEquals(1.0, v[10], 1e-12)                // is_gps
        assertEquals(0.0, v[11], 1e-12)                // is_sbas
        assertEquals(0.0, v[12], 1e-12)                // is_glonass
        assertEquals(0.0, v[13], 1e-12)                // is_qzss
        assertEquals(0.0, v[14], 1e-12)                // is_beidou
        assertEquals(0.0, v[15], 1e-12)                // is_galileo
        assertEquals(0.0, v[16], 1e-12)                // is_navic
        assertEquals(0.436912058310266, v[17], 1e-12)  // rel_az_x_el
        assertEquals(0.997765440824003, v[18], 1e-12)  // cos_inc_x_airmass
        assertEquals(0.0, v[19], 1e-12)                // freq_loss_x_elev (L1)
    }

    @Test
    fun case2MatchesPythonReference_andFillsTrailingIndices() {
        val v = FeatureEngineering.buildOrientationFeatures(5.0, 200.0, 2_407_920_000.0, 5, 310.0)
        assertEquals(20, v.size)
        assertEquals(-0.936116806662859, v[0], 1e-12)  // s_body_x
        assertEquals(-0.340718653421610, v[1], 1e-12)  // s_body_y
        assertEquals(0.087155742747658, v[2], 1e-12)   // s_body_z
        assertEquals(0.087155742747658, v[3], 1e-12)   // cos_inc
        assertEquals(0.087155742747658, v[4], 1e-12)   // elevation_sin
        assertEquals(1.0, v[5], 1e-12)                 // is_above_horizon
        assertEquals(-0.939692620785908, v[6], 1e-12)  // rel_az_sin
        assertEquals(-0.342020143325669, v[7], 1e-12)  // rel_az_cos
        assertEquals(10.316278493021194, v[8], 1e-12)  // airmass_ky
        assertEquals(3.684913988187622, v[9], 1e-12)   // freq_loss_db
        assertEquals(0.0, v[10], 1e-12)                // is_gps
        assertEquals(0.0, v[11], 1e-12)                // is_sbas
        assertEquals(0.0, v[12], 1e-12)                // is_glonass
        assertEquals(0.0, v[13], 1e-12)                // is_qzss
        assertEquals(1.0, v[14], 1e-12)                // is_beidou
        assertEquals(0.0, v[15], 1e-12)                // is_galileo
        assertEquals(0.0, v[16], 1e-12)                // is_navic
        assertEquals(-0.029809019626209, v[17], 1e-12) // rel_az_x_el
        assertEquals(0.899122914450954, v[18], 1e-12)  // cos_inc_x_airmass
        assertEquals(0.321161415601727, v[19], 1e-12)  // freq_loss_x_elev

        // The old builder left indices 17-19 stale (0.0); they must be real values.
        assertTrue(v[17] != 0.0)
        assertTrue(v[18] != 0.0)
        assertTrue(v[19] != 0.0)
    }
}
