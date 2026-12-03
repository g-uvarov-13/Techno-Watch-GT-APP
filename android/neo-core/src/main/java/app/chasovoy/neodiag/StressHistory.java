package app.chasovoy.neodiag;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.ZoneId;

import static app.chasovoy.neodiag.DiagnosticReport.put;

/** Decodes the yesterday timing-stress grid returned by the MOYOUNG SDK. */
final class StressHistory {
    private static final int HEADER_BYTES = 8;
    private static final int SLOTS_PER_GRID = 48;
    private static final int MIN_FRAME_BYTES = HEADER_BYTES + SLOTS_PER_GRID - 1;
    private static final int MAX_FRAME_BYTES = HEADER_BYTES + SLOTS_PER_GRID;
    private static final int SLOT_MINUTES = 30;

    private final byte[] frame = new byte[MAX_FRAME_BYTES];
    private final ZoneId phoneTimeZone = ZoneId.systemDefault();
    private final LocalDate yesterday = LocalDate.now(phoneTimeZone).minusDays(1);
    private boolean terminal;
    private int received;

    static byte[] request(int flag) {
        if (!isFlag(flag)) {
            throw new IllegalArgumentException("invalid_header_flag");
        }
        return new byte[]{(byte) 0xFE, (byte) 0xEA, (byte) flag, HEADER_BYTES, (byte) 0xB9, 0x11, 0x03, 0x01};
    }

    JSONObject accept(byte[] fragment) {
        if (terminal || fragment == null || fragment.length == 0) {
            throw invalid("unexpected_stress_notification");
        }
        if (fragment.length > frame.length - received) {
            throw invalid("stress_length_overrun");
        }
        if (received > 0 && looksLikeNewFrame(fragment)) {
            throw invalid("interleaved_stress_frame");
        }
        System.arraycopy(fragment, 0, frame, received, fragment.length);
        received += fragment.length;
        for (int index = 0; index < Math.min(received, HEADER_BYTES); index++) {
            if (!validHeaderByte(index, Byte.toUnsignedInt(frame[index]))) {
                throw invalid("unexpected_stress_header");
            }
        }
        if (received < 4 || received < Byte.toUnsignedInt(frame[3])) {
            return null;
        }
        if (received != Byte.toUnsignedInt(frame[3])) {
            throw invalid("stress_length_overrun");
        }
        terminal = true;
        return decode();
    }

    private JSONObject decode() {
        JSONArray slots = new JSONArray();
        boolean hasNonzero = false;
        for (int offset = HEADER_BYTES; offset < received; offset++) {
            int index = offset - HEADER_BYTES;
            int raw = Byte.toUnsignedInt(frame[offset]);
            hasNonzero |= raw != 0;
            JSONObject slot = new JSONObject();
            put(slot, "index", index);
            put(slot, "minute_of_day", index * SLOT_MINUTES);
            put(slot, "value_raw", raw);
            put(slot, "status", raw == 0 ? "missing_or_unknown" : "raw_uninterpreted");
            slots.put(slot);
        }
        JSONObject result = new JSONObject();
        put(result, "status", hasNonzero ? "ok" : "empty");
        put(result, "calendar_date", yesterday.toString());
        put(result, "phone_time_zone", phoneTimeZone.getId());
        put(result, "slot_minutes", SLOT_MINUTES);
        put(result, "expected_slots", SLOTS_PER_GRID);
        put(result, "grid_status", slots.length() == SLOTS_PER_GRID ? "complete" : "partial");
        put(result, "slots", slots);
        return result;
    }

    private static boolean looksLikeNewFrame(byte[] fragment) {
        if (fragment.length < 5 || fragment[0] != (byte) 0xfe || fragment[1] != (byte) 0xea) {
            return false;
        }
        int flag = Byte.toUnsignedInt(fragment[2]);
        int length = Byte.toUnsignedInt(fragment[3]) + (flag == 0x21 ? 256 : 0);
        return (isFlag(flag) || flag == 0x21) && length >= fragment.length;
    }

    private static boolean validHeaderByte(int index, int value) {
        return switch (index) {
            case 0 -> value == 0xFE;
            case 1 -> value == 0xEA;
            case 2 -> isFlag(value);
            case 3 -> value == MIN_FRAME_BYTES || value == MAX_FRAME_BYTES;
            case 4 -> value == 0xB9;
            case 5 -> value == 0x11;
            case 6 -> value == 0x03;
            case 7 -> value == 0x01;
            default -> false;
        };
    }

    private static boolean isFlag(int flag) {
        return flag == 0x10 || flag == 0x20;
    }

    private IllegalArgumentException invalid(String reason) {
        terminal = true;
        return new IllegalArgumentException(reason);
    }
}
