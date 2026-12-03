package app.chasovoy.neodiag;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.UUID;

/** Durable single-attempt journal. A failed or interrupted mutation stays pending. */
final class NeoTransferJournal implements AutoCloseable {
    private static boolean leased;
    private static final long MAX_LOG_BYTES = 8L * 1024 * 1024;
    private static final int WINDOW = 16;
    private final ArrayDeque<String> firstEvents = new ArrayDeque<>();
    private final ArrayDeque<String> lastEvents = new ArrayDeque<>();
    private final AtomicFile state;
    private final File log;
    private final long started = SystemClock.elapsedRealtime();
    private final JSONObject record;
    private boolean open = true;
    private long logBytes;
    private int eventCount;

    static synchronized NeoTransferJournal arm(Context context, JSONObject baseline,
            byte[] target, byte[] layout, long photoId, String deviceIdentity) throws IOException {
        if (leased) throw new IOException("transfer_journal_in_use");
        AtomicFile state = stateFile(context);
        JSONObject old = read(state);
        if (old != null && !"complete".equals(old.optString("status"))) {
            throw new IOException("pending_transfer_requires_recovery");
        }
        String attempt = UUID.randomUUID().toString();
        File log = new File(context.getNoBackupFilesDir(), "neo-transfer-" + attempt + ".jsonl");
        JSONObject record = new JSONObject();
        DiagnosticReport.put(record, "schema_version", 1);
        DiagnosticReport.put(record, "status", "pending");
        DiagnosticReport.put(record, "attempt_id", attempt);
        DiagnosticReport.put(record, "device_identity_sha256", deviceIdentity);
        DiagnosticReport.put(record, "target_photo_id", photoId);
        DiagnosticReport.put(record, "target_sha256", NeoPhotoTransfer.digest(target));
        DiagnosticReport.put(record, "target_base64", Base64.encodeToString(target, Base64.NO_WRAP));
        DiagnosticReport.put(record, "target_layout_hex", DialReadback.hex(layout));
        DiagnosticReport.put(record, "backup_available", false);
        DiagnosticReport.put(record, "manual_recovery", "my_health");
        DiagnosticReport.put(record, "replaces_entire_photo_album", true);
        DiagnosticReport.put(record, "prewrite_observation", baseline);
        DiagnosticReport.put(record, "log_file", log.getName());
        NeoTransferJournal journal = new NeoTransferJournal(state, log, record);
        journal.saveState();
        journal.append("armed", new JSONObject());
        leased = true;
        return journal;
    }

    static boolean hasPending(Context context) throws IOException {
        JSONObject value = read(stateFile(context));
        return value != null && !"complete".equals(value.optString("status"));
    }

    static File latestLog(Context context) throws IOException {
        JSONObject value = read(stateFile(context));
        if (value == null) return null;
        String name = value.optString("log_file");
        if (!name.matches("neo-transfer-[0-9a-f-]{36}[.]jsonl")) throw new IOException("invalid_transfer_log");
        File file = new File(context.getNoBackupFilesDir(), name);
        return file.isFile() ? file : null;
    }

    static JSONObject latestSummary(Context context) throws IOException {
        JSONObject saved = read(stateFile(context));
        if (saved == null) return new JSONObject();
        JSONObject summary = new JSONObject();
        for (String key : new String[]{"schema_version", "status", "attempt_id", "device_identity_sha256",
                "target_photo_id", "target_sha256", "backup_sha256", "backup_evidence_sha256",
                "backup_available", "manual_recovery", "replaces_entire_photo_album",
                "prewrite_observation", "log_file", "postread"}) {
            if (saved.has(key)) DiagnosticReport.put(summary, key, saved.opt(key));
        }
        return summary;
    }

    private static AtomicFile stateFile(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "neo-photo-transfer.json"));
    }

    private static JSONObject read(AtomicFile file) throws IOException {
        try {
            byte[] bytes = file.readFully();
            if (bytes.length > 4 * 1024 * 1024) throw new IOException("transfer_journal_size_limit");
            return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (FileNotFoundException e) {
            if (file.getBaseFile().exists()) throw e;
            return null;
        } catch (org.json.JSONException e) {
            throw new IOException("transfer_journal_corrupt", e);
        }
    }

    private NeoTransferJournal(AtomicFile state, File log, JSONObject record) {
        this.state = state;
        this.log = log;
        this.record = record;
    }

    void append(String operation, JSONObject detail) throws IOException {
        if (!open) throw new IOException("transfer_journal_closed");
        JSONObject event = new JSONObject();
        DiagnosticReport.put(event, "sequence", eventCount + 1);
        DiagnosticReport.put(event, "elapsed_ms", SystemClock.elapsedRealtime() - started);
        DiagnosticReport.put(event, "operation", operation);
        DiagnosticReport.put(event, "detail", detail);
        String line = event.toString();
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_LOG_BYTES - logBytes) throw new IOException("transfer_log_limit");
        try (FileOutputStream output = new FileOutputStream(log, true)) {
            output.write(bytes);
            output.getFD().sync();
        }
        logBytes += bytes.length;
        eventCount++;
        if (firstEvents.size() < WINDOW) {
            firstEvents.addLast(line);
        } else {
            if (lastEvents.size() == WINDOW) lastEvents.removeFirst();
            lastEvents.addLast(line);
        }
    }

    JSONObject summary() {
        JSONObject summary = new JSONObject();
        DiagnosticReport.put(summary, "status", record.optString("status"));
        DiagnosticReport.put(summary, "attempt_id", record.optString("attempt_id"));
        DiagnosticReport.put(summary, "target_sha256", record.optString("target_sha256"));
        DiagnosticReport.put(summary, "backup_available", record.optBoolean("backup_available", false));
        DiagnosticReport.put(summary, "manual_recovery", record.optString("manual_recovery", "my_health"));
        DiagnosticReport.put(summary, "log_file", log.getName());
        DiagnosticReport.put(summary, "log_events", eventCount);
        DiagnosticReport.put(summary, "log_bytes", logBytes);
        JSONArray events = new JSONArray();
        for (ArrayDeque<String> window : java.util.Arrays.asList(firstEvents, lastEvents)) {
            for (String line : window) {
                try {
                    events.put(new JSONObject(line));
                } catch (org.json.JSONException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        DiagnosticReport.put(summary, "events", events);
        DiagnosticReport.put(summary, "omitted_events", eventCount - events.length());
        return summary;
    }

    void complete(JSONObject postread) throws IOException {
        append("postread_verified", postread);
        DiagnosticReport.put(record, "status", "complete");
        DiagnosticReport.put(record, "postread", postread);
        saveState();
    }

    private void saveState() throws IOException {
        byte[] bytes = record.toString().getBytes(StandardCharsets.UTF_8);
        FileOutputStream output = state.startWrite();
        try {
            output.write(bytes);
            output.getFD().sync();
            state.finishWrite(output);
        } catch (IOException | RuntimeException e) {
            state.failWrite(output);
            throw e;
        }
    }

    @Override public synchronized void close() {
        if (!open) return;
        open = false;
        synchronized (NeoTransferJournal.class) { leased = false; }
    }
}
