package app.chasovoy.neodiag;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.UUID;
import java.util.LinkedHashSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Append-only, fsynced evidence. Each explicit attempt keeps its own pending record. */
public final class NeoOrdinaryDialJournal {
    static final int LIMIT = 8 * 1024 * 1024;
    private static final int LOG_LIMIT = (LIMIT - 65536) / 2;
    public final String attemptId;
    private final File directory;
    private final File log;
    private final JSONObject state = new JSONObject();
    private final long started = SystemClock.elapsedRealtime();
    private long bytes;
    private int sequence;

    public NeoOrdinaryDialJournal(Context context, NeoOrdinaryDialPackage variant) throws IOException {
        String id = UUID.randomUUID().toString(); attemptId = id;
        File root = new File(context.getNoBackupFilesDir(), "neo-ordinary-dials");
        directory = new File(root, id);
        if (!directory.mkdirs()) throw new IOException("journal_directory_failed");
        log = new File(directory, "events.jsonl");
        put(state, "schema_version", 1); put(state, "attempt_id", id);
        put(state, "started_at", Instant.now().toString()); put(state, "status", "prepared");
        put(state, "variant", variant.id); put(state, "palette_id", variant.paletteId); put(state, "sha256", variant.sha256);
        if(variant.localProject){
            put(state,"source","verified_local_compilation");
            put(state,"project_revision",variant.paletteId);
        }else{
            put(state,"bin_asset",variant.binAsset);
            put(state,"source","verified_bundled_asset");
        }
        put(state, "host_lifecycle", NeoHostInfo.MAIN.equals(context.getPackageName()) ? "service_owned_background_allowed" : "standalone_foreground_only");
        put(state, "size_bytes", variant.sizeBytes);
        put(state, "target_id", 100); put(state, "target_slot", 6);
        put(state, "backup_available", false); put(state, "guaranteed_restore", false);
        put(state, "original_source", "downloaded_ID100_replacement_not_watch_backup");
        put(state, "catalog_query_device_api", 53); put(state, "catalog_query_device_feature", 3);
        put(state, "catalog_file_api", 35); put(state, "catalog_file_feature", 1);
        put(state, "catalog_id", 29542); put(state, "catalog_confirmed_original_sha256", NeoOrdinaryDialPackage.ORIGINAL_SHA256);
        JSONArray commands = new JSONArray();
        for (String command : new String[]{"FEEA2006BA02", "FEEA2006BA01", "FEEA2006B410", "FEEA200529", DialReadback.hex(NeoOrdinaryDialTransfer.announce(variant.sizeBytes)), "FEEA20097400000000", "FEEA200AB41164000000", "FEEA20061906"}) commands.put(command);
        put(state, "allowed_control_frames", commands);
        save();
        event("created", NeoHostInfo.app(context));
        atomic(new File(root, "latest"), id.getBytes(StandardCharsets.US_ASCII));
        if (NeoOrdinaryDialPackage.ORIGINAL_SHA256.equals(variant.sha256)) atomic(new File(root, "original"), id.getBytes(StandardCharsets.US_ASCII));
    }

    public void event(String operation, JSONObject detail) throws IOException {
        JSONObject row = new JSONObject();
        put(row, "sequence", sequence + 1); put(row, "elapsed_ms", SystemClock.elapsedRealtime() - started);
        put(row, "operation", operation); put(row, "detail", detail);
        byte[] line = (row + "\n").getBytes(StandardCharsets.UTF_8);
        int reserve = "COMPLETE".equals(operation) || "terminal_failure".equals(operation) ? 0 : 4096;
        if (line.length > LOG_LIMIT - bytes - reserve) throw new IOException("journal_limit");
        try (FileOutputStream out = new FileOutputStream(log, true)) {
            out.write(line); out.getFD().sync();
        }
        bytes += line.length; sequence++;
    }

    void arm(JSONObject profile, int crc) throws IOException {
        put(state, "status", "pending"); put(state, "mutation_armed", true);
        put(state, "profile", profile); put(state, "crc16", crc); save();
        event("JOURNAL_ARMED", profile);
    }

