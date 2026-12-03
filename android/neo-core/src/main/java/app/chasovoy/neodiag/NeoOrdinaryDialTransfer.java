package app.chasovoy.neodiag;

import android.content.Context;
import android.os.Handler;
import android.os.SystemClock;
import org.json.JSONObject;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;

/** Official ordinary-dial command 74, DEFAULT/V2 raw FEE6 path only. */
final class NeoOrdinaryDialTransfer {
    static final int MAX_FILE_SIZE = 720896;
    // BA01 reports the logical file block, not the ATT payload. Captured Neo: 00 20 LE = 8192.
    static final int MAX_BLOCK_LENGTH = 8192;
    interface Transport { int write(boolean data, byte[] value); boolean valid(); }
    interface Listener { void committed(); void failed(String reason); default void progress(int coveredBytes) {} }
    private enum State { NEW, ANNOUNCE, REQUEST, DATA, CRC_COMMIT, COMPLETE, FAILED }
    private final Handler handler;
    private final Transport transport;
    private final Listener listener;
    private final NeoOrdinaryDialJournal journal;
    private final byte[] file;
    private final int blockLength, crc;
    private final BitSet blocks = new BitSet();
    private final BitSet coverage = new BitSet();
    private State state = State.NEW;
    private boolean pending, pendingData, announcedBlockLengthReceived;
    private byte[] early;
    private int offset, end, block, pendingLength;
    private long started, sentAt, waitDeadline;
    private final Runnable timeout = () -> fail("transfer_timeout");

