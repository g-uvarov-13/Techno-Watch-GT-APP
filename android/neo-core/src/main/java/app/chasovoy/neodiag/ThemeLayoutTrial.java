package app.chasovoy.neodiag;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;

/** Eligibility and recovery decisions shared by the BLE session and JVM checks. */
final class ThemeLayoutTrial {
    static final int TRIAL_RGB = 0x46ECDE;
    private static final int JOURNAL_MAGIC = 0x4E445432;
    private static final int DIGEST_BYTES = 32;
    private static final int JOURNAL_BODY_BYTES = 5 + 2 * DIGEST_BYTES + 2 * DialReadback.LAYOUT_BYTES;
    static final int JOURNAL_BYTES = JOURNAL_BODY_BYTES + DIGEST_BYTES;

    enum Decision { BLOCKED, RECOVER_ALREADY_ORIGINAL, RECOVER_RESTORE }

    static String ineligibility(JSONObject report, byte[] layout, int writeBudget) {
        JSONObject slot = result(report, DialReadback.Query.SLOT.key);
        if (slot == null || slot.optInt("value", -1) != 1) {
            return "current_slot_is_not_custom";
        }
        if (writeBudget < 35) {
            return "mtu_write_budget_too_small";
        }
        if (layout.length != DialReadback.LAYOUT_BYTES || unsigned(layout, 0) != 1
                || unsigned(layout, 1) != 0 || unsigned(layout, 2) != 0) {
            return "layout_not_fixed_digital_photo";
        }
        if (unsigned(layout, 4) != 0xFF) {
            return "layout_alpha_not_opaque";
        }
        JSONObject photos = result(report, DialReadback.Query.PHOTOS.key);
        JSONObject capacity = result(report, "photo_capacity");
        int count = photos == null ? -1 : photos.optInt("photo_count", -1);
        int maximum = capacity == null ? -1 : capacity.optInt("max_photos", -1);
        if (maximum > 127 || count < 1 || count > maximum || count != capacity.optInt("current_photos", -1)
                || photos.optInt("pointer_flag", -1) != 0 || unsigned(layout, 3) >= count) {
            return "photo_album_layout_unconfirmed";
        }
        JSONObject geometry = result(report, "photo_geometry");
        int width = geometry == null ? -1 : geometry.optInt("width_px", -1);
        int height = geometry == null ? -1 : geometry.optInt("height_px", -1);
        int timeWidth = geometry == null ? -1 : geometry.optInt("time_width_px", -1);
        int timeHeight = geometry == null ? -1 : geometry.optInt("time_height_px", -1);
        if (width <= 0 || height <= 0 || timeWidth <= 0 || timeHeight <= 0 || timeWidth > width || timeHeight > height) {
            return "photo_geometry_unconfirmed";
        }
        int timeElements = 0;
        for (int offset = 8; offset < layout.length; offset += 5) {
            if (unsigned(layout, offset) == 7) {
                int x = DialReadback.u16(layout, offset + 1);
                int y = DialReadback.u16(layout, offset + 3);
                if (x > width - timeWidth || y > height - timeHeight) {
                    return "visible_digital_time_unconfirmed";
                }
                timeElements++;
            }
        }
        return timeElements == 1 ? null : "visible_digital_time_unconfirmed";
    }

    static byte[] changedRgb(byte[] original, int rgb) {
        if (original.length != DialReadback.LAYOUT_BYTES || (rgb & 0xFF000000) != 0) {
            throw new IllegalArgumentException("invalid_layout_color");
        }
        byte[] target = original.clone();
        target[5] = (byte) (rgb >>> 16);
        target[6] = (byte) (rgb >>> 8);
        target[7] = (byte) rgb;
        return target;
    }

    static String argb(byte[] layout) {
        return DialReadback.hex(Arrays.copyOfRange(layout, 4, 8));
    }

    static boolean sameLayout(byte[] actual, byte[] expected) {
        return actual != null && expected != null && Arrays.equals(actual, expected);
    }