    void profile(JSONObject value) throws IOException {
        put(state, "profile", value);
        for (String key : new String[]{"api_reply", "device_api", "device_feature", "source_slot", "source_current_id", "capacity_baseline_reply"})
            if (value.has(key)) put(state, key, value.opt(key));
        save();
    }

    public void finish(boolean success, String reason) throws IOException {
        // Failure after arming deliberately remains pending; a new click creates a new UUID.
        put(state, "status", success ? "complete" : state.optBoolean("mutation_armed") ? "pending" : "failed");
        put(state, "terminal_reason", reason); put(state, "ended_at", Instant.now().toString()); save();
        event(success ? "COMPLETE" : "terminal_failure", detail("reason", reason));
    }

    private void save() throws IOException { atomic(new File(directory, "state.json"), state.toString().getBytes(StandardCharsets.UTF_8)); }

    public static boolean hasLatest(Context context) {
        return new File(context.getNoBackupFilesDir(), "neo-ordinary-dials/latest").isFile();
    }

    public static File exportLatest(Context context) throws IOException {
        File root = new File(context.getNoBackupFilesDir(), "neo-ordinary-dials");
        String id = pointer(new File(root, "latest"));
        LinkedHashSet<String> attempts = new LinkedHashSet<>(); attempts.add(id);
        File original = new File(root, "original"); if (original.isFile()) attempts.add(pointer(original));
        JSONArray included = new JSONArray();
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        long total = 0;
        try (ZipOutputStream zip = new ZipOutputStream(packed)) {
            for (String attemptId : attempts) {
                File attempt = new File(root, attemptId);
                for (String name : new String[]{"state.json", "events.jsonl"}) {
                    byte[] content = bounded(new File(attempt, name), LIMIT);
                    total += content.length; if (total > LIMIT - 4096) throw new IOException("archive_limit");
                    entry(zip, "attempts/" + attemptId + "/" + name, content);
                }
                included.put(attemptId);
            }
            JSONObject note = detail("recovery", "No automatic retry or recovery. Pending means the watch state is uncertain after failure or process death.");
            put(note, "latest_attempt", id); put(note, "included_attempts", included);
            entry(zip, "readme.json", note.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (packed.size() > LIMIT) throw new IOException("archive_limit");
        File reports = NeoHostInfo.MAIN.equals(context.getPackageName())
                ? new File(context.getFilesDir(), "reports") : new File(context.getCacheDir(), "neo-reports");
        if (!reports.isDirectory() && !reports.mkdirs()) throw new IOException("archive_directory_failed");
        File result = new File(reports, "neo-two-dials-" + id + ".zip");
        atomic(result, packed.toByteArray());
        return result;
    }

    private static String pointer(File source) throws IOException {
        String id = new String(bounded(source, 100), StandardCharsets.US_ASCII);
        if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw new IOException("journal_pointer_invalid");
        return id;
    }

    static byte[] asset(Context context, String path, int maximum) throws IOException {
        try (InputStream in = context.getAssets().open(path)) { return read(in, maximum); }
    }
    private static byte[] bounded(File file, int maximum) throws IOException {
        if (file.length() > maximum) throw new IOException("journal_file_limit");
        try (InputStream in = Files.newInputStream(file.toPath())) { return read(in, maximum); }
    }
    private static byte[] read(InputStream in, int maximum) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buffer = new byte[4096]; int n;
        while ((n = in.read(buffer)) != -1) {
            if (n > maximum - out.size()) throw new IOException("file_limit"); out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }
    private static void entry(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        ZipEntry entry = new ZipEntry(name); entry.setTime(0); zip.putNextEntry(entry); zip.write(bytes); zip.closeEntry();
    }
    private static void atomic(File target, byte[] content) throws IOException {
        AtomicFile file = new AtomicFile(target); FileOutputStream out = file.startWrite();
        try { out.write(content); out.getFD().sync(); file.finishWrite(out); }
        catch (IOException | RuntimeException e) { file.failWrite(out); throw e; }
    }
    static JSONObject detail(String key, Object value) { JSONObject result = new JSONObject(); put(result, key, value); return result; }
    static void put(JSONObject value, String key, Object item) { DiagnosticReport.put(value, key, item); }
}
