package app.chasovoy.neodiag;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.UUID;

import static app.chasovoy.neodiag.DiagnosticReport.put;

final class NeoGattTrace {
    private static final int EVENT_LIMIT = 256;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private final DiagnosticReport report;
    private final JSONArray events = new JSONArray();
    private final long started = SystemClock.elapsedRealtime();
    private int dropped;

    NeoGattTrace(DiagnosticReport report) {
        this.report = report;
        report.set("gatt_trace", events);
    }

    void add(String direction, String operation, UUID uuid, String status, Integer androidStatus,
            byte[] confirmedFrame) {
        add(direction, operation, uuid, status, androidStatus, null, confirmedFrame, null, null);
    }

    void rejected(String operation, UUID uuid, String reason, byte[] value, int previewLimit) {
        byte[] preview = value != null && previewLimit > 0
                ? Arrays.copyOf(value, Math.min(value.length, Math.min(previewLimit, 6))) : null;
        add("rx", operation, uuid, "malformed", null, reason, null, preview,
                value == null ? null : value.length);
    }

    void finish() {
        if (dropped > 0) {
            report.set("gatt_trace_dropped", dropped);
        }
    }

    private void add(String direction, String operation, UUID uuid, String status, Integer androidStatus,
            String reason, byte[] confirmedFrame, byte[] preview, Integer receivedBytes) {
        if (events.length() >= EVENT_LIMIT) {
            dropped++;
            return;
        }
        JSONObject row = new JSONObject();
        put(row, "elapsed_ms", SystemClock.elapsedRealtime() - started);
        put(row, "direction", direction);
        put(row, "operation", operation);
        put(row, "uuid", uuid == null ? null : uuid.toString());
        put(row, "status", status);
        put(row, "android_status", androidStatus);
        put(row, "reason", reason);
        put(row, "bytes_hex", hex(confirmedFrame));
        put(row, "preview_hex", hex(preview));
        put(row, "received_bytes", receivedBytes);
        events.put(row);
        report.trace(operation, status, reason);
    }

    private static String hex(byte[] frame) {
        if (frame == null) {
            return null;
        }
        StringBuilder hex = new StringBuilder(frame.length * 2);
        for (byte signed : frame) {
            int value = Byte.toUnsignedInt(signed);
            hex.append(HEX[value >>> 4]).append(HEX[value & 0x0F]);
        }
        return hex.toString();
    }
}
