package app.chasovoy.neodiag;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;

import static app.chasovoy.neodiag.DiagnosticReport.put;

/** Wire formats of the four Jieli snapshot reads and the display-slot readback. */
final class DialReadback {
    static final int LAYOUT_BYTES = 28;
    private static final int FRAME_LIMIT = 511;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    enum Query {
        LAYOUT("watchface_layout", 0xB4, 0x26, 0x04), PHOTOS("photo_dial_details", 0xB4, 0x26, 0x05),
        INVENTORY("dial_inventory", 0xB4, 0x12), CURRENT("current_dial_inventory", 0xB4, 0x10),
        SLOT("current_dial_slot", 0x29);

        final String key;
        final int[] headerTail;

        Query(String key, int... headerTail) {
            this.key = key;
            this.headerTail = headerTail;
        }

        int payloadOffset() {
            return 4 + headerTail.length;
        }
    }

    private final Query query;
    private final int flag;
    private final byte[] frame = new byte[FRAME_LIMIT];
    private int received;
    private boolean terminal;
    private boolean decoded;

    DialReadback(Query query, int flag) {
        this.query = query;
        this.flag = flag;
    }

    byte[] request() {
        return requestHeader(flag, query.payloadOffset(), query.headerTail);
    }

    static byte[] setter(int flag, byte[] layout) {
        if (layout.length != LAYOUT_BYTES) {
            throw new IllegalArgumentException("invalid_layout_size");
        }
        byte[] setter = requestHeader(flag, 7 + LAYOUT_BYTES, 0xB4, 0x26, 0x03);
        System.arraycopy(layout, 0, setter, 7, LAYOUT_BYTES);
        return setter;
    }

    static byte[] selectPhotoDial(int flag) {
        if (flag != 0x20) {
            throw new IllegalArgumentException("slot_select_header_not_supported");
        }
        // WN01: WatchNeo01 custom index 0 -> MoYoungHealthDevice +1 -> s8.a0.n.
        // Only this fixed photo-dial selection is admitted; this is not a general slot setter.
        return new byte[]{(byte) 0xFE, (byte) 0xEA, 0x20, 0x06, 0x19, 0x01};
    }

    static boolean isPhotoDialSelectionObservation(byte[] frame) {
        return Arrays.equals(frame, new byte[]{(byte) 0xFE, (byte) 0xEA, 0x20, 0x06, 0x29, 0x01});
    }

    JSONObject accept(byte[] fragment) {
        if (terminal || fragment == null || fragment.length == 0 || fragment.length > FRAME_LIMIT - received) {
            throw invalid("invalid_dial_notification");
        }
        if (received > 0 && fragment.length >= 4 && u8(fragment, 0) == 0xFE && u8(fragment, 1) == 0xEA
                && (u8(fragment, 2) == 0x21 || ((u8(fragment, 2) == 0x10 || u8(fragment, 2) == 0x20)
                && u8(fragment, 3) >= 5))) {
            throw invalid("interleaved_dial_frame");
        }
        System.arraycopy(fragment, 0, frame, received, fragment.length);
        received += fragment.length;
        validateHeader();
        if (received < 4) {
            return null;
        }
        int flag = u8(frame, 2);
        int length = u8(frame, 3) + (flag == 0x21 ? 256 : 0);
        int payloadBytes = length - query.payloadOffset();
        if ((flag == 0x10 && length > 127) || !validLength(payloadBytes) || received > length) {
            throw invalid("invalid_dial_frame_length");
        }
        if (received < length) {
            return null;
        }
        terminal = true;
        JSONObject data = decode();
        decoded = true;
        return data;
    }

    byte[] payload() {
        if (!decoded) {
            throw new IllegalStateException("no complete dial response");
        }
        return Arrays.copyOfRange(frame, query.payloadOffset(), received);
    }

    byte[] acceptedFrame() {
        if (!decoded) {
            throw new IllegalStateException("no complete dial response");
        }
        return Arrays.copyOf(frame, received);
    }

    private void validateHeader() {
        if (u8(frame, 0) != 0xFE || (received >= 2 && u8(frame, 1) != 0xEA)
                || (received >= 3 && u8(frame, 2) != 0x10 && u8(frame, 2) != 0x20 && u8(frame, 2) != 0x21)) {
            throw invalid("invalid_dial_frame_header");
        }
        for (int index = 4; index < Math.min(query.payloadOffset(), received); index++) {
            if (u8(frame, index) != query.headerTail[index - 4]) {
                throw invalid("unexpected_dial_reply");
            }
        }
    }

