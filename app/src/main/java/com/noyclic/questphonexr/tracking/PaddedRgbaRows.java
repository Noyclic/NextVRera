package com.noyclic.questphonexr.tracking;

import java.nio.ByteBuffer;

/** Strips camera row padding using one bulk copy per row, without a heap scratch row. */
final class PaddedRgbaRows {
    private PaddedRgbaRows() {}

    /**
     * The input is a caller-owned duplicate of the camera plane. Its position and limit
     * may change; the original camera buffer remains untouched. Output is flipped for reading.
     */
    static void pack(ByteBuffer input, ByteBuffer output, int rowBytes, int stride, int height) {
        if (rowBytes <= 0 || height <= 0 || stride < rowBytes) {
            throw new IllegalArgumentException("Invalid RGBA row dimensions or stride.");
        }
        long inputBytes = (long) (height - 1) * stride + rowBytes;
        long outputBytes = (long) rowBytes * height;
        if (inputBytes > input.remaining() || outputBytes > output.capacity()) {
            throw new IllegalArgumentException("Truncated RGBA plane or undersized packed buffer.");
        }

        int start = input.position();
        output.clear();
        for (int row = 0; row < height; row++) {
            int offset = start + row * stride;
            input.limit(offset + rowBytes);
            input.position(offset);
            output.put(input);
        }
        output.flip();
    }
}