    NeoOrdinaryDialTransfer(Handler handler, Transport transport, Listener listener,
            NeoOrdinaryDialJournal journal, byte[] file, int blockLength) {
        this.handler = handler; this.transport = transport; this.listener = listener;
        this.journal = journal; this.file = file.clone(); this.blockLength = blockLength;
        crc = UbgPhotoFile.transferCrc(file);
    }
    void start() {
        if (state != State.NEW || file.length < 1 || file.length > MAX_FILE_SIZE || blockLength < 1 || blockLength > MAX_BLOCK_LENGTH
                || (file.length + blockLength - 1L) / blockLength > 65535) { fail("invalid_transfer_start"); return; }
        started = SystemClock.elapsedRealtime(); state = State.ANNOUNCE;
        send(false, announce(file.length));
    }
    void written(boolean data, int status, long received) {
        if (!valid()) return;
        if (!pending || pendingData != data || received < sentAt || received - sentAt >= 5_000_000_000L) { fail("late_or_unexpected_transfer_callback"); return; }
        if (!record("write_callback", evidence("android_status", status))) return;
        if (status != 0) { fail("transfer_gatt_error"); return; }
        pending = false; handler.removeCallbacks(timeout); waitDeadline = 0;
        if (data) {
            coverage.set(offset, offset + pendingLength); offset += pendingLength;
            listener.progress(coverage.cardinality());
            if (offset < end) {
                if (early != null) { fail("request_before_block_complete"); return; }
                sendChunk(); return;
            }
            blocks.set(block); state = State.REQUEST;
        } else if (state == State.ANNOUNCE) state = State.REQUEST;
        else if (state == State.CRC_COMMIT) {
            if (early != null) { fail("unexpected_commit_response"); return; }
            state = State.COMPLETE; listener.committed(); return;
        } else { fail("unexpected_transfer_control_callback"); return; }
        if (early != null) { byte[] response = early; early = null; receive(response); }
        else deadline(30000);
    }
    void notified(byte[] frame) {
        if (!valid()) return;
        if (frame == null || frame.length < 7 || frame.length > 9) {
            if (!record("malformed_transfer_response", NeoOrdinaryDialJournal.detail("received_length", frame == null ? -1 : frame.length))) return;
            fail("malformed_transfer_response"); return;
        }
        if (!record("transfer_response", NeoOrdinaryDialJournal.detail("frame_hex", DialReadback.hex(frame)))) return;
        // The official DEFAULT startTrans installs a BA01 callback after announcing the file.
        // Neo repeats the negotiated length before requesting data; this is not a 74 block.
        if (frame.length == 8 && frame[0] == (byte) 0xfe && frame[1] == (byte) 0xea
                && frame[2] == 0x20 && frame[3] == 8 && frame[4] == (byte) 0xba && frame[5] == 1) {
            int announcedLength = (frame[6] & 255) | ((frame[7] & 255) << 8);
            if ((state != State.ANNOUNCE && state != State.REQUEST) || !coverage.isEmpty()
                    || announcedBlockLengthReceived || announcedLength != blockLength) {
                fail("unexpected_or_changed_announced_block_length"); return;
            }
            announcedBlockLengthReceived = true;
            record("announced_block_length_confirmed", evidence("reported_block_length", announcedLength));
            // Keep the current deadline and any early 74 frame. BA01 neither requests
            // bytes nor acknowledges the Android write and does not extend waiting.
            return;
        }
        if (pending) {
            if (early != null) { fail("multiple_early_transfer_responses"); return; }
            early = frame.clone(); return;
        }
        receive(frame);
    }
    private void receive(byte[] frame) {
        if (!valid()) return;
        if (state != State.REQUEST || frame.length < 7 || frame[0] != (byte) 0xfe || frame[1] != (byte) 0xea
                || frame[2] != 0x20 || (frame[3] & 255) != frame.length || frame[4] != 0x74) { fail("malformed_or_unexpected_transfer_response"); return; }
        if (frame.length == 9 && frame[5] == (byte) 255 && frame[6] == (byte) 255) {
            int remoteCrc = ((frame[7] & 255) << 8) | (frame[8] & 255);
            if (coverage.cardinality() != file.length || blocks.cardinality() != (file.length + blockLength - 1) / blockLength || remoteCrc != crc) { fail("coverage_or_crc_mismatch"); return; }
            if (!record("crc_verified", evidence("watch_crc16", remoteCrc))) return;
            state = State.CRC_COMMIT; send(false, hex("FEEA20097400000000")); return;
        }
        if (frame.length != 7) { fail("malformed_block_request"); return; }
        int index = ((frame[5] & 255) << 8) | (frame[6] & 255);
        long start = (long) index * blockLength;
        if (index == 65535 || blocks.get(index) || start < 0 || start >= file.length) { fail("duplicate_or_out_of_range_block"); return; }
        block = index; offset = (int) start; end = (int) Math.min(file.length, start + blockLength);
        state = State.DATA; sendChunk();
    }
    private void sendChunk() { send(true, Arrays.copyOfRange(file, offset, Math.min(end, offset + 244))); }
    private void send(boolean data, byte[] value) {
        if (!valid()) return;
        if (pending || value.length == 0 || (data && value.length > 244)) { fail("transfer_write_overlap_or_size"); return; }
        JSONObject before = evidence("sha256", NeoPhotoTransfer.digest(value));
        NeoOrdinaryDialJournal.put(before, "length", value.length);
        NeoOrdinaryDialJournal.put(before, "channel", data ? "FEE6" : "FEE2");
        if (!data) NeoOrdinaryDialJournal.put(before, "frame_hex", DialReadback.hex(value));
        if (!record("before_mutation", before) || !valid()) return;
        pending = true; pendingData = data; pendingLength = value.length; sentAt = SystemClock.elapsedRealtimeNanos();
        int result;
        try { result = transport.write(data, value); }
        catch (RuntimeException e) { fail("transfer_write_exception"); return; }
        if (!record("gatt_call_return", evidence("android_result", result))) return;
        if (result != 0) { fail("transfer_write_rejected"); return; }
        deadline(5000);
    }
    private JSONObject evidence(String key, Object value) {
        JSONObject result = NeoOrdinaryDialJournal.detail(key, value);
        NeoOrdinaryDialJournal.put(result, "elapsed_ms", SystemClock.elapsedRealtime() - started);
        NeoOrdinaryDialJournal.put(result, "state", state.name()); NeoOrdinaryDialJournal.put(result, "block_index", block);
        NeoOrdinaryDialJournal.put(result, "block_length", blockLength);
        NeoOrdinaryDialJournal.put(result, "offset", offset); NeoOrdinaryDialJournal.put(result, "covered_bytes", coverage.cardinality());
        return result;
    }
    private boolean record(String key, JSONObject value) {
        try { journal.event(key, value); return true; } catch (IOException | RuntimeException e) { fail("journal_error"); return false; }
    }
    private boolean valid() {
        if (state == State.COMPLETE || state == State.FAILED) return false;
        if (!transport.valid()) { fail("transport_lost"); return false; }
        if (waitDeadline != 0 && SystemClock.elapsedRealtime() >= waitDeadline) { fail("transfer_response_or_callback_timeout"); return false; }
        return true;
    }
    private void deadline(long millis) {
        handler.removeCallbacks(timeout);
        waitDeadline = SystemClock.elapsedRealtime() + millis; handler.postDelayed(timeout, millis);
    }
    void stop(String reason) { fail(reason); }
    private void fail(String reason) {
        if (state == State.FAILED || state == State.COMPLETE) return;
        state = State.FAILED; pending = false; early = null; handler.removeCallbacks(timeout); listener.failed(reason);
    }
    static byte[] announce(int size) {
        if (size < 1 || size > MAX_FILE_SIZE) throw new IllegalArgumentException("file_size_out_of_bounds");
        return new byte[]{(byte)0xfe,(byte)0xea,0x20,9,0x74,(byte)(size >>> 24),(byte)(size >>> 16),(byte)(size >>> 8),(byte)size};
    }
    static byte[] hex(String text) {
        byte[] result = new byte[text.length() / 2];
        for (int i = 0; i < result.length; i++) result[i] = (byte) Integer.parseInt(text.substring(i * 2, i * 2 + 2), 16);
        return result;
    }
}
