package app.chasovoy.neodiag;

import android.os.Handler;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/** The captured 6E/FEE6 single-photo route. Every failure is terminal and leaves the journal pending. */
final class NeoPhotoTransfer {
    interface Transport {
        int writeControl(byte[] frame);
        int writeData(byte[] bytes);
        boolean valid();
    }

    interface Listener {
        void committed(JSONObject evidence);
        void failed(String reason);
    }

    private enum State { NEW, HEADER, REQUEST, DATA, COMMIT, COMPLETE, FAILED }
    private final Handler handler;
    private final Transport transport;
    private final Listener listener;
    private final NeoTransferJournal journal;
    private final byte[] file;
    private final int crc;
    private final BitSet covered;
    private final Map<Integer, Integer> visits = new HashMap<>();
    private final ArrayDeque<byte[]> queued = new ArrayDeque<>();
    private final long started = SystemClock.elapsedRealtime();
    private final Runnable timeout = () -> fail("transfer_timeout");
    private State state = State.NEW;
    private int payloadBytes = 244;
    private boolean negotiated;
    private boolean blockSeen;
    private boolean zeroBlockSeen;
    private boolean pendingWrite;
    private boolean pendingData;
    private long writeStarted;
    private int blockOffset;
    private int blockEnd;
    private int pendingOffset;
    private byte[] pendingBytes;
    private int totalBytes;
    private int acceptedBytes;
    private int requests;
    private int watchCrc = -1;
    private JSONObject malformedNotification;
    private JSONObject firstNotification;
    private final boolean includeControlBytes;
    private State failureStage;

    NeoPhotoTransfer(Handler handler, Transport transport, Listener listener,
            NeoTransferJournal journal, byte[] file, boolean includeControlBytes) {
        this.handler = handler;
        this.transport = transport;
        this.listener = listener;
        this.journal = journal;
        this.file = file.clone();
        this.includeControlBytes = includeControlBytes;
        crc = UbgPhotoFile.transferCrc(file);
        covered = new BitSet(file.length);
    }

    void start() {
        if (state != State.NEW || file.length <= 0 || file.length > UbgPhotoFile.MAX_FILE_BYTES) {
            fail("invalid_transfer_start");
            return;
        }
        state = State.HEADER;
        send(false, control(file.length), 0);
    }

    boolean running() {
        return state != State.COMPLETE && state != State.FAILED;
    }

    void written(boolean data, int androidStatus, long receivedNanos) {
        if (!allowed()) return;
        if (!pendingWrite || data != pendingData || receivedNanos < writeStarted) {
            fail("unexpected_transfer_callback");
            return;
        }
        if (SystemClock.elapsedRealtimeNanos() - writeStarted >= 5_000_000_000L) {
            fail("transfer_callback_timeout");
            return;
        }
        JSONObject detail = new JSONObject();
        put(detail, "channel", data ? "fee6" : "fee2");
        put(detail, "android_status", androidStatus);
        put(detail, "offset", pendingOffset);
        put(detail, "bytes", pendingBytes.length);
        if (!record("write_callback", detail)) return;
        if (androidStatus != 0) {
            fail("transfer_android_write_error");
            return;
        }
        pendingWrite = false;
        handler.removeCallbacks(timeout);
        if (data) {
            covered.set(pendingOffset, pendingOffset + pendingBytes.length);
            blockOffset += pendingBytes.length;
            if (blockOffset < blockEnd) {
                handler.post(this::sendChunk);
                return;
            }
            state = State.REQUEST;
        } else if (state == State.HEADER) {
            state = State.REQUEST;
        } else if (state == State.COMMIT) {
            if (!queued.isEmpty()) { fail("unexpected_commit_notification"); return; }
            JSONObject evidence = evidence();
            if (!record("commit_callback_ok", evidence)) return;
            state = State.COMPLETE;
            handler.removeCallbacks(timeout);
            listener.committed(evidence);
            return;
        } else {
            fail("unexpected_control_callback");
            return;
        }
        handler.post(this::drain);
    }

