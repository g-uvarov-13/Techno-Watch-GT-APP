package app.chasovoy.neodiag;

import java.util.Arrays;

/** Raw image resource used by the Jieli 707 type-7, format-1 photo path. */
final class Jieli707PhotoCodec {
    static final int MAX_DIMENSION = 1024;
    private static final int TILE = 8;
    private static final int TILE_PIXELS = TILE * TILE;
    private static final int RAW_TILE_BYTES = TILE_PIXELS * 2;
    private static final int OFFSET_MASK = (1 << 22) - 1;
    private static final int RAW_FLAG = 1 << 31;

    static byte[] encode(int width, int height, int[] argb) {
        if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION
                || argb == null || argb.length != width * height) {
            throw new IllegalArgumentException("Unsupported Jieli 707 image geometry");
        }
        int columns = (width + TILE - 1) / TILE;
        int rows = (height + TILE - 1) / TILE;
        int directoryBytes = rows * columns * Integer.BYTES;
        byte[] resource = new byte[directoryBytes + rows * columns * RAW_TILE_BYTES];
        int[] pixels = new int[TILE_PIXELS];
        byte[] rle = new byte[RAW_TILE_BYTES + 1];
        int directoryOffset = 0;
        int payloadOffset = directoryBytes;
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                readTile(argb, width, height, column * TILE, row * TILE, pixels);
                int size = encodeRuns(pixels, rle);
                boolean raw = size >= RAW_TILE_BYTES;
                if (raw) {
                    size = RAW_TILE_BYTES;
                    for (int i = 0; i < TILE_PIXELS; i++) {
                        put16(resource, payloadOffset + 2 * i, pixels[i]);
                    }
                } else {
                    System.arraycopy(rle, 0, resource, payloadOffset, size);
                }
                // Bit 31 denotes raw data; bits 22–30 encode tile bytes; bits 0–21 encode its file offset.
                if (payloadOffset > OFFSET_MASK) {
                    throw new IllegalArgumentException("Jieli 707 resource offset is too large");
                }
                put32(resource, directoryOffset, (raw ? RAW_FLAG : 0) | (size << 22) | payloadOffset);
                directoryOffset += Integer.BYTES;
                payloadOffset += size;
            }
        }
        return Arrays.copyOf(resource, payloadOffset);
    }

    private static void readTile(int[] argb, int width, int height, int left, int top, int[] tile) {
        int right = Math.min(left + TILE - 1, width - 1);
        int lastColor = rgb565(argb[(height - 1) * width + right]);
        for (int y = 0; y < TILE; y++) {
            if (top + y >= height) {
                // Padded rows repeat the bottom-right pixel of this tile, regardless of row direction.
                Arrays.fill(tile, y * TILE, TILE_PIXELS, lastColor);
                break;
            }
            int offset = (top + y) * width;
            for (int x = 0; x < TILE; x++) {
                int sourceX = left + ((y & 1) == 0 ? x : TILE - 1 - x);
                tile[y * TILE + x] = rgb565(argb[offset + Math.min(sourceX, right)]);
            }
        }
    }

    private static int encodeRuns(int[] pixels, byte[] encoded) {
        int at = 0;
        int offset = 0;
        while (at < pixels.length) {
            int start = at++;
            if (at < pixels.length && pixels[at] == pixels[start]) {
                while (at < pixels.length && pixels[at] == pixels[start]) {
                    at++;
                }
                encoded[offset++] = (byte) (0x80 | (at - start));
                put16(encoded, offset, pixels[start]);
                offset += 2;
            } else {
                while (at < pixels.length && (at + 1 == pixels.length || pixels[at] != pixels[at + 1])) {
                    at++;
                }
                encoded[offset++] = (byte) (at - start);
                for (int i = start; i < at; i++) {
                    put16(encoded, offset, pixels[i]);
                    offset += 2;
                }
            }
        }
        return offset;
    }

    private static int rgb565(int argb) {
        return ((argb >>> 8) & 0xf800) | ((argb >>> 5) & 0x07e0) | ((argb >>> 3) & 0x001f);
    }

    static void put16(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) value;
        bytes[offset + 1] = (byte) (value >>> 8);
    }

    static void put32(byte[] bytes, int offset, int value) {
        put16(bytes, offset, value);
        put16(bytes, offset + 2, value >>> 16);
    }

    private Jieli707PhotoCodec() {}
}
