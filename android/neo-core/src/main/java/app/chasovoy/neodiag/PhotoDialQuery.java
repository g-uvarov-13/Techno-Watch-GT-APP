package app.chasovoy.neodiag;

import org.json.JSONObject;

import static app.chasovoy.neodiag.DiagnosticReport.put;

/** Bounded decoder for the three read-only B4/26 photo configuration queries. */
final class PhotoDialQuery {
    private static final int API = 0;
    private static final int GEOMETRY = 1;
    private static final int CAPACITY = 2;
    private static final int HEADER_BYTES = 7;
    private static final String[] DIMENSIONS = {"width_px", "height_px", "corner_radius_px", "thumb_width_px",
            "thumb_height_px", "thumb_corner_radius_px", "time_width_px", "time_height_px", "other_width_px", "other_height_px"};

    private final int sub;
    private final int length;
    private byte[] pending;
    private int received;
    private boolean terminal;

    PhotoDialQuery(int sub) {
        this.sub = sub;
        length = replyLength(sub);
    }

    static byte[] request(int flag, int sub) {
        replyLength(sub);
        if (!isFlag(flag)) {
            throw new IllegalArgumentException("Unsupported CRP frame flag");
        }
        return new byte[]{(byte) 0xfe, (byte) 0xea, (byte) flag, HEADER_BYTES, (byte) 0xb4, 0x26, (byte) sub};
    }

    JSONObject accept(byte[] fragment) {
        if (terminal) {
            throw new IllegalArgumentException("Photo query already ended");
        }
        try {
            if (fragment == null || fragment.length == 0) {
                throw new IllegalArgumentException("Missing photo reply");
            }
            if (pending != null) {
                if (fragment.length > length - received || looksLikeHeader(fragment)) {
                    throw new IllegalArgumentException("Invalid photo reply continuation");
                }
                System.arraycopy(fragment, 0, pending, received, fragment.length);
                received += fragment.length;
                return received == length ? complete(pending) : null;
            }
            if (fragment.length < HEADER_BYTES || fragment.length > length || !hasFrameStart(fragment)
                    || !isFlag(u8(fragment, 2)) || u8(fragment, 3) != length
                    || u8(fragment, 4) != 0xb4 || u8(fragment, 5) != 0x26 || u8(fragment, 6) != sub) {
                throw new IllegalArgumentException("Unexpected photo reply header or length");
            }
            if (fragment.length < length) {
                pending = new byte[length];
                System.arraycopy(fragment, 0, pending, 0, fragment.length);
                received = fragment.length;
                return null;
            }
            return complete(fragment);
        } catch (IllegalArgumentException e) {
            pending = null;
            terminal = true;
            throw e;
        }
    }

    private JSONObject complete(byte[] frame) {
        pending = null;
        terminal = true;
        JSONObject result = new JSONObject();
        put(result, "status", "ok");
        switch (sub) {
            case CAPACITY -> {
                long free = littleEndian16(frame, 7) | ((long) littleEndian16(frame, 9) << 16);
                int maximum = u8(frame, 11);
                int current = u8(frame, 12);
                if (current > maximum) {
                    throw new IllegalArgumentException("Photo count exceeds capacity");
                }
                put(result, "free_bytes", free);
                put(result, "max_photos", maximum);
                put(result, "current_photos", current);
            }
            case API -> {
                put(result, "api_version", u8(frame, 7));
                put(result, "support_type", u8(frame, 8));
            }
            case GEOMETRY -> {
                if (littleEndian16(frame, 7) == 0 || littleEndian16(frame, 9) == 0) {
                    throw new IllegalArgumentException("Empty main photo geometry");
                }
                for (int i = 0; i < DIMENSIONS.length; i++) {
                    put(result, DIMENSIONS[i], littleEndian16(frame, HEADER_BYTES + 2 * i));
                }
            }
            default -> throw new IllegalArgumentException("Unsupported photo query");
        }
        return result;
    }

    private static int replyLength(int sub) {
        return switch (sub) {
            case API -> 9;
            case GEOMETRY -> 27;
            case CAPACITY -> 13;
            default -> throw new IllegalArgumentException("Unsupported photo query");
        };
    }

    private static boolean isFlag(int flag) {
        return flag == 0x10 || flag == 0x20;
    }

    private static boolean hasFrameStart(byte[] bytes) {
        return bytes.length >= 2 && u8(bytes, 0) == 0xfe && u8(bytes, 1) == 0xea;
    }

    private static boolean looksLikeHeader(byte[] bytes) {
        return bytes.length >= HEADER_BYTES && hasFrameStart(bytes) && isFlag(u8(bytes, 2))
                && u8(bytes, 3) >= HEADER_BYTES;
    }

    private static int littleEndian16(byte[] bytes, int offset) {
        return u8(bytes, offset) | (u8(bytes, offset + 1) << 8);
    }

    private static int u8(byte[] bytes, int offset) {
        return Byte.toUnsignedInt(bytes[offset]);
    }
}
