package com.noyclic.questphonexr.tracking;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.nio.ByteBuffer;
import org.junit.Test;

public final class PaddedRgbaRowsTest {
    @Test
    public void packsDirectRowsWithOffsetAndNoTrailingPadding() {
        ByteBuffer camera = ByteBuffer.allocateDirect(20)
                .put(new byte[] {99, 99, 1, 2, 3, 4, 5, 6, 7, 8, 99, 99, 9, 10, 11, 12, 13, 14, 15, 16});
        camera.position(2);
        ByteBuffer packed = ByteBuffer.allocateDirect(18);
        PaddedRgbaRows.pack(camera.duplicate(), packed, 8, 10, 2);
        byte[] actual = new byte[packed.remaining()];
        packed.get(actual);
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}, actual);
        assertEquals(2, camera.position());
    }

    @Test
    public void rejectsTruncatedPlaneBeforeWriting() {
        ByteBuffer output = ByteBuffer.allocateDirect(16);
        output.position(3);
        try {
            PaddedRgbaRows.pack(ByteBuffer.allocateDirect(17), output, 8, 10, 2);
            fail("truncated camera plane accepted");
        } catch (IllegalArgumentException expected) {
            assertEquals(3, output.position());
        }
    }

    @Test
    public void rejectsOverlappingRows() {
        try {
            PaddedRgbaRows.pack(ByteBuffer.allocate(16), ByteBuffer.allocate(16), 8, 7, 2);
            fail("row stride below row width accepted");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