    void notified(byte[] frame, int receivedBytes) {
        if (!allowed()) return;
        if (firstNotification == null) {
            firstNotification = notificationEvidence(frame);
            if (receivedBytes >= 0) put(firstNotification, "received_bytes", receivedBytes);
            put(firstNotification, "channel", "fee3");
            put(firstNotification, "state", state.name());
            put(firstNotification, "elapsed_ms", SystemClock.elapsedRealtime() - started);
            put(firstNotification, "awaiting_write_callback", pendingWrite);
            // Only the file-transfer families on FEE3. Other notifications can carry private data.
            if (includeControlBytes && frame != null && frame.length >= 5
                    && frame[0] == (byte) 0xfe && frame[1] == (byte) 0xea && frame[2] == 0x20
                    && (frame[4] == 0x6e || frame[4] == (byte) 0xba || frame[4] == (byte) 0xf3)) {
                put(firstNotification, "control_prefix_hex", DialReadback.hex(Arrays.copyOf(frame, Math.min(frame.length, 64))));
            }
            if (!record("first_transfer_notification", firstNotification)) return;
        }
        if (frame == null || frame.length < 5 || frame.length > 9) {
            malformedNotification = notificationEvidence(frame);
            if (receivedBytes >= 0) put(malformedNotification, "received_bytes", receivedBytes);
            fail("malformed_transfer_notification");
            return;
        }
        JSONObject detail = new JSONObject();
        put(detail, "frame_hex", DialReadback.hex(frame));
        if (!record("control_notification", detail)) return;
        if (pendingWrite) {
            if (queued.size() >= 1) { fail("transfer_notification_queue_limit"); return; }
            queued.addLast(frame.clone());
            return;
        }
        if (!queued.isEmpty()) {
            fail("out_of_order_transfer_notification");
            return;
        }
        receive(frame);
    }

    void stop(String reason) {
        fail(reason);
    }

    private void drain() {
        if (!allowed() || pendingWrite) return;
        while (!queued.isEmpty() && !pendingWrite && running()) receive(queued.removeFirst());
        if (running() && !pendingWrite) deadline(30_000);
    }

    private void receive(byte[] frame) {
        if (!allowed() || state != State.REQUEST) { fail("unexpected_transfer_notification"); return; }
        if (frame[0] != (byte) 0xfe || frame[1] != (byte) 0xea || frame[2] != 0x20
                || (frame[3] & 0xff) != frame.length) {
            fail("malformed_transfer_header");
            return;
        }
        if (frame.length == 8 && frame[4] == (byte) 0xba && frame[5] == 1) {
            int offered = (frame[6] & 0xff) | ((frame[7] & 0xff) << 8);
            if (offered < 1 || blockSeen || negotiated && offered != payloadBytes) {
                fail("transfer_payload_changed");
                return;
            }
            payloadBytes = offered;
            negotiated = true;
            deadline(30_000);
            return;
        }
        if (frame[4] != 0x6e) { fail("unexpected_transfer_control"); return; }
        if (frame.length == 9 && frame[5] == (byte) 0xff && frame[6] == (byte) 0xff) {
            watchCrc = ((frame[7] & 0xff) << 8) | (frame[8] & 0xff);
            if (covered.cardinality() != file.length || watchCrc != crc) {
                fail(covered.cardinality() != file.length ? "transfer_coverage_incomplete" : "transfer_crc_mismatch");
                return;
            }
            state = State.COMMIT;
            send(false, control(0), 0);
            return;
        }
        if (frame.length != 7) { fail("malformed_transfer_block"); return; }
        int index = ((frame[5] & 0xff) << 8) | (frame[6] & 0xff);
        if (index == 0xffff || ++requests > 8192) { fail("transfer_request_limit"); return; }
        int count = visits.getOrDefault(index, 0) + 1;
        visits.put(index, count);
        long offset = (long) index * payloadBytes;
        if (count > 2 || offset > file.length) { fail("transfer_block_bounds"); return; }
        blockSeen = true;
        if (offset == file.length) {
            if (zeroBlockSeen) { fail("duplicate_transfer_zero_block"); return; }
            zeroBlockSeen = true;
            deadline(30_000);
            return;
        }
        blockOffset = (int) offset;
        blockEnd = Math.min(file.length, blockOffset + payloadBytes);
        state = State.DATA;
        sendChunk();
    }

    private void sendChunk() {
        if (!allowed() || pendingWrite || state != State.DATA) return;
        int end = Math.min(blockEnd, blockOffset + 244);
        byte[] chunk = Arrays.copyOfRange(file, blockOffset, end);
        if (chunk.length == 0 || (long) totalBytes + chunk.length > 3L * file.length) {
            fail("transfer_byte_budget");
            return;
        }
        totalBytes += chunk.length;
        send(true, chunk, blockOffset);
    }

