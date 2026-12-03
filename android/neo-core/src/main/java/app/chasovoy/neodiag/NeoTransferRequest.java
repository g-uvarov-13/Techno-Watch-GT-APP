package app.chasovoy.neodiag;

import android.content.Context;
import android.os.SystemClock;
import org.json.JSONObject;
import java.io.IOException;
import java.security.SecureRandom;

/** One-shot process-local instruction created only by the standalone transfer screen. */
final class NeoTransferRequest {
    static final String EXTRA = "app.chasovoy.neo.TRANSFER_REQUEST";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static NeoTransferRequest staged;
    private static long stagedToken;
    final byte[] target;
    final byte[] layout;
    final long photoId;
    final String sha256;
    final String fileName;
    final boolean includeControlBytes;
    private final long created = SystemClock.elapsedRealtime();

    private NeoTransferRequest(byte[] target,
            long photoId, String fileName, boolean includeControlBytes) {
        this.target = target.clone();
        this.photoId = photoId;
        this.fileName = fileName;
        this.includeControlBytes = includeControlBytes;
        this.sha256 = NeoPhotoTransfer.digest(target);
        this.layout = new byte[]{1, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
                1, (byte) 0x98, 0, 0x23, 0, 7, (byte) 0x8e, 0, 0x49, 0,
                4, (byte) 0xb5, 0, (byte) 0x96, 0, 0, (byte) 0xb3, 0, (byte) 0xbc, 0};
    }

    static synchronized long stage(Context context, byte[] target, long photoId, String fileName,
            boolean includeControlBytes) throws IOException {
        if (!NeoHostInfo.STANDALONE.equals(context.getPackageName())) throw new IOException("standalone_transfer_only");
        if (NeoTransferJournal.hasPending(context)) throw new IOException("pending_transfer_requires_recovery");
        if (target.length <= 0 || target.length > UbgPhotoFile.MAX_FILE_BYTES || photoId <= 0) throw new IOException("invalid_transfer_target");
        NeoTransferReceipt.validateUbg(target, photoId);
        staged = new NeoTransferRequest(target, photoId, fileName, includeControlBytes);
        stagedToken = RANDOM.nextLong();
        if (stagedToken == 0) stagedToken = 1;
        return stagedToken;
    }

    static synchronized NeoTransferRequest consume(Context context, long token) {
        if (!NeoHostInfo.STANDALONE.equals(context.getPackageName()) || token == 0 || token != stagedToken) return null;
        NeoTransferRequest result = staged;
        staged = null;
        stagedToken = 0;
        return result != null && SystemClock.elapsedRealtime() - result.created < 10 * 60_000 ? result : null;
    }

    JSONObject description() {
        JSONObject value = new JSONObject();
        DiagnosticReport.put(value, "target", "jieli_photo_album");
        DiagnosticReport.put(value, "slot", 1);
        DiagnosticReport.put(value, "file_name", fileName);
        DiagnosticReport.put(value, "file_bytes", target.length);
        DiagnosticReport.put(value, "file_sha256", sha256);
        DiagnosticReport.put(value, "photo_id", photoId);
        DiagnosticReport.put(value, "backup_available", false);
        DiagnosticReport.put(value, "replaces_entire_photo_album", true);
        DiagnosticReport.put(value, "manual_recovery", "my_health");
        DiagnosticReport.put(value, "consent_expires_seconds", 120);
        return value;
    }
}
