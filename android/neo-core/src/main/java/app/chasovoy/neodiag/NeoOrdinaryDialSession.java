package app.chasovoy.neodiag;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** One explicitly consented, same-GATT attempt; host owns lifecycle, with no retries or resume. */
@SuppressLint("MissingPermission")
public final class NeoOrdinaryDialSession {
    public interface Listener {
        void status(String text);
        void consent(String description, Consumer<Boolean> answer);
        void finished(boolean success, String reason);
        default boolean beforeMutation() { return true; }
        default void progress(String phase, int coveredBytes, int totalBytes, boolean mutationStarted) {}
    }
    private static final String NAME = "TECNO Watch Neo";
    private static final int[] DIS = {0x2a29, 0x2a28, 0x2a26};
    private static final String[] DIS_KEYS = {"manufacturer", "software", "firmware"};
    private static final String[] DIS_EXPECTED = {"MOYOUNG-V2", "MOY-W6E2-2.0.8", "JLQFN707MXO1.3"};
    private static final String API = "FEEA2006BA02", BLOCK = "FEEA2006BA01", CAP = "FEEA2006B410", SLOT = "FEEA200529";
    private static final String SLOT_REPLY = "FEEA20062906";
    private static final String DEVICE_API_REPLY = "FEEA2008BA023503", SELECT_BIN = "FEEA20061906";
    private static final long INSTALL_PACING_MS = 160;
    private final Context context;
    private final long lease;
    private final NeoOrdinaryDialPackage variant;
    private final byte[] file;
    private final NeoOrdinaryDialJournal journal;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, BluetoothDevice> candidates = new LinkedHashMap<>();
    private final JSONObject profile = new JSONObject();
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothDevice device;
    private BluetoothGattCharacteristic control, response, data, expectedRead;
    private BluetoothGattDescriptor ccc;
    private boolean terminal, receiverRegistered, mutationStarted;
    private int coveredBytes;
    private String phase = "NEW", operation;
    private long operationStarted, operationDeadline, consentDeadline, replyDeadline;
    private int nextDis, queryIndex, blockLength, bondState, sourceSlot = -1, postreadSlot = -1;
    private long sourceCurrentId = -1;
    private String capacityBaseline;
    private boolean selectionAttempted, selectionNotification;
    private long selectionStarted, selectionDeadline, selectionReadbackStarted;
    private String queryMode, expectedRequest;
    private byte[] early;
    private final ByteArrayOutputStream fragments = new ByteArrayOutputStream();
    private int replyLength;
    private NeoOrdinaryDialTransfer transfer;
    private long transferCallbackNanos;
    private int installPacingGeneration;
    private Runnable installPacing;
    private final Runnable operationTimeout = () -> fail("timeout_" + phase);
    private final Runnable responseTimeout = () -> fail("response_timeout_" + phase);
    private final Runnable ownership = new Runnable() {
        @Override public void run() {
            dispatch(() -> { if (valid()) handler.postDelayed(this, 500); });
        }
    };
    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction()) || device == null) return;
            BluetoothDevice changed = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class)
                    : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device.equals(changed) && intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1) != bondState) dispatch(() -> fail("bond_state_changed"));
        }
    };

    public NeoOrdinaryDialSession(Context context, long lease, NeoOrdinaryDialPackage variant,
            byte[] file, NeoOrdinaryDialJournal journal, Listener listener) {
        this.context = context.getApplicationContext(); this.lease = lease; this.variant = variant;
        this.file = file.clone(); this.journal = journal; this.listener = listener;
    }

    public void start() {
        dispatch(() -> {
            if (!"NEW".equals(phase) || !valid()) return;
            if (!NeoHostInfo.STANDALONE.equals(context.getPackageName()) || !NeoGattSession.hasPermissions(context)) { fail("standalone_or_permission_required"); return; }
            if (file.length != variant.sizeBytes || file.length < 1 || file.length > NeoOrdinaryDialTransfer.MAX_FILE_SIZE || !variant.sha256.equals(NeoPhotoTransfer.digest(file))) { fail("pinned_asset_mismatch"); return; }
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) { fail("bluetooth_off"); return; }
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) { fail("bluetooth_scanner_unavailable"); return; }
            IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(bondReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(bondReceiver, filter);
            receiverRegistered = true;
            stage("SCAN", "Поиск единственных TECNO Watch Neo рядом…");
            record("scan_start", new JSONObject());
            scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setDeviceName(NAME).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback);
            handler.postDelayed(this::scanDone, 15000); handler.post(ownership);
        });
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult result) {
            dispatch(() -> {
                if (!"SCAN".equals(phase) || result == null || result.getDevice() == null || result.getScanRecord() == null) return;
                if (!NAME.equals(result.getScanRecord().getDeviceName())) return;
                candidates.put(result.getDevice().getAddress(), result.getDevice());
                if (candidates.size() > 1) fail("ambiguous_neo_devices");
            });
        }
        @Override public void onScanFailed(int code) { dispatch(() -> fail("scan_failed_" + code)); }
    };

    private void scanDone() {
        dispatch(() -> {
            if (!"SCAN".equals(phase) || !valid()) return;
            stopScan();
            if (candidates.size() != 1) { fail("no_unique_neo_device"); return; }
            connectDevice(candidates.values().iterator().next());
        });
    }


    /** Main host only: retain the user's exact selected device; never start another scan. */
    public void startSelected(BluetoothDevice selected, String expectedAddress, String advertisedName) {
        dispatch(() -> {
            if (!"NEW".equals(phase) || !valid()) return;
            if (!NeoHostInfo.MAIN.equals(context.getPackageName()) || !NeoGattSession.hasPermissions(context)) {
                fail("main_host_or_permission_required"); return;
            }
            if (selected == null || expectedAddress == null || !expectedAddress.equals(selected.getAddress())
                    || !NAME.equals(advertisedName)) { fail("selected_neo_device_mismatch"); return; }
            if (file.length != variant.sizeBytes || file.length < 1 || file.length > NeoOrdinaryDialTransfer.MAX_FILE_SIZE
                    || !variant.sha256.equals(NeoPhotoTransfer.digest(file))) { fail("pinned_asset_mismatch"); return; }
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) { fail("bluetooth_off"); return; }
            IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(bondReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(bondReceiver, filter);
            receiverRegistered = true;
            record("selected_device_no_scan", NeoOrdinaryDialJournal.detail("advertised_name", advertisedName));
            connectDevice(selected); handler.post(ownership);
        });
    }

    private void connectDevice(BluetoothDevice selected) {
        device = selected; bondState = device.getBondState();
        if (bondState == BluetoothDevice.BOND_BONDING) { fail("bonding_in_progress"); return; }
        NeoOrdinaryDialJournal.put(profile, "advertised_name", NAME);
        NeoOrdinaryDialJournal.put(profile, "address_sha256", NeoPhotoTransfer.digest(device.getAddress().getBytes(StandardCharsets.US_ASCII)));
        NeoOrdinaryDialJournal.put(profile, "bond_state", bondState);
        stage("CONNECT", "Подключение к Neo…"); begin("connect", 12000);
        gatt = device.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE);
        record("connect_call_return", NeoOrdinaryDialJournal.detail("accepted", gatt != null));
        if (gatt == null) fail("connect_rejected");
    }

    private final BluetoothGattCallback callbacks = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt source, int status, int state) {
            long at = SystemClock.elapsedRealtimeNanos();
            dispatch(() -> {
                if (!source(source)) return;
                record("connection_callback", NeoOrdinaryDialJournal.detail("android_status", status));
                if (status != BluetoothGatt.GATT_SUCCESS || state != BluetoothProfile.STATE_CONNECTED) { fail("gatt_disconnected_or_error_" + status); return; }
                if (!complete("connect", at)) return;
                stage("PROFILE", "Проверка BLE-профиля Neo…"); begin("discover", 10000);
                accepted("discover", source.discoverServices());
            });
        }
        @Override public void onServicesDiscovered(BluetoothGatt source, int status) {
            long at = SystemClock.elapsedRealtimeNanos();
            dispatch(() -> {
                if (!source(source) || !complete("discover", at)) return;
                if (status != 0) { fail("discover_error_" + status); return; }
                topology(); readDis();
            });
        }
        @Override public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value, int status) {
            readCallback(source, characteristic, value, status);
        }
        @Override public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic, int status) {
            readCallback(source, characteristic, characteristic.getValue(), status);
        }
        @Override public void onMtuChanged(BluetoothGatt source, int mtu, int status) {
            long at = SystemClock.elapsedRealtimeNanos();
            dispatch(() -> {
                if (!source(source) || !complete("mtu", at)) return;
                record("mtu_callback", NeoOrdinaryDialJournal.detail("mtu", mtu));
                if (status != 0 || mtu < 247) { fail("mtu_below_247_or_error"); return; }
                NeoOrdinaryDialJournal.put(profile, "mtu", mtu);
                stage("CCC", "Включение ответов Neo…");
                accepted("notifications", source.setCharacteristicNotification(response, true));
                if (terminal) return;
                record("before_ccc", NeoOrdinaryDialJournal.detail("value_hex", "0100")); begin("ccc", 5000);
                int result;
                if (Build.VERSION.SDK_INT >= 33) result = source.writeDescriptor(ccc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                else { ccc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE); result = source.writeDescriptor(ccc) ? 0 : -1; }
                record("ccc_call_return", NeoOrdinaryDialJournal.detail("android_result", result));
                if (result != 0) fail("ccc_write_rejected");
            });
        }
        @Override public void onDescriptorWrite(BluetoothGatt source, BluetoothGattDescriptor descriptor, int status) {
            long at = SystemClock.elapsedRealtimeNanos();
            dispatch(() -> {
                if (!source(source) || descriptor != ccc || !complete("ccc", at)) { if (!terminal) fail("unexpected_descriptor_callback"); return; }
                record("ccc_callback", NeoOrdinaryDialJournal.detail("android_status", status));
                if (status != 0) { fail("ccc_write_error"); return; }
                stage("PREFLIGHT", "Проверка совместимости циферблата и текущего слота…");
                queryMode = "preflight"; queryIndex = 0; nextQuery();
            });
        }
        @Override public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic characteristic, int status) {
            long at = SystemClock.elapsedRealtimeNanos();
            dispatch(() -> {
                if (!source(source)) return;
                if ("transfer".equals(operation)) {
                    if (characteristic != (transferData ? data : control) || !complete("transfer", at)) { if (!terminal) fail("wrong_transfer_callback"); return; }
                    transferCallbackNanos = at;
                    transfer.written(transferData, status, at); return;
                }
                if ("select_bin".equals(operation)) {
                    if (characteristic != control || !complete("select_bin", at)) { if (!terminal) fail("unexpected_select_callback"); return; }
                    record("select_bin_callback", NeoOrdinaryDialJournal.detail("android_status", status));
                    if (status != 0) { fail("select_bin_write_error"); return; }
                    stage("SELECT_POSTREAD", "Повторное чтение слота6 и ID100 после выбора…");
                    queryMode = "selected"; queryIndex = 0; nextQuery(); return;
                }
                if (characteristic != control || !complete("control", at)) { if (!terminal) fail("unexpected_control_callback"); return; }
                record("control_callback", NeoOrdinaryDialJournal.detail("android_status", status));
                if (status != 0) { fail("control_write_error"); return; }
                replyDeadline = SystemClock.elapsedRealtime() + 30000;
                if (early != null) { byte[] value = early; early = null; parseReply(value); }
                else handler.postDelayed(responseTimeout, 30000);
            });
        }
        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value) {
            notification(source, characteristic, value);
        }
        @Override public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic characteristic) {
            notification(source, characteristic, characteristic.getValue());
        }
    };
    private boolean transferData;

    private void readCallback(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value, int status) {
        byte[] copy = value == null ? null : value.clone(); long at = SystemClock.elapsedRealtimeNanos();
        dispatch(() -> {
            if (!source(source) || characteristic != expectedRead || !complete("dis", at)) { if (!terminal) fail("unexpected_dis_callback"); return; }
            if (status != 0 || copy == null || copy.length == 0 || copy.length > 128) { fail("dis_read_error"); return; }
            String text;
            try { text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(copy)).toString(); }
            catch (java.nio.charset.CharacterCodingException e) { fail("dis_invalid_text"); return; }
            NeoOrdinaryDialJournal.put(profile, DIS_KEYS[nextDis], text);
            record("dis_read", NeoOrdinaryDialJournal.detail(DIS_KEYS[nextDis], text));
            if (!DIS_EXPECTED[nextDis].equals(text)) { fail("Профиль " + DIS_KEYS[nextDis] + ": ожидалось " + DIS_EXPECTED[nextDis] + ", получено «" + text + "»"); return; }
            nextDis++; readDis();
        });
    }

    private void topology() {
        List<BluetoothGattService> services = gatt.getServices();
        if (services == null || services.isEmpty() || services.size() > 64) throw new IllegalArgumentException("service_limit");
        int chars = 0, descriptors = 0;
        for (BluetoothGattService service : services) {
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                if (++chars > 256) throw new IllegalArgumentException("characteristic_limit");
                descriptors += characteristic.getDescriptors().size();
                if (descriptors > 512) throw new IllegalArgumentException("descriptor_limit");
            }
        }
        control = unique(0xfeea, 0xfee2); response = unique(0xfeea, 0xfee3); data = unique(0xfeea, 0xfee6);
        if ((control.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0
                || (data.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0
                || (response.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) throw new IllegalArgumentException("required_gatt_properties_missing");
        for (BluetoothGattDescriptor descriptor : response.getDescriptors()) {
            if (uuid(0x2902).equals(descriptor.getUuid())) {
                if (ccc != null) throw new IllegalArgumentException("ambiguous_ccc"); ccc = descriptor;
            }
        }
        if (ccc == null) throw new IllegalArgumentException("missing_ccc");
        record("profile_targets_unique", NeoOrdinaryDialJournal.detail("characteristics", chars));
    }

    private BluetoothGattCharacteristic unique(int serviceId, int characteristicId) {
        BluetoothGattCharacteristic result = null;
        for (BluetoothGattService service : gatt.getServices()) if (uuid(serviceId).equals(service.getUuid()))
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) if (uuid(characteristicId).equals(characteristic.getUuid())) {
                if (result != null) throw new IllegalArgumentException("ambiguous_gatt_target_" + characteristicId); result = characteristic;
            }
        if (result == null) throw new IllegalArgumentException("missing_gatt_target_" + characteristicId);
        return result;
    }
    private void readDis() {
        if (!valid()) return;
        if (nextDis == DIS.length) {
            stage("MTU", "Согласование MTU 247…"); begin("mtu", 5000); accepted("mtu", gatt.requestMtu(247)); return;
        }
        expectedRead = unique(0x180a, DIS[nextDis]);
        if ((expectedRead.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) == 0) { fail("dis_not_readable"); return; }
        begin("dis", 5000); accepted("dis_read", gatt.readCharacteristic(expectedRead));
    }

    private void nextQuery() {
        if (!valid()) return;
        String[] queries = "preflight".equals(queryMode) ? new String[]{API, BLOCK, CAP, SLOT}
                : "selected".equals(queryMode) ? new String[]{SLOT, CAP} : new String[]{CAP, SLOT};
        if (queryIndex < queries.length) { query(queries[queryIndex]); return; }
        if ("preflight".equals(queryMode)) offerConsent();
        else if ("guard".equals(queryMode)) armAndTransfer();
        else if ("postread".equals(queryMode)) {
            if (postreadSlot == 6) completeInstalled();
            else if (postreadSlot >= 1 && postreadSlot <= 5) selectBin();
            else fail("postread_slot_unavailable");
        } else if ("selected".equals(queryMode)) completeInstalled();
    }
    private void query(String request) {
        if (!valid()) return;
        if (operation != null || expectedRequest != null) { fail("query_overlap"); return; }
        expectedRequest = request; early = null; fragments.reset(); replyLength = 0; replyDeadline = 0;
        byte[] frame = NeoOrdinaryDialTransfer.hex(request);
        record("before_control", NeoOrdinaryDialJournal.detail("frame_hex", request));
        if (terminal || !valid()) return;
        begin("control", 5000);
        if ("selected".equals(queryMode) && SLOT.equals(request)) selectionReadbackStarted = operationStarted;
        int result = writeGatt(control, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        record("control_call_return", NeoOrdinaryDialJournal.detail("android_result", result));
        if (result != 0) fail("control_write_rejected");
    }

    private void notification(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value) {
        byte[] copy = value == null ? null : value.clone(); long at = SystemClock.elapsedRealtimeNanos();
        dispatch(() -> {
            if (!source(source) || characteristic != response) { if (!terminal) fail("unexpected_notification_target"); return; }
            if (transfer != null && "TRANSFER".equals(phase)) { transfer.notified(copy); return; }
            // An optional selection observation received before the fresh 29 request cannot
            // satisfy that request, even if Android dispatches it after the write callback.
            if (selectionAttempted && at >= selectionStarted && (selectionReadbackStarted == 0 || at < selectionReadbackStarted)) {
                String actual = copy == null ? "" : DialReadback.hex(copy);
                record("select_bin_notification", NeoOrdinaryDialJournal.detail("frame_hex", actual));
                if (at >= selectionDeadline || !SLOT_REPLY.equals(actual) || selectionNotification) { fail("unexpected_duplicate_or_late_select_notification"); return; }
                selectionNotification = true; return;
            }
            if (replyDeadline != 0 && SystemClock.elapsedRealtime() >= replyDeadline) { fail("late_control_response"); return; }
            int maximumReply = CAP.equals(expectedRequest) ? 255 : 27;
            if (expectedRequest == null || copy == null || copy.length == 0 || copy.length > maximumReply) { fail("unexpected_or_malformed_notification"); return; }
            record("response_fragment", NeoOrdinaryDialJournal.detail("frame_hex", DialReadback.hex(copy)));
            if (fragments.size() == 0) {
                if (copy.length < 4 || copy[0] != (byte) 0xfe || copy[1] != (byte) 0xea || copy[2] != 0x20) { fail("malformed_response_header"); return; }
                replyLength = copy[3] & 255;
                if (replyLength < 6 || replyLength > maximumReply) { fail("response_length_invalid"); return; }
            } else if (copy.length >= 2 && copy[0] == (byte) 0xfe && copy[1] == (byte) 0xea) { fail("interleaved_response"); return; }
            if (copy.length > replyLength - fragments.size()) { fail("response_overflow"); return; }
            fragments.write(copy, 0, copy.length);
            if (fragments.size() != replyLength) return;
            byte[] frame = fragments.toByteArray(); fragments.reset();
            if ("control".equals(operation)) {
                if (early != null) { fail("multiple_early_responses"); return; } early = frame; return;
            }
            if (operation != null) { fail("response_during_wrong_gatt_operation"); return; }
            parseReply(frame);
        });
    }

    private void parseReply(byte[] frame) {
        if (!valid()) return;
        if (replyDeadline != 0 && SystemClock.elapsedRealtime() >= replyDeadline) { fail("late_control_response"); return; }
        handler.removeCallbacks(responseTimeout);
        String request = expectedRequest, actual = DialReadback.hex(frame);
        expectedRequest = null;
        record("control_response", NeoOrdinaryDialJournal.detail("frame_hex", actual));
        if (API.equals(request)) {
            if (!DEVICE_API_REPLY.equals(actual)) { fail("API Neo: ожидалось FEEA2008BA023503 (API53, feature3), получено " + actual + ". Отправьте журнал ZIP."); return; }
            NeoOrdinaryDialJournal.put(profile, "api_reply", actual);
            NeoOrdinaryDialJournal.put(profile, "device_api", 53); NeoOrdinaryDialJournal.put(profile, "device_feature", 3);
            NeoOrdinaryDialJournal.put(profile, "catalog_file_api", 35); NeoOrdinaryDialJournal.put(profile, "catalog_file_feature", 1);
            NeoOrdinaryDialJournal.put(profile, "catalog_confirmed_original_sha256", NeoOrdinaryDialPackage.ORIGINAL_SHA256);
            persistProfile();
        } else if (BLOCK.equals(request)) {
            if (frame.length != 8 || !actual.startsWith("FEEA2008BA01")) { fail("block_response_malformed_" + actual); return; }
            blockLength = (frame[6] & 255) | ((frame[7] & 255) << 8);
            if (blockLength < 1 || blockLength > NeoOrdinaryDialTransfer.MAX_BLOCK_LENGTH) { fail("block_length_out_of_bounds_" + blockLength); return; }
            if ((file.length + blockLength - 1L) / blockLength > 65535) { fail("block_length_cannot_address_complete_file"); return; }
            NeoOrdinaryDialJournal.put(profile, "block_length", blockLength);
            NeoOrdinaryDialJournal.put(profile, "block_length_reply", actual);
            NeoOrdinaryDialJournal.put(profile, "file_block_count", (file.length + blockLength - 1L) / blockLength);
            persistProfile();
        } else if (CAP.equals(request)) {
            if (frame.length < 15 || frame.length > 255 || frame[0] != (byte) 0xfe || frame[1] != (byte) 0xea
                    || frame[2] != 0x20 || (frame[3] & 255) != frame.length || frame[4] != (byte) 0xb4 || frame[5] != 0x10) { fail("malformed_capacity_reply"); return; }
            long currentId = u32le(frame, 6), maximumSize = u32le(frame, 10);
            boolean template146 = false;
            for (int index = 14; index < frame.length; index++) if ((frame[index] & 255) == 146) template146 = true;
            if (maximumSize < file.length || !template146) { fail("capacity_or_template_incompatible"); return; }
            if ("preflight".equals(queryMode)) {
                capacityBaseline = actual; sourceCurrentId = currentId;
                NeoOrdinaryDialJournal.put(profile, "capacity_baseline_reply", actual);
                NeoOrdinaryDialJournal.put(profile, "source_current_id", currentId);
            } else if ("guard".equals(queryMode)) {
                if (!actual.equals(capacityBaseline)) { fail("capacity_baseline_changed_before_transfer"); return; }
            } else if (("postread".equals(queryMode) || "selected".equals(queryMode)) && currentId != 100) { fail("installed_id_readback_mismatch"); return; }
            NeoOrdinaryDialJournal.put(profile, queryMode + "_capacity_reply", actual);
            NeoOrdinaryDialJournal.put(profile, queryMode + "_current_id", currentId);
            NeoOrdinaryDialJournal.put(profile, queryMode + "_maximum_size", maximumSize);
            persistProfile();
        } else if (SLOT.equals(request)) {
            int slot = frame.length == 6 && actual.startsWith("FEEA200629") ? frame[5] & 255 : -1;
            if (slot < 1 || slot > 6) { fail("Слот Neo: допустимы только точные ответы слотов1–6, получено " + actual); return; }
            if ("preflight".equals(queryMode)) {
                sourceSlot = slot; NeoOrdinaryDialJournal.put(profile, "source_slot", sourceSlot); persistProfile();
            } else if ("guard".equals(queryMode) && slot != sourceSlot) { fail("source_slot_changed_before_transfer"); return; }
            else if ("postread".equals(queryMode)) postreadSlot = slot;
            else if ("selected".equals(queryMode) && slot != 6) { fail("selected_slot_readback_mismatch"); return; }
            NeoOrdinaryDialJournal.put(profile, queryMode + "_slot", actual);
        } else if ("FEEA200AB41164000000".equals(request)) {
            if (!"FEEA2007B40200".equals(actual)) { fail("install_response_mismatch_" + actual); return; }
            record("install_acknowledged", NeoOrdinaryDialJournal.detail("frame_hex", actual));
            stage("POSTREAD", "Проверка ID100 и текущего слота после установки…");
            queryMode = "postread"; queryIndex = 0; nextQuery(); return;
        } else { fail("response_without_allowed_request"); return; }
        queryIndex++; nextQuery();
    }

    private void offerConsent() {
        stage("CONSENT", "Параметры подтверждены. Ожидание согласия на замену ID100…");
        consentDeadline = SystemClock.elapsedRealtime() + 120000;
        handler.postDelayed(responseTimeout, 120000);
        String address = device.getAddress(); String suffix = address.substring(Math.max(0, address.length() - 8));
        String description = variant.title + "\nTECNO Watch Neo · " + suffix + "\nТекущий ID: " + sourceCurrentId + " · исходный слот " + sourceSlot + "\nУстанавливаемый ID: 100 · " + file.length + " байт\nSHA-256: " + variant.sha256
                + "\n\nID100 будет заменён. Оригинал загружен из каталога и не является резервной копией часов. Гарантированного восстановления нет."
                + "\nПосле установки будет проверен слот6. Если останется другой слот1–5, приложение один раз выберет слот6 и повторно прочитает слот и ID100."
                + (NeoOrdinaryDialPackage.MODIFIED_SHA256.equals(variant.sha256) ? "\nЧетыре позы повторяются в десяти символах единиц секунд. Ожидается около 1 кадра/с; поддержка часами ещё не доказана." : "\nКонтрольный оригинал с обычными цифрами секунд.");
        listener.consent(description, accepted -> dispatch(() -> {
            if (terminal) return;
            if (!"CONSENT".equals(phase) || SystemClock.elapsedRealtime() >= consentDeadline) { fail("consent_expired_or_duplicate"); return; }
            handler.removeCallbacks(responseTimeout);
            if (!Boolean.TRUE.equals(accepted)) { fail("consent_declined"); return; }
            record("explicit_variant_consent", NeoOrdinaryDialJournal.detail("variant", variant.id));
            stage("GUARD", "Повторная проверка ID100 и слота в том же соединении…");
            queryMode = "guard"; queryIndex = 0; nextQuery();
        }));
    }

    private void selectBin() {
        if (!valid()) return;
        if (selectionAttempted || operation != null || expectedRequest != null || postreadSlot < 1 || postreadSlot > 5) { fail("select_bin_state_rejected"); return; }
        selectionAttempted = true;
        stage("SELECT_BIN", "Выбор установленного ID100 в слоте6…");
        record("before_select_bin", NeoOrdinaryDialJournal.detail("frame_hex", SELECT_BIN));
        if (!valid()) return;
        begin("select_bin", 5000); selectionStarted = operationStarted; selectionDeadline = operationDeadline;
        int result = writeGatt(control, NeoOrdinaryDialTransfer.hex(SELECT_BIN), BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        record("select_bin_call_return", NeoOrdinaryDialJournal.detail("android_result", result));
        if (result != 0) fail("select_bin_write_rejected");
    }

    private void completeInstalled() {
        finish(true, "ID100 и слот6 подтверждены повторным чтением после установки. Видимое изображение проверьте на часах.");
    }

    private void persistProfile() {
        try { journal.profile(profile); }
        catch (IOException | RuntimeException e) { fail("journal_profile_error"); throw new IllegalStateException("journal_profile_error", e); }
    }

    private void armAndTransfer() {
        if (!valid()) return;
        if (SystemClock.elapsedRealtime() >= consentDeadline) { fail("consent_expired_before_transfer"); return; }
        try { journal.arm(profile, UbgPhotoFile.transferCrc(file)); }
        catch (IOException | RuntimeException e) { fail("journal_arm_error"); return; }
        boolean hostReady = listener.beforeMutation();
        record("before_mutation_host_hook", NeoOrdinaryDialJournal.detail("accepted", hostReady));
        if (!hostReady) { fail("host_before_mutation_rejected"); return; }
        if (!valid()) return;
        stage("TRANSFER", "Передача " + variant.title + (NeoHostInfo.MAIN.equals(context.getPackageName()) ? "…" : "… Не сворачивайте приложение."));
        transfer = new NeoOrdinaryDialTransfer(handler, new NeoOrdinaryDialTransfer.Transport() {
            @Override public int write(boolean isData, byte[] value) {
                if (!valid() || operation != null) return -1;
                // Only the transfer engine can reach raw FEE6; it has already fsynced each piece.
                transferData = isData; mutationStarted = true; begin("transfer", 5000);
                return writeGatt(isData ? data : control, value, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            }
            @Override public boolean valid() { return !terminal && "TRANSFER".equals(phase) && NeoOrdinaryDialSession.this.valid(); }
        }, new NeoOrdinaryDialTransfer.Listener() {
            @Override public void committed() {
                record("crc_commit_callback_ok", new JSONObject());
                if (terminal) return;
                scheduleInstall();
            }
            @Override public void failed(String reason) { fail(reason); }
            @Override public void progress(int bytes) { coveredBytes = bytes; publishProgress(); }
        }, journal, file, blockLength);
        transfer.start();
    }

    private void scheduleInstall() {
        if (!valid()) return;
        if (installPacing != null || operation != null || expectedRequest != null || transferCallbackNanos == 0) {
            fail("install_pacing_state_rejected"); return;
        }
        // MoYoung's send queue waits 160 ms after a successful 0x74 write callback.
        long callbackAt = transferCallbackNanos;
        long earliestSendAt = callbackAt + INSTALL_PACING_MS * 1_000_000L;
        int generation = ++installPacingGeneration;
        BluetoothGatt expectedGatt = gatt;
        BluetoothDevice expectedDevice = device;
        stage("INSTALL_PACING", "Подготовка установки ID100…");
        JSONObject planned = NeoOrdinaryDialJournal.detail("commit_callback_at_nanos", callbackAt);
        NeoOrdinaryDialJournal.put(planned, "scheduled_at_nanos", SystemClock.elapsedRealtimeNanos());
        NeoOrdinaryDialJournal.put(planned, "earliest_send_at_nanos", earliestSendAt);
        NeoOrdinaryDialJournal.put(planned, "minimum_delay_ms", INSTALL_PACING_MS);
        record("install_pacing_scheduled", planned);
        installPacing = () -> dispatch(() -> {
            if (generation != installPacingGeneration || !"INSTALL_PACING".equals(phase) || !valid()) return;
            if (gatt != expectedGatt || device != expectedDevice || gatt == null || operation != null || expectedRequest != null) {
                fail("install_pacing_target_or_state_changed"); return;
            }
            long now = SystemClock.elapsedRealtimeNanos();
            if (now < earliestSendAt) {
                handler.postDelayed(installPacing, (earliestSendAt - now + 999_999L) / 1_000_000L);
                return;
            }
            installPacing = null;
            JSONObject actual = NeoOrdinaryDialJournal.detail("commit_callback_at_nanos", callbackAt);
            NeoOrdinaryDialJournal.put(actual, "send_ready_at_nanos", now);
            NeoOrdinaryDialJournal.put(actual, "actual_delay_nanos", now - callbackAt);
            record("install_pacing_elapsed", actual);
            stage("INSTALL", "Установка ID100…"); query("FEEA200AB41164000000");
        });
        long remaining = Math.max(0, earliestSendAt - SystemClock.elapsedRealtimeNanos());
        handler.postDelayed(installPacing, (remaining + 999_999L) / 1_000_000L);
    }

    private int writeGatt(BluetoothGattCharacteristic target, byte[] value, int type) {
        if (!valid()) return -1;
        if (Build.VERSION.SDK_INT >= 33) return gatt.writeCharacteristic(target, value, type);
        target.setWriteType(type); target.setValue(value); return gatt.writeCharacteristic(target) ? 0 : -1;
    }
    private boolean source(BluetoothGatt source) {
        if (terminal) return false;
        if (source != gatt || !valid()) { if (!terminal) fail("wrong_gatt_instance"); return false; }
        return true;
    }
    private boolean valid() {
        if (terminal) return false;
        if (!BleTransportLease.ownsNeo(lease)) { fail("transport_lease_lost"); return false; }
        if (!NeoGattSession.hasPermissions(context)) { fail("bluetooth_permission_lost"); return false; }
        if (device != null && device.getBondState() != bondState) { fail("bond_state_changed"); return false; }
        return true;
    }
    private void begin(String kind, long millis) {
        if (operation != null) throw new IllegalStateException("overlapping_gatt_operation");
        operation = kind; operationStarted = SystemClock.elapsedRealtimeNanos(); operationDeadline = operationStarted + millis * 1000000L;
        handler.removeCallbacks(operationTimeout); handler.postDelayed(operationTimeout, millis);
    }
    private boolean complete(String kind, long at) {
        if (terminal) return false;
        if (!kind.equals(operation) || at < operationStarted || at >= operationDeadline || SystemClock.elapsedRealtimeNanos() >= operationDeadline) { fail("late_or_unexpected_callback_" + kind); return false; }
        operation = null; handler.removeCallbacks(operationTimeout); return true;
    }
    private void accepted(String call, boolean accepted) {
        record("gatt_call_return_" + call, NeoOrdinaryDialJournal.detail("accepted", accepted));
        if (!accepted) fail("gatt_call_rejected_" + call);
    }
    private void stage(String value, String text) {
        if (terminal) return;
        phase = value; record("state", NeoOrdinaryDialJournal.detail("state", value));
        if (!terminal) { listener.status(text); publishProgress(); }
    }
    private void publishProgress() { listener.progress(phase, coveredBytes, file.length, mutationStarted); }
    private void record(String operation, JSONObject detail) {
        if (terminal) return;
        try { journal.event(operation, detail); }
        catch (IOException | RuntimeException e) { fail("journal_error"); throw new IllegalStateException("journal_error", e); }
    }
    private void dispatch(Runnable action) {
        handler.post(() -> {
            if (terminal) return;
            try { action.run(); }
            catch (RuntimeException e) { fail("session_error_" + e.getClass().getSimpleName() + "_" + e.getMessage()); }
        });
    }
    public void cancel(String reason) {
        if (Looper.myLooper() == Looper.getMainLooper()) fail(reason);
        else dispatch(() -> fail(reason));
    }
    private void stopScan() {
        if (scanner != null) { scanner.stopScan(scanCallback); scanner = null; }
    }
    private void fail(String reason) { finish(false, reason); }
    private void finish(boolean success, String reason) {
        if (terminal) return;
        terminal = true; phase = success ? "COMPLETE" : "FAILED";
        installPacingGeneration++;
        installPacing = null;
        handler.removeCallbacksAndMessages(null);
        if (transfer != null) transfer.stop(reason);
        try { stopScan(); } catch (RuntimeException e) { success = false; reason += ";scan_close_error"; }
        if (gatt != null) {
            BluetoothGatt closing = gatt; gatt = null;
            try { closing.disconnect(); } catch (RuntimeException e) { success = false; reason += ";gatt_disconnect_error"; }
            try { closing.close(); } catch (RuntimeException e) { success = false; reason += ";gatt_close_error"; }
        }
        if (receiverRegistered) {
            try { context.unregisterReceiver(bondReceiver); } catch (RuntimeException e) { success = false; reason += ";receiver_close_error"; }
            receiverRegistered = false;
        }
        try { journal.finish(success, reason); } catch (IOException | RuntimeException e) { success = false; reason += ";journal_terminal_error"; }
        BleTransportLease.release(lease);
        phase = success ? "COMPLETE" : "FAILED"; publishProgress();
        listener.finished(success, reason);
    }
    private static UUID uuid(int id) { return new UUID(((long) id << 32) | 0x1000L, 0x800000805f9b34fbL); }
    private static long u32le(byte[] value, int offset) {
        return (value[offset] & 255L) | ((value[offset + 1] & 255L) << 8)
                | ((value[offset + 2] & 255L) << 16) | ((value[offset + 3] & 255L) << 24);
    }
}
