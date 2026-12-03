package app.chasovoy.neodiag;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static app.chasovoy.neodiag.Jieli707PhotoCodec.put16;
import static app.chasovoy.neodiag.Jieli707PhotoCodec.put32;

/** Container for a single fixed photo and its thumbnail, with no pointer resources. */
final class UbgPhotoFile {
    static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final byte[] MAGIC = "UBG CODE".getBytes(StandardCharsets.US_ASCII);
    private static final int PREFIX_BYTES = 12;
    private static final int DATA_OFFSET = 256;
    private static final int CRC_BYTES = 2;
    private static final int ENTRY_HEADER_BYTES = 8;
    private static final int PHOTO_RESOURCE = 0x0205;

    static byte[] build(byte[] background, byte[] thumbnail, int photoId) {
        if (photoId <= 0 || background == null || thumbnail == null
                || background.length == 0 || thumbnail.length == 0) {
            throw new IllegalArgumentException("Single-photo container requires two resources and a positive photo ID");
        }
        if (!fits(background.length, thumbnail.length)) {
            throw new IllegalArgumentException("Photo container is too large");
        }
        int thumbnailSize = sectionBytes(thumbnail.length);
        int total = DATA_OFFSET + thumbnailSize + sectionBytes(background.length) + CRC_BYTES;
        byte[] file = new byte[total];
        System.arraycopy(MAGIC, 0, file, 0, MAGIC.length);
        put32(file, MAGIC.length, total - PREFIX_BYTES - CRC_BYTES);
        file[PREFIX_BYTES] = 1;
        put32(file, PREFIX_BYTES + 8, photoId);
        put32(file, PREFIX_BYTES + 12, thumbnailSize);
        writeSection(file, DATA_OFFSET, thumbnail);
        writeSection(file, DATA_OFFSET + thumbnailSize, background);
        put16(file, total - CRC_BYTES, crc(file, PREFIX_BYTES, total - CRC_BYTES));
        return file;
    }

    static boolean fits(int backgroundBytes, int thumbnailBytes) {
        return backgroundBytes > 0 && thumbnailBytes > 0
                && backgroundBytes <= MAX_FILE_BYTES && thumbnailBytes <= MAX_FILE_BYTES
                && DATA_OFFSET + sectionBytes(backgroundBytes) + sectionBytes(thumbnailBytes) + CRC_BYTES <= MAX_FILE_BYTES;
    }

    static int containerCrc(byte[] file) {
        return crc(file, PREFIX_BYTES, file.length - CRC_BYTES);
    }

    static int transferCrc(byte[] file) {
        return crc(file, 0, file.length);
    }

    private static int sectionBytes(int size) {
        return ENTRY_HEADER_BYTES + ((size + 3) & ~3);
    }

    private static void writeSection(byte[] file, int offset, byte[] resource) {
        put32(file, offset, PHOTO_RESOURCE);
        put32(file, offset + Integer.BYTES, resource.length);
        System.arraycopy(resource, 0, file, offset + ENTRY_HEADER_BYTES, resource.length);
        Arrays.fill(file, offset + ENTRY_HEADER_BYTES + resource.length, offset + sectionBytes(resource.length), (byte) 0xff);
    }

    private static int crc(byte[] file, int start, int end) {
        int crc = 0xfeea;
        for (int i = start; i < end; i++) {
            int swapped = (((crc & 0xff) << 8) | (crc >>> 8)) ^ Byte.toUnsignedInt(file[i]);
            int nibble = swapped ^ ((swapped & 0xff) >>> 4);
            int extended = nibble ^ ((nibble & 0xff) << 12);
            crc = (extended ^ ((extended & 0xff) << 5)) & 0xffff;
        }
        return crc;
    }

    private UbgPhotoFile() {}
}
