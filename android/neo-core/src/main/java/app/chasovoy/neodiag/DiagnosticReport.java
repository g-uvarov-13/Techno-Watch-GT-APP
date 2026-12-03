package app.chasovoy.neodiag;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class DiagnosticReport {
    private static final int SCHEMA_VERSION = 2;
    private static final int MAX_TRACES = 256;
    static final String CHECKPOINT_FAILED = "checkpoint_persist_failed";
    private static final String FILE_NAME = "last-neo-report.json";
    private static final String PREVIOUS_FILE_NAME = "previous-neo-report.json";
    private static final Pattern ADDRESS = Pattern.compile("(?i)(?<![0-9a-f])[0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}(?![0-9a-f])");
    private static final String[] SCENARIOS = {
            "connection", "gatt_profile", "device_information", "battery", "current_dial_slot",
            "activity_snapshot", "photo_capacity", "photo_api", "photo_geometry", "theme_preparation", "watchface_layout",
            "photo_dial_details", "dial_inventory", "current_dial_inventory", "dial_trial",
            "dial_transfer", "dial_crc", "dial_install",
            "dial_restore", "steps_history", "sleep", "heart_rate", "spo2", "stress", "workouts", "time", "time_format",
            "weather", "weather_unit", "wrist_raise", "background_heart_rate", "notifications", "calls", "read_alarms"
    };

    enum Field {
        MODEL("model", 0x180A, 0x2A24, R.string.read_model),
        MANUFACTURER("manufacturer", 0x180A, 0x2A29, R.string.read_manufacturer),
        FIRMWARE("firmware", 0x180A, 0x2A26, R.string.read_firmware),
        HARDWARE("hardware", 0x180A, 0x2A27, R.string.read_hardware),
        SOFTWARE("software", 0x180A, 0x2A28, R.string.read_software),
        BATTERY("battery_percent", 0x180F, 0x2A19, R.string.read_battery);

        final String key;
        final UUID service;
        final UUID characteristic;
        final int label;

        Field(String key, int service, int characteristic, int label) {
            this.key = key;
            this.service = standardUuid(service);
            this.characteristic = standardUuid(characteristic);
            this.label = label;
        }

        private static UUID standardUuid(int shortId) {
            return new UUID(((long) shortId << 32) | 0x1000L, 0x800000805f9b34fbL);
        }
    }

    private final JSONObject json;
    private final long startElapsed;
    private BooleanSupplier checkpoint;
    private boolean checkpointFailed;

    DiagnosticReport() {
        json = new JSONObject();
        startElapsed = SystemClock.elapsedRealtime();
        set("schema_version", SCHEMA_VERSION);
        set("run_mode", "diagnostic_reads");
        set("status", "running");
        set("run_id", UUID.randomUUID().toString());
        JSONObject app = new JSONObject();
        put(app, "id", NeoHostInfo.STANDALONE);
        put(app, "version", "0.3.1");
        put(app, "version_code", 5);
        set("app", app);
        set("android_sdk", Build.VERSION.SDK_INT);
        set("started_at", clock());
        set("stages", new JSONArray());
        set("scenarios", new JSONObject());
        for (String key : SCENARIOS) {
            recordScenario(key, "not_run", "awaiting_prerequisites", null);
        }
        event("new", "running", null, null);
        set("scan_match_count", 0);
        set("model_confidence", "insufficient_evidence");
        set("topology", new JSONArray());
        set("topology_status", "not_discovered");
        JSONObject reads = new JSONObject();
        set("reads", reads);
        for (Field field : Field.values()) {
            JSONObject reading = new JSONObject();
            put(reading, "service_uuid", field.service.toString());
            put(reading, "characteristic_uuid", field.characteristic.toString());
            put(reading, "status", "not_attempted");
            put(reads, field.key, reading);
        }
    }

    DiagnosticReport(Context context) {
        this();
        set("app", NeoHostInfo.app(context));
    }

    private DiagnosticReport(JSONObject json) {
        this.json = json;
        startElapsed = SystemClock.elapsedRealtime();
    }

    private static AtomicFile file(Context context, String name) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), name));
    }

    static DiagnosticReport load(Context context) throws IOException {
        return loadForHost(context, FILE_NAME);
    }

    static DiagnosticReport loadPrevious(Context context) throws IOException {
        return loadForHost(context, PREVIOUS_FILE_NAME);
    }

    private static DiagnosticReport loadForHost(Context context, String name) throws IOException {
        DiagnosticReport report = load(file(context, name));
        if (report != null && !context.getPackageName().equals(
                report.data().optJSONObject("app").optString("id"))) {
            throw new IOException("Diagnostic report belongs to another host");
        }
        return report;
    }

    private static DiagnosticReport load(AtomicFile file) throws IOException {
        try {
            return decode(file.readFully());
        } catch (FileNotFoundException e) {
            if (file.getBaseFile().exists()) {
                throw e;
            }
            return null;
        }
    }

    static DiagnosticReport decode(byte[] encoded) throws IOException {
        try {
            JSONObject data = new JSONObject(new String(encoded, StandardCharsets.UTF_8));
            int version = data.getInt("schema_version");
            if ((version != 1 && version != SCHEMA_VERSION)
                    || !NeoHostInfo.known(data.getJSONObject("app").getString("id"))) {
                throw new IOException("Unsupported diagnostic report schema");
            }
            data.getString("status");
            data.getJSONArray("stages");
            data.getJSONArray("topology");
            JSONObject reads = data.getJSONObject("reads");
            for (Field field : Field.values()) {
                reads.getJSONObject(field.key).getString("status");
            }
            DiagnosticReport report = new DiagnosticReport(data);
            if (version == 1) {
                data.remove("official_client");
                data.remove("hci_capture");
                report.set("schema_version", SCHEMA_VERSION);
                report.set("run_id", UUID.randomUUID().toString());
                report.set("scenarios", new JSONObject());
                report.settleScenarios(data.optString("status"), data.optString("terminal_phase"));
                report.updateMissingEvidence();
            } else {
                data.getJSONObject("scenarios");
            }
            return report;
        } catch (JSONException e) {
            throw new IOException("Invalid diagnostic report", e);
        }
    }

    void save(Context context) throws IOException {
        save(file(context, FILE_NAME));
    }

    void saveAsPrevious(Context context) throws IOException {
        if (!"running".equals(json.optString("status"))) {
            save(file(context, PREVIOUS_FILE_NAME));
        }
    }

    private void save(AtomicFile file) throws IOException {
        byte[] encoded = toBytes();
        FileOutputStream output = file.startWrite();
        try {
            output.write(encoded);
            // AtomicFile.finishWrite() logs sync errors without propagating them.
            output.getFD().sync();
            file.finishWrite(output);
        } catch (IOException | RuntimeException e) {
            file.failWrite(output);
            throw e;
        }
        // AtomicFile may only log a failed rename. A stale checkpoint cannot authorize further BLE work.
        if (!Arrays.equals(file.readFully(), encoded)) {
            throw new IOException("Diagnostic report checkpoint did not commit");
        }
    }

    byte[] toBytes() {
        try {
            return (json.toString(2) + "\n").getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IllegalStateException("Invalid diagnostic report data", e);
        }
    }

    JSONObject data() {
        return json;
    }

    void set(String key, Object value) {
        if (Objects.equals(json.opt(key), value)) {
            return;
        }
        put(json, key, value);
        updateScenariosFromPayload();
        if ("theme_preparation".equals(key) && !json.has("photo_transfer")) {
            recordFilePreflight();
        }
        if ("theme_preparation".equals(key) || "photo_transfer".equals(key) || "photo_install".equals(key)) {
            updateMissingEvidence();
        }
        changed();
    }

    private void recordFilePreflight() {
        JSONObject theme = json.optJSONObject("theme_preparation");
        JSONObject file = theme == null ? null : theme.optJSONObject("watch_file");
        JSONObject trial = new JSONObject();
        put(trial, "status", "skipped");
        put(trial, "target", "jieli_photo_album");
        put(trial, "file_bytes_sent", 0);
        put(trial, "watch_crc_received", false);
        put(trial, "album_backup_available", false);
        String reason = "file_not_prepared";
        if (file != null) {
            reason = NeoHostInfo.STANDALONE.equals(json.optJSONObject("app").optString("id"))
                    ? "live_preflight_and_owner_confirmation_required" : "photo_album_bytes_unavailable_for_restore";
            put(trial, "file_size_bytes", file.optInt("size_bytes"));
            put(trial, "file_sha256", file.optString("sha256"));
            put(trial, "local_transfer_crc16", file.opt("crc16"));
            JSONObject capacity = json.optJSONObject("photo_capacity");
            if (capacity != null && "ok".equals(capacity.optString("status"))) {
                put(trial, "reported_free_bytes", capacity.optLong("free_bytes"));
            }
            JSONObject photos = json.optJSONObject("photo_dial_details");
            JSONArray ids = photos == null ? null : photos.optJSONArray("photo_ids");
            if (ids != null && "ok".equals(photos.optString("status"))) {
                long photoId = file.optLong("photo_id", -1);
                boolean listed = false;
                for (int index = 0; index < ids.length(); index++) {
                    if (ids.optLong(index, -2) == photoId) {
                        listed = true;
                        break;
                    }
                }
                put(trial, "photo_id_already_listed", listed);
            }
        }
        put(trial, "reason", reason);
        put(json, "photo_file_trial", trial);
        recordScenario("dial_transfer", "skipped", reason, "theme_preparation");
    }

    JSONObject read(Field field) {
        return json.optJSONObject("reads").optJSONObject(field.key);
    }

    JSONArray topology() {
        return json.optJSONArray("topology");
    }

    void phase(String name) {
        String previous = lastPhase();
        if ("discover".equals(name)) {
            recordScenario("connection", "verified", "gatt_connected", previous);
        }
        if ("current_dial".equals(name)) {
            settleStandardReads(null, name);
        }
        String scenario = phaseScenario(name);
        if (scenario != null && pending(scenario)) {
            recordScenario(scenario, "running", "in_progress", previous);
        }
        event(name, "running", null, null);
        changed();
    }

    void scenario(String key, String status, String reason, String previousStep) {
        recordScenario(key, status, reason, previousStep);
        changed();
    }

    void trace(String phase, String status, String reason) {
        String key = phaseScenario(phase);
        if (key != null && "running".equals(status) && pending(key)) {
            recordScenario(key, "running", reason, lastPhase());
        }
        event(phase, status, reason, null);
        changed();
    }

    void setCheckpoint(BooleanSupplier checkpoint) {
        this.checkpoint = checkpoint;
    }

    private void changed() {
        if (checkpoint != null) {
            persistCheckpoint();
        }
    }

    boolean checkpointFailed() {
        return checkpointFailed;
    }

    boolean persistCheckpoint() {
        if (checkpointFailed) {
            return false;
        }
        try {
            if (checkpoint != null && checkpoint.getAsBoolean()) {
                return true;
            }
        } catch (RuntimeException ignored) {
            // A local I/O failure is terminal for Bluetooth but the in-memory report remains available.
        }
        checkpointFailed = true;
        String phase = lastPhase();
        put(json, "checkpoint_failure_phase", phase);
        put(json, "checkpoint_failure_reason", CHECKPOINT_FAILED);
        event(phase, "failure", CHECKPOINT_FAILED, null);
        return false;
    }

    void finish(String status, String lastPhase, Integer androidStatus) {
        finish(status, lastPhase, androidStatus, status);
    }

    private void finish(String status, String phase, Integer androidStatus, String reason) {
        if (checkpointFailed) {
            status = CHECKPOINT_FAILED;
            reason = CHECKPOINT_FAILED;
            phase = json.optString("checkpoint_failure_phase", phase);
        }
        finishInMemory(status, phase, androidStatus, reason);
        if (checkpoint != null && !persistCheckpoint() && !CHECKPOINT_FAILED.equals(status)) {
            finishInMemory(CHECKPOINT_FAILED, phase, androidStatus, CHECKPOINT_FAILED);
        }
    }

    private void finishInMemory(String status, String phase, Integer androidStatus, String reason) {
        put(json, "completed_at", clock());
        put(json, "terminal_phase", phase);
        put(json, "status", status);
        if (androidStatus != null) {
            put(json, "android_status", androidStatus);
        }
        settleScenarios(reason, phase);
        event(phase, status, reason, androidStatus);
        updateMissingEvidence();
    }

    boolean recoverInterruptedRun() {
        if (!"running".equals(json.optString("status"))) {
            return false;
        }
        String previous = lastPhase();
        for (Field field : Field.values()) {
            JSONObject row = read(field);
            if ("pending".equals(row.optString("status"))) {
                put(row, "status", "interrupted");
                put(row, "interruption", "process_interrupted");
            }
        }
        finish("interrupted", previous, null, "process_interrupted");
        return true;
    }

    private String lastPhase() {
        JSONArray stages = json.optJSONArray("stages");
        JSONObject last = stages.optJSONObject(stages.length() - 1);
        return last == null ? "new" : last.optString("phase", "new");
    }

    private void event(String phase, String status, String reason, Integer androidStatus) {
        JSONObject event = new JSONObject();
        String previous = lastPhase();
        put(event, "phase", phase);
        put(event, "utc", clock());
        if (!"process_interrupted".equals(reason)) {
            put(event, "elapsed_ms", SystemClock.elapsedRealtime() - startElapsed);
        }
        put(event, "status", status);
        put(event, "reason", reason);
        if (!phase.equals(previous)) {
            put(event, "previous_step", previous);
        }
        put(event, "android_status", androidStatus);
        JSONArray stages = json.optJSONArray("stages");
        if (stages.length() >= MAX_TRACES) {
            stages.remove(MAX_TRACES - 1);
            put(json, "trace_limit_reached", true);
        }
        stages.put(event);
    }

    private void recordScenario(String key, String status, String reason, String previousStep) {
        JSONObject entry = new JSONObject();
        put(entry, "status", status);
        put(entry, "reason", reason);
        put(entry, "previous_step", previousStep);
        put(json.optJSONObject("scenarios"), key, entry);
    }

    private boolean pending(String key) {
        JSONObject entry = json.optJSONObject("scenarios").optJSONObject(key);
        return entry == null || "not_run".equals(entry.optString("status"));
    }

    private static String phaseScenario(String phase) {
        return switch (phase) {
            case "connect" -> "connection";
            case "discover" -> "gatt_profile";
            case "read_battery_percent" -> "battery";
            case "current_dial_slot", "activity_snapshot", "time_format", "wrist_raise", "weather_unit", "background_heart_rate",
                    "photo_capacity", "photo_api", "photo_geometry", "watchface_layout", "photo_dial_details",
                    "dial_inventory", "current_dial_inventory", "dial_trial" -> phase;
            case "oxygen_history" -> "spo2";
            case "stress_history" -> "stress";
            default -> phase.startsWith("read_") && !phase.endsWith("_ok") ? "device_information" : null;
        };
    }

    private void updateScenariosFromPayload() {
        if (json.optJSONObject("scenarios") == null) {
            return;
        }
        if ("complete".equals(json.optString("topology_status"))) {
            recordScenario("gatt_profile", "verified", "services_discovered", "connection");
        }
        reflectOutcome("activity_snapshot", "activity_snapshot", "gatt_profile");
        reflectOutcome("current_dial_slot", "current_dial_slot", "activity_snapshot");
        reflectOutcome("time_format", "time_format", "photo_dial_details");
        reflectOutcome("wrist_raise", "wrist_raise", "time_format");
        reflectOutcome("weather_unit", "weather_unit", "wrist_raise");
        reflectOutcome("background_heart_rate", "background_heart_rate", "weather_unit");
        reflectOutcome("oxygen_history", "spo2", "background_heart_rate");
        reflectOutcome("photo_capacity", "photo_capacity", "current_dial_slot");
        reflectOutcome("photo_api", "photo_api", "photo_capacity");
        reflectOutcome("photo_geometry", "photo_geometry", "photo_api");
        reflectOutcome("theme_preparation", "theme_preparation", "photo_geometry");
        reflectOutcome("watchface_layout", "watchface_layout", "photo_geometry");
        reflectOutcome("photo_dial_details", "photo_dial_details", "watchface_layout");
        reflectOutcome("dial_inventory", "dial_inventory", "photo_dial_details");
        reflectOutcome("current_dial_inventory", "current_dial_inventory", "dial_inventory");
        reflectOutcome("dial_trial", "dial_trial", "current_dial_inventory");
        reflectOutcome("read_alarms", "read_alarms", "gatt_profile");
        reflectOutcome("stress_history", "stress", "spo2");
        reflectPhotoTransfer();
    }

    private void reflectPhotoTransfer() {
        JSONObject transfer = json.optJSONObject("photo_transfer");
        if (transfer == null) return;
        String status = transfer.optString("status");
        String reason = transfer.optString("reason", "transfer_incomplete");
        boolean committed = "committed".equals(status);
        if (committed || "error".equals(status) || "skipped".equals(status)) {
            recordScenario("dial_transfer", committed ? "verified" : "error".equals(status) ? "failure" : "skipped",
                    committed ? "file_commit_callback_ok" : reason, "photo_dial_details");
        }
        int watchCrc = transfer.optInt("watch_transfer_crc16", -1);
        if (watchCrc >= 0) {
            boolean match = transfer.optBoolean("watch_crc_verified");
            recordScenario("dial_crc", match ? "verified" : "failure",
                    match ? "watch_file_crc_matched" : "watch_file_crc_mismatch", "dial_transfer");
        }
        JSONObject install = json.optJSONObject("photo_install");
        if (install != null && "verified".equals(install.optString("status"))) {
            recordScenario("dial_install", "verified", "photo_id_layout_slot_readback", "dial_crc");
        } else if (install != null && "error".equals(install.optString("status"))) {
            recordScenario("dial_install", "failure", install.optString("reason", "install_incomplete"), "dial_crc");
        }
    }

    private void reflectOutcome(String payload, String key, String previous) {
        JSONObject result = json.optJSONObject(payload);
        if (result == null) {
            return;
        }
        String status = switch (result.optString("status")) {
            case "ok", "verified", "prepared" -> "spo2".equals(key) && result.optInt("count", -1) == 0 ? "empty" : "verified";
            case "empty" -> "empty";
            case "skipped" -> "skipped";
            case "error", "failure", "partial" -> "failure";
            default -> null;
        };
        if (status != null) {
            recordScenario(key, status, result.optString("reason", result.optString("status")), previous);
        }
    }

    private void settleStandardReads(String reason, String phase) {
        boolean anyRead = false;
        boolean unreadAvailable = false;
        for (Field field : Field.values()) {
            if (field != Field.BATTERY) {
                JSONObject row = read(field);
                String status = row.optString("status");
                if ("ok".equals(status)) {
                    anyRead = true;
                } else if (row.has("service_instance_id") && row.has("characteristic_instance_id")
                        && !"not_readable".equals(status)) {
                    unreadAvailable = true;
                }
            }
        }
        boolean stoppedInDeviceInformation = !"completed".equals(reason) && "device_information".equals(phaseScenario(phase));
        if (reason != null && (unreadAvailable || stoppedInDeviceInformation)) {
            String failureReason = "completed".equals(reason) ? "standard_fields_incomplete" : reason;
            recordScenario("device_information", "failure", failureReason, "gatt_profile");
            JSONObject row = json.optJSONObject("scenarios").optJSONObject("device_information");
            put(row, "partial_values", anyRead);
            put(row, "stopped_at", phase);
        } else if (anyRead && !unreadAvailable) {
            recordScenario("device_information", "verified", "standard_fields_read", "gatt_profile");
        } else if (json.optBoolean("base_profile_completed") || "completed".equals(reason)
                || "read_battery_percent".equals(phase)) {
            recordScenario("device_information", "skipped", "standard_fields_unavailable", "gatt_profile");
        }
        String battery = read(Field.BATTERY).optString("status");
        if ("ok".equals(battery)) {
            recordScenario("battery", "verified", "standard_battery_read", "gatt_profile");
        } else if ("missing".equals(battery) || "not_readable".equals(battery) || "ambiguous".equals(battery)) {
            recordScenario("battery", "skipped", battery, "gatt_profile");
        }
    }

    private void settleScenarios(String reason, String phase) {
        updateScenariosFromPayload();
        settleStandardReads(reason, phase);
        JSONObject scenarios = json.optJSONObject("scenarios");
        for (String key : SCENARIOS) {
            JSONObject entry = scenarios.optJSONObject(key);
            if (entry != null && "running".equals(entry.optString("status"))) {
                put(entry, "status", "failure");
                put(entry, "reason", reason);
                put(entry, "stopped_at", phase);
            } else if (pending(key)) {
                switch (key) {
                    case "dial_transfer" -> recordScenario(key, "skipped", "not_attempted_in_this_run", "photo_dial_details");
                    case "dial_crc" -> recordScenario(key, "skipped", "no_file_crc_received_from_watch", "dial_transfer");
                    case "dial_install", "dial_restore" -> recordScenario(key, "skipped", "not_attempted_in_this_run", "dial_transfer");
                    default -> recordScenario(key, "skipped", "not_verified_for_this_run", phase);
                }
            }
        }
    }

    private void updateMissingEvidence() {
        JSONArray missing = new JSONArray();
        if (json.optJSONObject("device") == null) {
            missing.put("selected_device");
        }
        if (!"confirmed_wn01".equals(json.optString("model_confidence"))) {
            missing.put("confirmed_wn01_model");
        }
        if (!"complete".equals(json.optString("topology_status"))) {
            missing.put("complete_gatt_topology");
        }
        for (Field field : Field.values()) {
            if (!"ok".equals(read(field).optString("status"))) {
                missing.put(field.key);
            }
        }
        JSONObject scenarios = json.optJSONObject("scenarios");
        for (String key : SCENARIOS) {
            JSONObject row = scenarios.optJSONObject(key);
            if (row != null && !"verified".equals(row.optString("status")) && !"empty".equals(row.optString("status"))) {
                missing.put(key);
            }
        }
        put(json, "missing_evidence", missing);
    }

    static String redactAddresses(String text) {
        return ADDRESS.matcher(text).replaceAll("[address removed]");
    }

    private static String clock() {
        return Instant.now().toString();
    }

    static void put(JSONObject object, String key, Object value) {
        try {
            object.put(key, value);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid diagnostic field " + key, e);
        }
    }
}
