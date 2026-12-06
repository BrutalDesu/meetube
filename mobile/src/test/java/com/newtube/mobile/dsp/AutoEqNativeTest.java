package com.newtube.mobile.dsp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AutoEqNativeTest {
    @Test
    public void parsesIndexAndFiltersMultiWordQueriesInRust() {
        assertTrue("MeetubeNative should be loaded for host unit tests", MeetubeNative.isAvailable());
        String markdown = "# Results\n"
                + "- [Sennheiser HD 650](./oratory1990/over-ear/Sennheiser%20HD%20650) by oratory1990\n"
                + "- [Sony WH-1000XM5](./crinacle/over-ear/Sony%20WH-1000XM5) by crinacle\n"
                + "- [Moondrop Chu II](./crinacle/in-ear/Moondrop%20Chu%20II) by crinacle\n";
        long handle = MeetubeNative.nativeAutoEqCreate(markdown);
        assertTrue(handle != 0L);
        try {
            String[] packed = MeetubeNative.nativeAutoEqPackEntries(handle);
            assertEquals(9, packed.length);
            assertEquals("Sennheiser HD 650", packed[0]);
            assertEquals("oratory1990/over-ear/Sennheiser%20HD%20650", packed[1]);
            assertEquals("oratory1990", packed[2]);

            assertArrayEquals(new int[] {1}, MeetubeNative.nativeAutoEqFilter(handle, "sony crinacle"));
            assertArrayEquals(new int[] {1, 2}, MeetubeNative.nativeAutoEqFilter(handle, "crinacle"));
            assertArrayEquals(new int[] {0, 1, 2}, MeetubeNative.nativeAutoEqFilter(handle, ""));
        } finally {
            MeetubeNative.nativeAutoEqDestroy(handle);
        }
    }
}