    private boolean validLength(int payloadBytes) {
        return switch (query) {
            case LAYOUT -> payloadBytes == LAYOUT_BYTES;
            case PHOTOS -> payloadBytes >= 8;
            case INVENTORY -> payloadBytes >= 0 && payloadBytes % 4 == 0;
            case CURRENT -> payloadBytes >= 9;
            case SLOT -> payloadBytes == 1;
        };
    }

    private JSONObject decode() {
        int start = query.payloadOffset();
        JSONObject data = new JSONObject();
        put(data, "status", "ok");
        switch (query) {
            case LAYOUT -> {
                put(data, "watchface_type", u8(frame, start));
                put(data, "show_pointer", u8(frame, start + 1));
                put(data, "display_mode", u8(frame, start + 2));
                put(data, "fixed_photo_index", u8(frame, start + 3));
                put(data, "argb_hex", hex(frame, start + 4, start + 8));
                JSONArray elements = new JSONArray();
                for (int index = start + 8; index < received; index += 5) {
                    JSONObject element = new JSONObject();
                    put(element, "type", u8(frame, index));
                    put(element, "x", (int) (short) u16(frame, index + 1));
                    put(element, "y", (int) (short) u16(frame, index + 3));
                    elements.put(element);
                }
                put(data, "elements", elements);
            }
            case PHOTOS -> decodePhotos(data, start);
            case INVENTORY -> put(data, "ids", idArray(start, received));
            case CURRENT -> {
                put(data, "current_id", u32(frame, start));
                put(data, "max_size_raw", u32(frame, start + 4));
                JSONArray templates = new JSONArray();
                for (int index = start + 8; index < received; index++) {
                    templates.put(u8(frame, index));
                }
                put(data, "supported_templates", templates);
            }
            case SLOT -> {
                int slot = u8(frame, start);
                if (slot < 1 || slot > 127) {
                    throw invalid("invalid_display_slot");
                }
                put(data, "value", slot);
            }
        }
        if (query != Query.SLOT) {
            put(data, "raw_payload_hex", hex(frame, start, received));
        }
        return data;
    }

    private void decodePhotos(JSONObject data, int start) {
        int count = u8(frame, start);
        int pointer = u8(frame, start + 1);
        int idsStart = start + 8;
        int idsEnd = idsStart + 4 * count;
        int handIdStart = idsEnd + 4 * count;
        if (count > 127 || idsEnd > received || (pointer == 1 && handIdStart + 4 > received)) {
            throw invalid("invalid_dial_photo_count");
        }
        java.util.HashSet<Long> seen = new java.util.HashSet<>();
        for (int offset = idsStart; offset < idsEnd; offset += 4) {
            if (!seen.add(u32(frame, offset))) {
                throw invalid("duplicate_photo_id");
            }
        }
        put(data, "photo_count", count);
        put(data, "pointer_flag", pointer);
        put(data, "opaque_prefix_hex", hex(frame, start + 1, idsStart));
        put(data, "photo_ids", idArray(idsStart, idsEnd));
        put(data, "opaque_suffix_hex", hex(frame, idsEnd, received));
        if (pointer == 1) {
            put(data, "hand_id", u32(frame, handIdStart));
        }
    }

    private JSONArray idArray(int start, int end) {
        JSONArray values = new JSONArray();
        for (int index = start; index < end; index += 4) {
            values.put(u32(frame, index));
        }
        return values;
    }

    private static byte[] requestHeader(int flag, int size, int... opcodes) {
        if (flag != 0x10 && flag != 0x20) {
            throw new IllegalArgumentException("invalid_header_flag");
        }
        byte[] frame = new byte[size];
        frame[0] = (byte) 0xFE;
        frame[1] = (byte) 0xEA;
        frame[2] = (byte) flag;
        frame[3] = (byte) size;
        for (int index = 0; index < opcodes.length; index++) {
            frame[4 + index] = (byte) opcodes[index];
        }
        return frame;
    }

    static String hex(byte[] bytes) {
        return hex(bytes, 0, bytes.length);
    }

    private static String hex(byte[] bytes, int start, int end) {
        StringBuilder encoded = new StringBuilder((end - start) * 2);
        for (int index = start; index < end; index++) {
            int value = u8(bytes, index);
            encoded.append(HEX[value >>> 4]).append(HEX[value & 0x0F]);
        }
        return encoded.toString();
    }

    static int u8(byte[] source, int offset) {
        return Byte.toUnsignedInt(source[offset]);
    }

    static int u16(byte[] source, int offset) {
        return u8(source, offset) | u8(source, offset + 1) << 8;
    }

    private static long u32(byte[] source, int offset) {
        return u16(source, offset) | (long) u16(source, offset + 2) << 16;
    }

    private IllegalArgumentException invalid(String reason) {
        terminal = true;
        return new IllegalArgumentException(reason);
    }
}
