package app.chasovoy.neodiag;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Verifies the recorded bytes of a completed one-photo My Health transfer. */
final class NeoTransferReceipt {
    private static final int MAX_RECEIPT = 6 * 1024 * 1024;
    private static final int MAX_EVENTS = 16384;

    static VerifiedBackup read(InputStream input) throws IOException {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            require(count <= MAX_RECEIPT - encoded.size(), "receipt_size_limit");
            encoded.write(buffer, 0, count);
        }
        byte[] bytes = encoded.toByteArray();
        try {
            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            require(root.getInt("schema_version") == 1 && "my_health_hci".equals(root.getString("source")),
                    "unsupported_receipt");
            String device = root.getString("device_identity_sha256").toLowerCase(Locale.ROOT);
            require(device.matches("[0-9a-f]{64}"), "invalid_receipt_device");
            JSONObject observation = root.getJSONObject("observation");
            byte[] layout = hex(ok(observation, "watchface_layout").getString("raw_payload_hex"), 28);
            require(layout.length == 28 && layout[0] == 1 && layout[1] == 0
                    && layout[2] == 0 && layout[3] == 0, "unsupported_backup_layout");
            long id = photoId(ok(observation, "photo_dial_details"));
            require(ok(observation, "current_dial_slot").getInt("value") == 1, "backup_slot_mismatch");
            JSONArray events = root.getJSONArray("att");
            require(events.length() >= 8 && events.length() <= MAX_EVENTS, "receipt_event_count");
            Capture capture = new Capture(layout, id);
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.getJSONObject(i);
                capture.accept(event.getString("channel"), hex(event.getString("hex"), 514));
            }
            require(capture.complete(), "incomplete_receipt");
            validateUbg(capture.file, id);
            return new VerifiedBackup(capture.file, layout, digest(bytes), device, id, observation,
                    new JSONObject().put("source", "my_health_hci").put("watch_crc16", capture.crc));
        } catch (JSONException | IllegalArgumentException e) {
            throw new IOException("invalid_receipt", e);
        }
    }

    static final class VerifiedBackup {
        final byte[] file, layout;
        final String sha256, evidenceSha256, deviceIdentitySha256;
        final long photoId;
        final JSONObject observation, provenance;

        VerifiedBackup(byte[] file, byte[] layout, String evidence, String device, long id,
                JSONObject observation, JSONObject provenance) {
            this.file = file.clone();
            this.layout = layout.clone();
            sha256 = digest(file);
            evidenceSha256 = evidence;
            deviceIdentitySha256 = device;
            photoId = id;
            this.observation = observation;
            this.provenance = provenance;
        }

        void verifyLive(JSONObject live) throws IOException {
            try {
                require(ok(live, "current_dial_slot").getInt("value") == 1, "live_slot_mismatch");
                require(Arrays.equals(layout, hex(ok(live, "watchface_layout").getString("raw_payload_hex"), 28)),
                        "live_layout_mismatch");
                require(photoId(ok(live, "photo_dial_details")) == photoId, "live_photo_mismatch");
                JSONObject profile = observation.getJSONObject("profile");
                require(profile.getString("advertised_name").equals(
                        live.getJSONObject("device").getString("advertised_name")), "live_name_mismatch");
                for (String key : new String[]{"manufacturer", "firmware", "software"}) {
                    require(profile.getString(key).equals(ok(live.getJSONObject("reads"), key).getString("value")),
                            "live_profile_mismatch");
                }
                sameNumbers(live, "photo_api", "api_version", "support_type");
                sameNumbers(live, "photo_geometry", "width_px", "height_px", "corner_radius_px",
                        "thumb_width_px", "thumb_height_px", "thumb_corner_radius_px");
            } catch (JSONException e) {
                throw new IOException("incomplete_live_backup_evidence", e);
            }
        }

        private void sameNumbers(JSONObject live, String section, String... keys) throws IOException, JSONException {
            JSONObject before = ok(observation, section);
            JSONObject after = ok(live, section);
            for (String key : keys) {
                require(before.getInt(key) == after.getInt(key), "live_" + section + "_mismatch");
            }
        }
    }

    private static final class Capture {
        private final byte[] layout;
        private final long id;
        private final BitSet coverage = new BitSet();
        private byte[] file;
        private int stage, offset, end, crc, packet = 244;
        private boolean requested, negotiated;
        private DialReadback readback;
        private DialReadback.Query query;
        private final java.util.EnumSet<DialReadback.Query> observed =
                java.util.EnumSet.noneOf(DialReadback.Query.class);

        boolean complete() {
            return stage == 4 && readback == null && observed.size() == 3;
        }

        Capture(byte[] layout, long id) {
            this.layout = layout;
            this.id = id;
        }

        void accept(String channel, byte[] frame) throws IOException, JSONException {
            if (stage == 1 && "fee6".equals(channel)) {
                require(frame.length > 0 && frame.length <= 244 && frame.length <= end - offset,
                        "receipt_chunk_bounds");
                for (byte value : frame) {
                    require(!coverage.get(offset) || file[offset] == value, "receipt_conflicting_block");
                    file[offset] = value;
                    coverage.set(offset++);
                }
                return;
            }
            switch (stage) {
                case 0 -> {
                    require("fee2".equals(channel) && framed(frame, 9, 0x6e), "receipt_announce_missing");
                    long length = number(frame, 5, 4, false);
                    require(length >= 274 && length <= UbgPhotoFile.MAX_FILE_BYTES, "receipt_ubg_size");
                    file = new byte[(int) length];
                    stage++;
                }
                case 1 -> {
                    require("fee3".equals(channel) && offset == end, "receipt_incomplete_block");
                    if (framed(frame, 8, 0xba) && frame[5] == 1 && !requested && !negotiated) {
                        packet = (int) number(frame, 6, 2, true);
                        require(packet != 0, "receipt_packet_size");
                        negotiated = true;
                    } else if (framed(frame, 7, 0x6e)) {
                        long start = number(frame, 5, 2, false) * packet;
                        require(start <= file.length, "receipt_block_index");
                        requested = true;
                        offset = (int) start;
                        end = Math.min(offset + packet, file.length);
                    } else {
                        require(framed(frame, 9, 0x6e) && number(frame, 5, 2, false) == 65535
                                && coverage.nextClearBit(0) == file.length, "receipt_crc_or_coverage_missing");
                        crc = (int) number(frame, 7, 2, false);
                        require(crc == UbgPhotoFile.transferCrc(file), "receipt_transfer_crc_mismatch");
                        stage++;
                    }
                }
                case 2 -> {
                    require("fee2".equals(channel) && framed(frame, 9, 0x6e)
                            && number(frame, 5, 4, false) == 0, "receipt_commit_missing");
                    stage++;
                }
                case 3 -> {
                    require("fee2".equals(channel) && Arrays.equals(frame, DialReadback.setter(0x20, layout)),
                            "receipt_layout_write_mismatch");
                    stage++;
                }
                case 4 -> {
                    if (readback == null) {
                        require("fee2".equals(channel), "receipt_readback_request_missing");
                        for (DialReadback.Query candidate : new DialReadback.Query[]{
                                DialReadback.Query.PHOTOS, DialReadback.Query.LAYOUT, DialReadback.Query.SLOT}) {
                            DialReadback reader = new DialReadback(candidate, 0x20);
                            if (!observed.contains(candidate) && Arrays.equals(frame, reader.request())) {
                                query = candidate;
                                readback = reader;
                                break;
                            }
                        }
                        require(readback != null, "receipt_readback_request_mismatch");
                    } else {
                        require("fee3".equals(channel), "receipt_readback_response_missing");
                        JSONObject data = readback.accept(frame);
                        if (data == null) return;
                        switch (query) {
                            case PHOTOS -> require(photoId(data) == id, "receipt_photo_readback_mismatch");
                            case LAYOUT -> require(Arrays.equals(layout, readback.payload()), "receipt_layout_readback_mismatch");
                            case SLOT -> require(data.getInt("value") == 1, "receipt_slot_readback_mismatch");
                            default -> throw new IOException("invalid_receipt_query");
                        }
                        observed.add(query);
                        readback = null;
                    }
                }
                default -> throw new IOException("unexpected_receipt_event");
            }
        }
    }

    static void validateUbg(byte[] file, long id) throws IOException {
        require(file.length >= 274 && file.length <= UbgPhotoFile.MAX_FILE_BYTES, "ubg_file_size");
        require("UBG CODE".equals(new String(file, 0, 8, StandardCharsets.US_ASCII))
                && number(file, 8, 4, true) == file.length - 14 && number(file, 12, 4, true) == 1
                && number(file, 20, 4, true) == id, "backup_ubg_header");
        int main = sectionEnd(file, 256);
        require(number(file, 24, 4, true) == main - 256 && sectionEnd(file, main) == file.length - 2,
                "backup_resource_extents");
        require(number(file, file.length - 2, 2, true) == UbgPhotoFile.containerCrc(file),
                "backup_container_crc");
    }

    private static int sectionEnd(byte[] file, int at) throws IOException {
        require(at <= file.length - 10 && number(file, at, 4, true) == 0x205, "backup_resource_header");
        long size = number(file, at + 4, 4, true);
        long end = at + 8L + ((size + 3) & ~3L);
        require(size > 0 && end <= file.length - 2, "backup_resource_bounds");
        for (int p = at + 8 + (int) size; p < end; p++) require(file[p] == (byte) 255, "backup_padding");
        return (int) end;
    }

    private static long photoId(JSONObject photos) throws JSONException, IOException {
        JSONArray ids = photos.getJSONArray("photo_ids");
        require(photos.getInt("photo_count") == 1 && photos.getInt("pointer_flag") == 0 && ids.length() == 1,
                "backup_requires_single_photo");
        long id = ids.getLong(0);
        require(id > 0 && id <= Integer.MAX_VALUE, "backup_photo_id");
        return id;
    }

    private static JSONObject ok(JSONObject object, String section) throws JSONException, IOException {
        JSONObject row = object.getJSONObject(section);
        require("ok".equals(row.getString("status")), "missing_" + section);
        return row;
    }

    private static boolean framed(byte[] data, int length, int opcode) {
        return data.length == length && (data[0] & 255) == 254 && (data[1] & 255) == 234
                && data[2] == 0x20 && data[3] == length && (data[4] & 255) == opcode;
    }

    private static long number(byte[] data, int at, int count, boolean littleEndian) {
        long result = 0;
        for (int i = 0; i < count; i++) {
            result = (result << 8) | (data[at + (littleEndian ? count - 1 - i : i)] & 255);
        }
        return result;
    }

    private static byte[] hex(String text, int maxBytes) throws IOException {
        require(text.length() % 2 == 0 && text.length() <= 2 * maxBytes, "receipt_hex_bounds");
        byte[] bytes = new byte[text.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int high = Character.digit(text.charAt(2 * i), 16);
            int low = Character.digit(text.charAt(2 * i + 1), 16);
            require(high >= 0 && low >= 0, "receipt_invalid_hex");
            bytes[i] = (byte) (high * 16 + low);
        }
        return bytes;
    }

    static String digest(byte[] bytes) {
        try {
            return DialReadback.hex(MessageDigest.getInstance("SHA-256").digest(bytes)).toLowerCase(Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String deviceIdentitySha256(String address) {
        return DialReadback.hex(ThemeLayoutTrial.deviceIdentity(address)).toLowerCase(Locale.ROOT);
    }

    private static void require(boolean condition, String reason) throws IOException {
        if (!condition) throw new IOException(reason);
    }

    private NeoTransferReceipt() {}
}
