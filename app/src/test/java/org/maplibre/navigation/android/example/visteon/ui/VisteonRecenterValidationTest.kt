package org.maplibre.navigation.android.example.visteon.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisteonRecenterValidationTest {

    @Test
    fun `isValidRecenterCoordinate rejects invalid, NaN, out-of-range, and Null Island coordinates`() {
        assertFalse(VisteonNavigationFragment.isValidRecenterCoordinate(Double.NaN, 80.27))
        assertFalse(VisteonNavigationFragment.isValidRecenterCoordinate(13.08, Double.POSITIVE_INFINITY))
        assertFalse(VisteonNavigationFragment.isValidRecenterCoordinate(91.0, 80.27))
        assertFalse(VisteonNavigationFragment.isValidRecenterCoordinate(13.08, -181.0))
        assertFalse(VisteonNavigationFragment.isValidRecenterCoordinate(0.0, 0.0))

        assertTrue(VisteonNavigationFragment.isValidRecenterCoordinate(13.0827, 80.2707))
        assertTrue(VisteonNavigationFragment.isValidRecenterCoordinate(-33.8688, 151.2093))
    }

    @Test
    fun `resolveRecenterZoom zooms in to default navigation level or preserves closer zoom`() {
        assertEquals(
            VisteonNavigationFragment.DEFAULT_RECENTER_ZOOM,
            VisteonNavigationFragment.resolveRecenterZoom(11.0),
            0.001
        )
        assertEquals(
            17.2,
            VisteonNavigationFragment.resolveRecenterZoom(17.2),
            0.001
        )
        assertEquals(
            VisteonNavigationFragment.DEFAULT_RECENTER_ZOOM,
            VisteonNavigationFragment.resolveRecenterZoom(Double.NaN),
            0.001
        )
    }
}