    private void send(boolean data, byte[] bytes, int offset) {
        if (!allowed() || pendingWrite) { fail("transfer_write_overlap"); return; }
        JSONObject detail = new JSONObject();
        put(detail, "channel", data ? "fee6" : "fee2");
        put(detail, "offset", offset);
        put(detail, "bytes", bytes.length);
        put(detail, "sha256", digest(bytes));
        if (!data) put(detail, "frame_hex", DialReadback.hex(bytes));
        if (!record("before_write", detail) || !allowed()) return;
        pendingWrite = true;
        pendingData = data;
        pendingBytes = bytes.clone();
        pendingOffset = offset;
        writeStarted = SystemClock.elapsedRealtimeNanos();
        int status;
        try {
            status = data ? transport.writeData(bytes) : transport.writeControl(bytes);
        } catch (RuntimeException e) {
            fail("transfer_write_exception");
            return;
        }
        JSONObject accepted = new JSONObject();
        put(accepted, "channel", data ? "fee6" : "fee2");
        put(accepted, "android_result", status);
        if (!record("write_request", accepted)) return;
        if (status != 0) { fail("transfer_write_rejected"); return; }
        if (data) acceptedBytes += bytes.length;
        deadline(5_000);
    }

    private boolean allowed() {
        if (!running()) return false;
        if (SystemClock.elapsedRealtime() - started >= 180_000) { fail("transfer_total_timeout"); return false; }
        if (!transport.valid()) { fail("transfer_transport_changed"); return false; }
        return true;
    }

    private void deadline(long millis) {
        handler.removeCallbacks(timeout);
        long remaining = 180_000 - (SystemClock.elapsedRealtime() - started);
        handler.postDelayed(timeout, Math.max(1, Math.min(millis, remaining)));
    }

    private boolean record(String operation, JSONObject value) {
        try {
            journal.append(operation, value);
            return true;
        } catch (IOException | RuntimeException e) {
            fail("transfer_journal_write_failed");
            return false;
        }
    }

    private void fail(String reason) {
        if (!running()) return;
        failureStage = state;
        state = State.FAILED;
        pendingWrite = false;
        queued.clear();
        handler.removeCallbacks(timeout);
        try { journal.append("terminal_failure", new JSONObject().put("reason", reason).put("evidence", evidence())); }
        catch (IOException | org.json.JSONException | RuntimeException ignored) { /* Pending state is already durable. */ }
        listener.failed(reason);
    }

    JSONObject evidence() {
        JSONObject value = new JSONObject();
        put(value, "transfer_stage", (failureStage == null ? state : failureStage).name());
        put(value, "elapsed_ms", SystemClock.elapsedRealtime() - started);
        if (firstNotification != null) put(value, "first_notification", firstNotification);
        put(value, "file_bytes", file.length);
        put(value, "file_sha256", digest(file));
        put(value, "bytes_attempted", totalBytes);
        put(value, "bytes_accepted", acceptedBytes);
        put(value, "covered_bytes", covered.cardinality());
        put(value, "block_requests", requests);
        put(value, "local_transfer_crc16", crc);
        put(value, "watch_transfer_crc16", watchCrc);
        put(value, "coverage_verified", covered.cardinality() == file.length);
        put(value, "watch_crc_verified", watchCrc == crc);
        if (malformedNotification != null) {
            put(value, "malformed_notification", malformedNotification);
        }
        return value;
    }

    static JSONObject notificationEvidence(byte[] frame) {
        JSONObject value = new JSONObject();
        if (frame == null) {
            put(value, "value_unavailable", true);
            return value;
        }
        put(value, "received_bytes", frame.length);
        if (frame.length >= 2 && frame[0] == (byte) 0xFE && frame[1] == (byte) 0xEA) {
            put(value, "header_hex", DialReadback.hex(Arrays.copyOf(frame, Math.min(frame.length, 5))));
        }
        return value;
    }

    private static byte[] control(int size) {
        return new byte[]{(byte) 0xfe, (byte) 0xea, 0x20, 9, 0x6e,
                (byte) (size >>> 24), (byte) (size >>> 16), (byte) (size >>> 8), (byte) size};
    }

    static String digest(byte[] bytes) {
        try {
            return DialReadback.hex(MessageDigest.getInstance("SHA-256").digest(bytes)).toLowerCase(java.util.Locale.ROOT);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void put(JSONObject target, String key, Object value) {
        DiagnosticReport.put(target, key, value);
    }
}