    static byte[] deviceIdentity(String address) {
        if (address == null || !address.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) {
            throw new IllegalArgumentException("invalid_trial_device_binding");
        }
        MessageDigest digest = digest();
        digest.update("NEO/WN01/MOYOUNG-V2/JLQFN707MXO1.3/MOY-W6E2-2.0.8/JIELI-TRIAL-V1"
                .getBytes(StandardCharsets.US_ASCII));
        digest.update(address.toUpperCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
        return digest.digest();
    }

    static byte[] binding(byte[] deviceIdentity, int slot, byte[]... observations) {
        if (deviceIdentity.length != DIGEST_BYTES || slot < 1 || slot > 127) {
            throw new IllegalArgumentException("invalid_trial_device_binding");
        }
        MessageDigest digest = digest();
        digest.update(deviceIdentity);
        digest.update((byte) slot);
        for (byte[] part : observations) {
            if (part == null || part.length > 511) {
                throw new IllegalArgumentException("trial_inventory_unconfirmed");
            }
            digest.update((byte) (part.length >>> 8));
            digest.update((byte) part.length);
            digest.update(part);
        }
        return digest.digest();
    }

    static byte[] encodeJournal(Snapshot pending) {
        ByteBuffer encoded = ByteBuffer.allocate(JOURNAL_BYTES);
        encoded.putInt(JOURNAL_MAGIC).put((byte) (pending == null ? 0 : 1));
        if (pending != null) {
            encoded.put(pending.deviceIdentity).put(pending.binding).put(pending.original).put(pending.target);
        }
        encoded.position(JOURNAL_BODY_BYTES);
        encoded.put(digest().digest(Arrays.copyOf(encoded.array(), JOURNAL_BODY_BYTES)));
        return encoded.array();
    }

    static Snapshot decodeJournal(byte[] bytes) {
        if (bytes.length != JOURNAL_BYTES || !MessageDigest.isEqual(
                digest().digest(Arrays.copyOf(bytes, JOURNAL_BODY_BYTES)),
                Arrays.copyOfRange(bytes, JOURNAL_BODY_BYTES, JOURNAL_BYTES))) {
            throw new IllegalArgumentException("pending_journal_invalid");
        }
        ByteBuffer encoded = ByteBuffer.wrap(bytes);
        if (encoded.getInt() != JOURNAL_MAGIC) {
            throw new IllegalArgumentException("pending_journal_invalid");
        }
        byte state = encoded.get();
        if (state == 0 && Arrays.equals(bytes, encodeJournal(null))) {
            return null;
        }
        if (state != 1) {
            throw new IllegalArgumentException("pending_journal_invalid");
        }
        byte[] deviceIdentity = new byte[DIGEST_BYTES];
        byte[] binding = new byte[DIGEST_BYTES];
        byte[] original = new byte[DialReadback.LAYOUT_BYTES];
        byte[] target = new byte[DialReadback.LAYOUT_BYTES];
        encoded.get(deviceIdentity).get(binding).get(original).get(target);
        return new Snapshot(deviceIdentity, binding, original, target);
    }

    private static JSONObject result(JSONObject report, String key) {
        JSONObject value = report.optJSONObject(key);
        return value != null && "ok".equals(value.optString("status")) ? value : null;
    }

    private static int unsigned(byte[] layout, int offset) {
        return DialReadback.u8(layout, offset);
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static final class Snapshot {
        private final byte[] deviceIdentity;
        private final byte[] binding;
        final byte[] original;
        final byte[] target;

        Snapshot(byte[] deviceIdentity, byte[] binding, byte[] original, byte[] target) {
            if (deviceIdentity.length != DIGEST_BYTES || binding.length != DIGEST_BYTES || original.length != DialReadback.LAYOUT_BYTES
                    || unsigned(original, 0) != 1 || unsigned(original, 1) != 0 || unsigned(original, 2) != 0
                    || unsigned(original, 4) != 0xFF || sameLayout(original, target)
                    || !sameLayout(changedRgb(original, TRIAL_RGB), target)) {
                throw new IllegalArgumentException("pending_layout_pair_invalid");
            }
            this.deviceIdentity = deviceIdentity.clone();
            this.binding = binding.clone();
            this.original = original.clone();
            this.target = target.clone();
        }

        boolean matchesDevice(byte[] observed) {
            return MessageDigest.isEqual(deviceIdentity, observed);
        }

        Decision recovery(byte[] deviceAndInventory, byte[] observedLayout) {
            if (!MessageDigest.isEqual(binding, deviceAndInventory)) {
                return Decision.BLOCKED;
            }
            if (sameLayout(observedLayout, original)) {
                return Decision.RECOVER_ALREADY_ORIGINAL;
            }
            return sameLayout(observedLayout, target) ? Decision.RECOVER_RESTORE : Decision.BLOCKED;
        }
    }

    private ThemeLayoutTrial() {}
}
