package app.chasovoy.neodiag;

import java.util.Date;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class OxygenHistory {
    private byte[] frame;
    private int received;
    private boolean finished;
    private long receivedAtMillis;
    private TimeZone receivedZone;

    static byte[] request(int headerFlag) {
        if (headerFlag != 0x10 && headerFlag != 0x20) {
            throw new IllegalArgumentException("invalid_header_flag");
        }
        return new byte[]{(byte) 0xfe, (byte) 0xea, (byte) headerFlag, 6, (byte) 0xab, 2};
    }

    JSONObject accept(byte[] fragment) {
        return accept(fragment, System.currentTimeMillis(), TimeZone.getDefault().getID());
    }

    JSONObject accept(byte[] fragment, long receivedAt, String zoneId) {
        if (finished || fragment == null || fragment.length == 0) {
            throw invalid("unexpected_history_notification");
        }
        if (frame == null) {
            if (fragment.length < 5 || fragment[0] != (byte) 0xfe || fragment[1] != (byte) 0xea
                    || fragment[4] != (byte) 0xab) {
                throw invalid("unexpected_history_header");
            }
            int mode = Byte.toUnsignedInt(fragment[2]);
            int length = Byte.toUnsignedInt(fragment[3]);
            if (mode == 0x21) {
                length += 256;
            } else if (mode != 0x20 && !(mode == 0x10 && length <= 127)) {
                throw invalid("unsupported_history_frame_format");
            }
            // The SDK decodes two prefix bytes and complete five-byte records.
            if (length < 12 || (length - 7) % 5 != 0) {
                throw invalid("no_decodable_history_records");
            }
            frame = new byte[length];
            receivedAtMillis = receivedAt;
            receivedZone = TimeZone.getTimeZone(java.time.ZoneId.of(zoneId));
        } else if (fragment.length >= 5 && fragment[0] == (byte) 0xfe && fragment[1] == (byte) 0xea
                && (fragment[2] == 0x10 || fragment[2] == 0x20 || fragment[2] == 0x21)) {
            // A new frame is ambiguous while the previous notification is incomplete.
            throw invalid("interleaved_history_frame");
        }
        if (fragment.length > frame.length - received) {
            throw invalid("history_length_overrun");
        }
        System.arraycopy(fragment, 0, frame, received, fragment.length);
        received += fragment.length;
        if (received > 5 && frame[5] != 2) {
            throw invalid("unexpected_history_subtype");
        }
        if (received < frame.length) {
            return null;
        }
        finished = true;
        try {
            return decode();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private JSONObject decode() throws JSONException {
        JSONArray rows = new JSONArray();
        TimeZone zone = receivedZone;
        for (int offset = 7; offset < frame.length; offset += 5) {
            int percent = Byte.toUnsignedInt(frame[offset]);
            if (percent > 100) {
                throw invalid("invalid_oxygen_value");
            }
            long seconds = Integer.toUnsignedLong((frame[offset + 1] & 255) | (frame[offset + 2] & 255) << 8
                    | (frame[offset + 3] & 255) << 16 | (frame[offset + 4] & 255) << 24);
            long millis = seconds * 1000L;
            // Same GMT+8 baseline and DST convention as CRPBleTimeFormatter.changeLocalTimeZone.
            long epochMillis = millis + 8 * 3_600_000L - zone.getRawOffset();
            if (zone.inDaylightTime(new Date(millis))) {
                epochMillis -= zone.getDSTSavings();
            }
            JSONObject row = new JSONObject().put("watch_seconds", seconds).put("epoch_ms", epochMillis);
            if (percent > 0) {
                row.put("percent", percent);
            } else {
                row.put("wire_value", 0).put("status", "zero_value_uninterpreted");
            }
            rows.put(row);
        }
        return new JSONObject().put("status", "ok").put("count", rows.length()).put("records", rows)
                .put("phone_time_zone", zone.getID()).put("phone_zone_id", zone.getID())
                .put("received_at_ms", receivedAtMillis).put("frame_bytes", frame.length)
                .put("frame_sha256", frameHash()).put("prefix_byte", Byte.toUnsignedInt(frame[6]));
    }

    private String frameHash() {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(frame);
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 15, 16));
                hex.append(Character.forDigit(value & 15, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String frameHex() {
        if(!finished||frame==null||received!=frame.length)throw new IllegalStateException("incomplete_oxygen_history");
        return DialReadback.hex(frame);
    }

    private IllegalArgumentException invalid(String reason) {
        finished = true;
        return new IllegalArgumentException(reason);
    }
}
