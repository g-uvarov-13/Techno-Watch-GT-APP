package app.chasovoy.neodiag;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothStatusCodes;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static app.chasovoy.neodiag.DiagnosticReport.put;

// Owns the confirmed MOYOUNG-V2 exchanges on the existing diagnostic GATT.
@SuppressLint("MissingPermission")
final class CurrentDialSlotReader {
    static final int MAX_NOTIFICATION_BYTES = 514;
    private static final String ACTIVITY_KEY = "activity_snapshot";
    private static final String OXYGEN_KEY = "oxygen_history";
    private static final String STRESS_KEY = "stress_history";
    private static final String TRIAL_KEY = "dial_trial";
    private static final String CLEANUP_KEY = "subscription_cleanup";
    private static final String[] PHOTO_KEYS = {"photo_capacity", "photo_api", "photo_geometry"};
    private static final int[] PHOTO_SUBTYPES = {2, 0, 1};
    private static final DialReadback.Query[] DIAL_READS = {DialReadback.Query.LAYOUT, DialReadback.Query.PHOTOS};
    private static final UUID SERVICE = standardUuid(0xFEEA);
    private static final UUID ACTIVITY = standardUuid(0xFEE1);
    private static final UUID COMMAND = standardUuid(0xFEE2);
    private static final UUID RESPONSE = standardUuid(0xFEE3);
    private static final UUID CCC = standardUuid(0x2902);
    private static final byte[] NOTIFICATIONS_OFF = {0x00, 0x00};
    private static final byte[] NOTIFICATIONS_ON = {0x01, 0x00};
    private static final long STEP_MS = 5_000;

    private enum Step {
        PROFILE("profile"), ACTIVITY("read_activity"), MTU("mtu"), READ_CCC("read_ccc"),
        SUBSCRIBE_LOCAL("subscribe_local"), ENABLE_CCC("enable_ccc"), VERIFY_ENABLED("verify_ccc_enabled"),
        EXCHANGE("read_vendor_value"), FRAGMENTED("read_vendor_fragments"), HISTORY_PACING("heart_history_pacing"),
        TRANSFER_CONFIRM("transfer_confirmation"), SELECT_SLOT("slot_select"),
        TRANSFER("photo_transfer"), SET_LAYOUT("photo_layout_set"),
        RESTORE_CCC("restore_ccc"),
        VERIFY_RESTORED("verify_ccc_restored"), UNSUBSCRIBE_LOCAL("unsubscribe_local");

        final String key;

        Step(String key) {
            this.key = key;
        }
    }

    private final Context context;
    private final long transportToken;
    private final Handler handler;
    private final BluetoothGatt gatt;
    private final DiagnosticReport report;
    private final NeoGattTrace trace;
    private final Consumer<Boolean> completion;
    private final Runnable timeout = () -> fail("timeout", null);
    private Step step = Step.PROFILE;
    private String activeKey = ACTIVITY_KEY;
    private boolean optionalReadsSkipped;
    private boolean finished;
    private boolean timedOut;
    boolean timedOut(){return timedOut;}
    private boolean bondReceiverRegistered;
    private boolean stepCallbackReceived;
    private long startedNanos;
    private long deadlineNanos;
    private BluetoothGattCharacteristic activity;
    private BluetoothGattCharacteristic command;
    private BluetoothGattCharacteristic response;
    private BluetoothGattDescriptor ccc;
    private int bondState;
    private int writeType;
    private int headerFlag;
    private int negotiatedMtu;
    private boolean cccInitiallyEnabled;
    private String cccRestoreStatus;
    private NeoReadProtocol.Sequence sequence;
    private NeoReadProtocol.FragmentExchange<JSONObject> fragmented;
    private int photoIndex;
    private DialReadback dialReadback;
    private Consumer<JSONObject> afterDialRead;
    private final NeoServiceReadPlan servicePlan;
    private final NeoTransferRequest transferRequest;
    private final BiConsumer<JSONObject, Consumer<Boolean>> transferConsent;
    private NeoPhotoTransfer transfer;
    private NeoTransferJournal transferJournal;
    private BluetoothGattCharacteristic transferData;
    private boolean layoutCallbackReceived;
    private JSONObject transferEvidence;
    private long transferConsentDeadline;
    private JSONObject transferBaseline;
    private String transferDeviceIdentity;
    private boolean slotSelectNotificationReceived;
    private boolean albumTransferStarted;
    private final boolean automaticCollection;
    private final JSONArray autoExchanges = new JSONArray();
    private JSONObject autoExchange;
    private int autoFragments;
    private boolean autoWriteCallback;
    private boolean weatherUnitOnly;
    private boolean oxygenOnly;
    private boolean heartOnly;
    private boolean sleepOnly;
    private NeoSleepHistory isolatedSleep;
    private JSONObject sleepResult;
    private NeoTimingHeartHistory isolatedHeart;
    private JSONObject heartResult;
    private OxygenHistory isolatedOxygen;
    private JSONObject oxygenResult;
    private long notificationReceivedAt;
    private String notificationZoneId;
    private int existingMtu;
    static CurrentDialSlotReader weatherUnit(Context context,long token,Handler handler,BluetoothGatt gatt,DiagnosticReport report,NeoGattTrace trace,int mtu,Consumer<Boolean> completion){
        CurrentDialSlotReader reader=new CurrentDialSlotReader(context,token,handler,gatt,report,trace,completion,null,null,false,false);
        reader.weatherUnitOnly=true;reader.existingMtu=mtu;reader.activeKey=NeoReadProtocol.Query.WEATHER_UNIT.key;return reader;
    }
    static CurrentDialSlotReader oxygen(Context context,long token,Handler handler,BluetoothGatt gatt,DiagnosticReport report,NeoGattTrace trace,int mtu,Consumer<Boolean> completion){
        CurrentDialSlotReader reader=new CurrentDialSlotReader(context,token,handler,gatt,report,trace,completion,null,null,false,false);
        reader.oxygenOnly=true;reader.existingMtu=mtu;reader.activeKey=OXYGEN_KEY;return reader;
    }
    JSONObject oxygenResult(){return oxygenResult;}
    static CurrentDialSlotReader heart(Context context,long token,Handler handler,BluetoothGatt gatt,DiagnosticReport report,NeoGattTrace trace,int mtu,long now,java.time.ZoneId zone,Consumer<Boolean> completion){
        CurrentDialSlotReader reader=new CurrentDialSlotReader(context,token,handler,gatt,report,trace,completion,null,null,false,false);
        reader.heartOnly=true;reader.isolatedHeart=new NeoTimingHeartHistory(now,zone);
        reader.existingMtu=mtu;reader.activeKey="timing_heart_history";return reader;
    }
    JSONObject heartResult(){return heartResult;}
    static CurrentDialSlotReader sleep(Context context,long token,Handler handler,BluetoothGatt gatt,DiagnosticReport report,NeoGattTrace trace,int mtu,long now,java.time.ZoneId zone,Consumer<Boolean> completion){
        CurrentDialSlotReader reader=new CurrentDialSlotReader(context,token,handler,gatt,report,trace,completion,null,null,false,false);
        reader.sleepOnly=true;reader.isolatedSleep=new NeoSleepHistory(now,zone);
        reader.existingMtu=mtu;reader.activeKey="sleep_history";return reader;
    }
    JSONObject sleepResult(){return sleepResult;}
    CurrentDialSlotReader(Context context, long transportToken, Handler handler, BluetoothGatt gatt, DiagnosticReport report,
            NeoGattTrace trace, Consumer<Boolean> completion, NeoTransferRequest transferRequest,
            BiConsumer<JSONObject, Consumer<Boolean>> transferConsent) {
        this(context,transportToken,handler,gatt,report,trace,completion,transferRequest,transferConsent,false);
    }

    CurrentDialSlotReader(Context context,long transportToken,Handler handler,BluetoothGatt gatt,DiagnosticReport report,
            NeoGattTrace trace,Consumer<Boolean> completion,NeoTransferRequest transferRequest,
            BiConsumer<JSONObject,Consumer<Boolean>> transferConsent,boolean serviceReads) {
        this(context,transportToken,handler,gatt,report,trace,completion,transferRequest,transferConsent,serviceReads,false);
    }

    CurrentDialSlotReader(Context context,long transportToken,Handler handler,BluetoothGatt gatt,DiagnosticReport report,
            NeoGattTrace trace,Consumer<Boolean> completion,NeoTransferRequest transferRequest,
            BiConsumer<JSONObject,Consumer<Boolean>> transferConsent,boolean serviceReads,boolean automaticCollection) {
        this.automaticCollection=automaticCollection;
        this.servicePlan=serviceReads?new NeoServiceReadPlan():null;
        this.context = context;
        this.transportToken = transportToken;
        this.handler = handler;
        this.gatt = gatt;
        this.report = report;
        this.trace = trace;
        this.completion = completion;
        this.transferRequest = transferRequest;
        this.transferConsent = transferConsent;
    }

    void start() {
        if (!canContinue()) {
            return;
        }
        if (automaticCollection && (!NeoHostInfo.STANDALONE.equals(context.getPackageName())
                || servicePlan != null || transferRequest != null)) {
            fail("automatic_configuration_rejected", null);
            return;
        }
        String profileMismatch = profileMismatch();
        if (profileMismatch != null) {
            skip(profileMismatch);
            return;
        }
        runGatt(() -> {
            String topologyMismatch = findTargets();
            if (topologyMismatch != null) {
                skip(topologyMismatch);
                return;
            }
            bondState = gatt.getDevice().getBondState();
            report.set("bond_state_at_start", bondState);
            if (bondState == BluetoothDevice.BOND_BONDING) {
                skip("bonding");
                return;
            }
            if (bondState != BluetoothDevice.BOND_NONE && bondState != BluetoothDevice.BOND_BONDED) {
                skip("unsupported_bond_state");
                return;
            }
            registerBondReceiver();
            enter(Step.PROFILE);
            if(weatherUnitOnly||oxygenOnly||heartOnly||sleepOnly){
                if(existingMtu<23||existingMtu>517){fail("invalid_existing_mtu",null);return;}
                negotiatedMtu=existingMtu;headerFlag=NeoReadProtocol.headerFlag(existingMtu);
                if(weatherUnitOnly)sequence=NeoReadProtocol.Sequence.weatherUnit(headerFlag);
                advance(()->readCcc(Step.READ_CCC));return;
            }
            if (automaticCollection) {
                report.set("automatic_exchanges", autoExchanges);
                markUnavailable(ACTIVITY_KEY, "not_required_for_catalog");
                for (NeoReadProtocol.Query query : NeoReadProtocol.Query.values()) {
                    if (query != NeoReadProtocol.Query.SLOT) markUnavailable(query.key, "not_required_for_catalog");
                }
                markUnavailable(OXYGEN_KEY, "not_required_for_catalog");
                markUnavailable(STRESS_KEY, "not_required_for_catalog");
                markUnavailable("dial_inventory", "not_required_for_catalog");
                markUnavailable(TRIAL_KEY, "not_required_for_catalog");
                advance(this::beginVendorReads);
                return;
            }
            markUnavailable("dial_inventory", "deferred_unconfirmed_on_firmware");
            markUnavailable("current_dial_inventory", "deferred_unconfirmed_on_firmware");
            inspectLegacyJournal();
            advance(() -> {
                enter(Step.ACTIVITY);
                if (!accept(Step.ACTIVITY, SystemClock.elapsedRealtimeNanos())) {
                    return;
                }
                boolean accepted = gatt.readCharacteristic(activity);
                traceRequest(ACTIVITY, accepted);
                if (!accepted) {
                    fail("activity_read_rejected", null);
                }
            });
        });
    }

    private void inspectLegacyJournal() {
        JSONObject legacy = new JSONObject();
        put(legacy, "automatic_restore", false);
        try (ThemeTrialJournal journal = ThemeTrialJournal.acquire(context)) {
            if (journal == null) {
                put(legacy, "status", "busy");
            } else {
                ThemeLayoutTrial.Snapshot pending = journal.read();
                put(legacy, "status", pending == null ? "clear" : "pending");
                if (pending != null) {
                    put(legacy, "matches_selected_device", pending.matchesDevice(
                            ThemeLayoutTrial.deviceIdentity(gatt.getDevice().getAddress())));
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            put(legacy, "status", "unreadable");
        }
        report.set("legacy_layout_recovery", legacy);
        report.set(TRIAL_KEY, row("skipped", "diagnostic_reads_only", null));
    }

    private String profileMismatch() {
        JSONObject device = report.data().optJSONObject("device");
        String name = device == null ? "" : device.optString("advertised_name");
        JSONObject model = report.read(DiagnosticReport.Field.MODEL);
        String modelValue = model.optString("value");
        boolean exactModel = "WN01".equals(modelValue) || "TECNO WN01".equals(modelValue);
        boolean exactName = "TECNO Watch Neo".equals(name) || "WN01".equals(name);
        if (!(exactModel || exactName) || ("ok".equals(model.optString("status")) && !exactModel)) {
            return "model_not_supported";
        }
        if (!matchesField(DiagnosticReport.Field.MANUFACTURER, "MOYOUNG-V2")) {
            return "platform_not_supported";
        }
        if (!matchesField(DiagnosticReport.Field.FIRMWARE, "JLQFN707MXO1.3")) {
            return "firmware_not_supported";
        }
        if (!matchesField(DiagnosticReport.Field.SOFTWARE, "MOY-W6E2-2.0.8")) {
            return "software_not_supported";
        }
        return null;
    }

    private boolean matchesField(DiagnosticReport.Field field, String expected) {
        JSONObject row = report.read(field);
        return "ok".equals(row.optString("status")) && expected.equals(row.optString("value"));
    }

    private String findTargets() {
        BluetoothGattService profile = null;
        for (BluetoothGattService service : gatt.getServices()) {
            if (SERVICE.equals(service.getUuid())) {
                if (profile != null) {
                    return "ambiguous_slot_service";
                }
                profile = service;
            }
        }
        if (profile == null || profile.getType() != BluetoothGattService.SERVICE_TYPE_PRIMARY) {
            return "slot_service_not_supported";
        }
        for (BluetoothGattCharacteristic characteristic : profile.getCharacteristics()) {
            if (ACTIVITY.equals(characteristic.getUuid())) {
                if (activity != null) {
                    return "ambiguous_activity_characteristic";
                }
                activity = characteristic;
            } else if (COMMAND.equals(characteristic.getUuid())) {
                if (command != null) {
                    return "ambiguous_slot_command";
                }
                command = characteristic;
            } else if (RESPONSE.equals(characteristic.getUuid())) {
                if (response != null) {
                    return "ambiguous_slot_response";
                }
                response = characteristic;
            }
        }
        if (!automaticCollection && (activity == null || !hasProperty(activity, BluetoothGattCharacteristic.PROPERTY_READ))) {
            return "activity_characteristic_not_supported";
        }
        if (command == null || !hasProperty(command, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) {
            return "slot_command_not_supported";
        }
        if (response == null || !hasProperty(response, BluetoothGattCharacteristic.PROPERTY_NOTIFY)) {
            return "slot_response_not_supported";
        }
        for (BluetoothGattDescriptor descriptor : response.getDescriptors()) {
            if (CCC.equals(descriptor.getUuid())) {
                if (ccc != null) {
                    return "ambiguous_slot_ccc";
                }
                ccc = descriptor;
            }
        }
        if (ccc == null) {
            return "slot_ccc_missing";
        }
        // The V2 client retains Android's discovered write type rather than forcing a mode.
        writeType = command.getWriteType();
        if (writeType != BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                && !(writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                && hasProperty(command, BluetoothGattCharacteristic.PROPERTY_WRITE))) {
            return "slot_write_type_not_supported";
        }
        return null;
    }

    void activityRead(BluetoothGattCharacteristic characteristic, byte[] value, int status, long received,long receivedAt,String phoneZoneId) {
        if (!acceptSingle(Step.ACTIVITY, received) || !targetMatches(characteristic == activity)
                || !gattSucceeded("activity_read_error", ACTIVITY, status)) {
            return;
        }
        NeoReadProtocol.Activity decoded = NeoReadProtocol.decodeActivity(value);
        if (decoded == null) {
            // This characteristic contains activity data, so malformed content is represented by length only.
            trace.rejected(step.key, ACTIVITY, "malformed_activity_response", value, 0);
            fail("malformed_activity_response", null);
            return;
        }
        trace.add("rx", step.key, ACTIVITY, "ok", null, null);
        JSONObject row = row("ok", null, null);
        put(row, "steps", decoded.steps);
        put(row, "distance_raw", decoded.distanceRaw);
        put(row, "calories_raw", decoded.caloriesRaw);
        put(row, "time_raw", decoded.timeRaw);
        put(row, "raw_units", "unspecified");
        put(row, "received_at_ms", receivedAt);
        put(row, "phone_zone_id", phoneZoneId);
        report.set(ACTIVITY_KEY, row);
        if(!acceptServiceRead(ACTIVITY_KEY,true))return;
        beginVendorReads();
    }

    private void beginVendorReads() {
        activeKey = NeoReadProtocol.Query.SLOT.key;
        report.phase(activeKey);
        advance(() -> {
            enter(Step.MTU);
            boolean accepted = gatt.requestMtu(512);
            traceRequest(null, accepted);
            if (!accepted) {
                fail("mtu_request_rejected", null);
            }
        });
    }

    void mtuChanged(int mtu, int status, long received) {
        if (!acceptSingle(Step.MTU, received) || !gattSucceeded("mtu_error", null, status)) {
            return;
        }
        if (mtu < 23 || mtu > 517) {
            trace.add("rx", step.key, null, "malformed", null, null);
            fail("invalid_mtu", null);
            return;
        }
        trace.add("rx", step.key, null, "ok", null, null);
        negotiatedMtu = mtu;
        headerFlag = NeoReadProtocol.headerFlag(mtu);
        report.set("negotiated_mtu", mtu);
        if (automaticCollection && headerFlag != 0x20) {
            fail("catalog_header_not_supported", null);
            return;
        }
        sequence = new NeoReadProtocol.Sequence(headerFlag);
        advance(() -> readCcc(Step.READ_CCC));
    }

    void descriptorRead(BluetoothGattDescriptor descriptor, int status, byte[] value, long received) {
        if (!acceptDescriptorRead(received) || !targetMatches(descriptor == ccc)
                || !gattSucceeded("ccc_read_error", CCC, status)) {
            return;
        }
        trace.add("rx", step.key, CCC, "ok", null, null);
        if (step == Step.READ_CCC) {
            cccInitiallyEnabled = Arrays.equals(NOTIFICATIONS_ON, value);
            if (!cccInitiallyEnabled && !Arrays.equals(NOTIFICATIONS_OFF, value)) {
                trace.rejected(step.key, CCC, "unexpected_ccc_value", value, 2);
                fail("unexpected_ccc_value", null);
            } else {
                report.set("ccc_initial_hex", cccInitiallyEnabled ? "0100" : "0000");
                recordRestoration("not_changed");
                advance(this::subscribeLocally);
            }
        } else if (step == Step.VERIFY_ENABLED) {
            if (Arrays.equals(NOTIFICATIONS_ON, value)) {
                report.set("ccc_enabled_hex", "0100");
                advance(this::sendCommand);
            } else {
                trace.rejected(step.key, CCC, "ccc_enable_readback_mismatch", value, 2);
                fail("ccc_enable_readback_mismatch", null);
            }
        } else if (Arrays.equals((servicePlan!=null||weatherUnitOnly||oxygenOnly||heartOnly||sleepOnly)&&cccInitiallyEnabled?NOTIFICATIONS_ON:NOTIFICATIONS_OFF, value)) {
            report.set("ccc_restored_hex", cccInitiallyEnabled?"0100":"0000");
            recordRestoration("verified");
            advance(this::unsubscribeLocally);
        } else {
            trace.rejected(step.key, CCC, "ccc_restore_readback_mismatch", value, 2);
            fail("ccc_restore_readback_mismatch", null);
        }
    }

    void descriptorWritten(BluetoothGattDescriptor descriptor, int status, long received) {
        if (!acceptSingle(step == Step.ENABLE_CCC ? Step.ENABLE_CCC : Step.RESTORE_CCC, received)
                || !targetMatches(descriptor == ccc) || !gattSucceeded("ccc_write_error", CCC, status)) {
            return;
        }
        trace.add("rx", step.key, CCC, "ok", null, null);
        Step verify = step == Step.ENABLE_CCC ? Step.VERIFY_ENABLED : Step.VERIFY_RESTORED;
        advance(() -> readCcc(verify));
    }

    void characteristicWritten(BluetoothGattCharacteristic characteristic, int status, long received) {
        if (automaticCollection && autoExchange != null) {
            JSONArray callbacks=autoExchange.optJSONArray("write_callbacks");
            if(callbacks.length()<8) {
                JSONObject callback=new JSONObject();
                put(callback,"at_nanos",received);
                put(callback,"channel",characteristic==null?"null":characteristic.getUuid().toString());
                put(callback,"android_status",status);
                put(callback,"fragments_already_received",autoFragments);
                callbacks.put(callback);
            }
            put(autoExchange, "write_callback_at_nanos", received);
            put(autoExchange, "write_callback_android_status", status);
            put(autoExchange, "duplicate_write_callback", autoWriteCallback);
            autoWriteCallback = true;
            if (!autoCheckpoint()) return;
        }
        if (step == Step.SELECT_SLOT) {
            if (!acceptSingle(Step.SELECT_SLOT, received) || !targetMatches(characteristic == command)) return;
            JSONObject detail = new JSONObject();
            put(detail, "android_status", status);
            if (!recordTransfer("slot_select_write_callback", detail)
                    || !gattSucceeded("slot_select_write_failed", COMMAND, status)) return;
            trace.add("rx", operation() + "_write", COMMAND, "ok", status, null);
            advance(this::verifySelectedPhotoDial);
            return;
        }
        if (step == Step.TRANSFER) {
            if (!canContinue()) return;
            if (characteristic != command && characteristic != transferData) {
                fail("unexpected_transfer_write_target", status);
                return;
            }
            transfer.written(characteristic == transferData, status, received);
            return;
        }
        if (step == Step.SET_LAYOUT) {
            if (!acceptSingle(Step.SET_LAYOUT, received) || !targetMatches(characteristic == command)
                    || !gattSucceeded("photo_layout_set_failed", COMMAND, status)) return;
            recordTransfer("layout_write_callback", new JSONObject());
            advance(this::verifyInstalled);
            return;
        }
        if (!acceptVendorCallback(received) || !targetMatches(characteristic == command)
                || !gattSucceeded("vendor_write_error", COMMAND, status)) {
            return;
        }
        trace.add("rx", operation() + "_write", COMMAND, "ok", null, null);
        if (step == Step.FRAGMENTED) {
            fragmented.written(received);
            finishFragmentedWhenReady();
        } else {
            sequence.written(received);
            finishExchangeWhenReady();
        }
    }

    void notified(BluetoothGattCharacteristic characteristic, byte[] value, long received, int receivedBytes) {
        notified(characteristic,value,received,receivedBytes,System.currentTimeMillis(),java.time.ZoneId.systemDefault().getId());
    }

    void notified(BluetoothGattCharacteristic characteristic, byte[] value, long received, int receivedBytes,
            long receivedAt, String phoneZoneId) {
        notificationReceivedAt=receivedAt;notificationZoneId=phoneZoneId;
        if (automaticCollection) {
            if (autoExchange != null) {
                JSONArray fragments = autoExchange.optJSONArray("fragments");
                if (autoFragments++ < 8) {
                    JSONObject fragment = new JSONObject();
                    put(fragment, "received_at_nanos", received);
                    put(fragment, "channel", characteristic == null ? "null" : characteristic.getUuid().toString());
                    put(fragment, "original_length", receivedBytes);
                    put(fragment, "write_callback_received", autoWriteCallback);
                    put(fragment, "write_callback_android_status", autoExchange.opt("write_callback_android_status"));
                    put(fragment, "prefix_hex", value == null ? "" : DialReadback.hex(Arrays.copyOf(value, Math.min(64,value.length))));
                    put(fragment, "truncated", receivedBytes > 64);
                    fragments.put(fragment);
                }
                put(autoExchange, "fragment_count", autoFragments);
                put(autoExchange, "fragments_omitted", Math.max(0, autoFragments - 8));
                if (!autoCheckpoint()) return;
            }
            if (receivedBytes > MAX_NOTIFICATION_BYTES) {
                fail("notification_limit", null);
                return;
            }
        }
        if (step == Step.SELECT_SLOT) {
            if (!accept(Step.SELECT_SLOT, received) || !targetMatches(characteristic == response)) return;
            JSONObject detail = new JSONObject();
            boolean exact = DialReadback.isPhotoDialSelectionObservation(value);
            put(detail, "notification_bytes", value == null ? 0 : value.length);
            int safePrefix = value != null && value.length >= 2
                    && value[0] == (byte) 0xFE && value[1] == (byte) 0xEA ? Math.min(value.length, 6) : 0;
            if (exact) put(detail, "frame_hex", DialReadback.hex(value));
            else if (safePrefix > 0) put(detail, "frame_prefix_hex", DialReadback.hex(Arrays.copyOf(value, safePrefix)));
            put(detail, "status", !exact ? "unexpected" : slotSelectNotificationReceived ? "duplicate" : "observation");
            if (exact) put(detail, "slot", 1);
            if (!recordTransfer("slot_select_notification", detail)) return;
            if (!exact || slotSelectNotificationReceived) {
                trace.rejected(operation() + "_notify", RESPONSE, "unexpected_slot_select_notification", value, safePrefix);
                fail(slotSelectNotificationReceived ? "duplicate_slot_select_notification"
                        : "unexpected_slot_select_notification", null);
                return;
            }
            slotSelectNotificationReceived = true;
            trace.add("rx", operation() + "_notify", RESPONSE, "observation", null, value);
            // This optional notification is only an observation, never an ACK or permission to upload.
            return;
        }
        if (step == Step.TRANSFER) {
            if (!canContinue() || !targetMatches(characteristic == response)) return;
            transfer.notified(value, receivedBytes);
            return;
        }
        if (characteristic != response) {
            targetMatches(false);
            return;
        }
        if (step != Step.EXCHANGE && step != Step.FRAGMENTED) {
            trace.rejected(operation() + "_notify", RESPONSE, "unexpected_callback", value,
                    value != null && value.length == NeoReadProtocol.RESPONSE_BYTES ? 6 : 0);
            fail("unexpected_callback", null);
            return;
        }
        if (!acceptVendorCallback(received)) {
            return;
        }
        if (step == Step.FRAGMENTED) {
            readFragment(value, received);
            return;
        }
        sequence.notified(value, received);
        String failure = sequence.failure();
        if (failure == null) {
            trace.add("rx", operation() + "_notify", RESPONSE, "ok", null, value);
        } else {
            trace.rejected(operation() + "_notify", RESPONSE, failure, value, 6);
        }
        finishExchangeWhenReady();
    }

    private void finishExchangeWhenReady() {
        if (sequence.failure() != null) {
            fail(sequence.failure(), null);
        } else if (sequence.ready()) {
            advance(() -> {
                int value = sequence.responseValue();
                if (!sequence.next(SystemClock.elapsedRealtimeNanos())) {
                    fail(sequence.failure(), null);
                    return;
                }
                JSONObject row = row("ok", null, null);
                put(row, "value", value);
                if (NeoReadProtocol.Query.SLOT.key.equals(activeKey)) {
                    put(row, "ccc_restore_status", cccRestoreStatus);
                }
                report.set(activeKey, row);
                if(weatherUnitOnly){
                    if(!sequence.finished()){fail("unexpected_weather_unit_sequence",null);return;}
                    finishSubscription();return;
                }
                if(servicePlan!=null&&!acceptServiceRead(activeKey,true))return;
                if (NeoReadProtocol.Query.SLOT.key.equals(activeKey)) {
                    if (servicePlan != null) {
                        sendDialRead(DialReadback.Query.CURRENT.key, DialReadback.Query.CURRENT, decoded -> {
                            report.set(DialReadback.Query.CURRENT.key, decoded);
                            if (!acceptServiceRead(DialReadback.Query.CURRENT.key, "ok".equals(decoded.optString("status")))) return;
                            sendPhoto();
                        });
                    } else sendPhoto();
                } else if (sequence.finished()) {
                    sendFragmented(OXYGEN_KEY, OxygenHistory.request(headerFlag), new OxygenHistory()::accept);
                } else {
                    sendCommand();
                }
            });
        }
    }

    private void readFragment(byte[] value, long received) {
        boolean hasHeader = value != null && value.length >= 2 && value[0] == (byte) 0xFE && value[1] == (byte) 0xEA;
        fragmented.notified(value, received);
        if (fragmented.failure() == null) {
            byte[] confirmed = dialReadback != null && fragmented.assembled() ? dialReadback.acceptedFrame()
                    : hasHeader ? Arrays.copyOf(value, Math.min(value.length, 6)) : null;
            trace.add("rx", operation() + "_notify", RESPONSE,
                    fragmented.assembled() ? "assembled" : "fragment", null, confirmed);
        } else {
            // Only keep the protocol prefix of a framed invalid response; continuation data is opaque.
            trace.rejected(operation() + "_notify", RESPONSE, fragmented.failure(), value, hasHeader ? 6 : 0);
        }
        finishFragmentedWhenReady();
    }

    private void finishFragmentedWhenReady() {
        if (fragmented.failure() != null) {
            fail(fragmented.failure(), null);
        } else if (fragmented.ready()) {
            advance(() -> {
                JSONObject decoded = fragmented.finish(SystemClock.elapsedRealtimeNanos());
                if (decoded == null) {
                    fail(fragmented.failure(), null);
                    return;
                }
                if (dialReadback != null) {
                    Consumer<JSONObject> completed = afterDialRead;
                    afterDialRead = null;
                    completed.accept(decoded);
                    return;
                }
                if ("skipped".equals(decoded.optString("status"))) {
                    optionalReadsSkipped = true;
                }
                if(heartOnly){
                    if(!"timing_heart_history".equals(activeKey)||!"ok".equals(decoded.optString("status"))){
                        fail("invalid_heart_history_result",null);return;
                    }
                    if(isolatedHeart.next(System.currentTimeMillis(),java.time.ZoneId.systemDefault())){
                        enter(Step.HISTORY_PACING);
                        handler.postDelayed(()->{
                            if(accept(Step.HISTORY_PACING,SystemClock.elapsedRealtimeNanos()))runGatt(this::sendCommand);
                        },160);
                    }else{
                        heartResult=isolatedHeart.result(System.currentTimeMillis(),java.time.ZoneId.systemDefault());
                        put(heartResult,"device_address",gatt.getDevice().getAddress());
                        recordHealthSummary(activeKey,heartResult);finishSubscription();
                    }
                    return;
                }
                if(sleepOnly){
                    if(!"sleep_history".equals(activeKey)||!"ok".equals(decoded.optString("status"))){
                        fail("invalid_sleep_history_result",null);return;
                    }
                    sleepResult=decoded;put(sleepResult,"device_address",gatt.getDevice().getAddress());
                    recordHealthSummary(activeKey,sleepResult);
                    finishSubscription();return;
                }
                if(oxygenOnly){
                    if(!OXYGEN_KEY.equals(activeKey)||!"ok".equals(decoded.optString("status"))
                            ||decoded.optJSONArray("records")==null||decoded.optJSONArray("records").length()==0){
                        fail("invalid_oxygen_history_result",null);return;
                    }
                    put(decoded,"request_hex",DialReadback.hex(OxygenHistory.request(headerFlag)));
                    put(decoded,"frame_hex",isolatedOxygen.frameHex());
                    put(decoded,"device_address",gatt.getDevice().getAddress());
                    oxygenResult=decoded;
                    recordHealthSummary(activeKey,oxygenResult);
                    finishSubscription();return;
                }
                report.set(activeKey, decoded);
                if (automaticCollection) {
                    if (!"ok".equals(decoded.optString("status"))) {
                        fail("catalog_optional_read_unavailable", null); return;
                    }
                    if (!autoComplete("ok", null, null)) return;
                }
                if(servicePlan!=null&&!acceptServiceRead(activeKey,"ok".equals(decoded.optString("status"))))return;
                if (STRESS_KEY.equals(activeKey)) {
                    finishSubscription();
                } else if (OXYGEN_KEY.equals(activeKey)) {
                    sendFragmented(STRESS_KEY, StressHistory.request(headerFlag), new StressHistory()::accept);
                } else if (++photoIndex < PHOTO_KEYS.length) {
                    sendPhoto();
                } else {
                    readDialSnapshot(0);
                }
            });
        }
    }

    private void readCcc(Step readStep) {
        enter(readStep);
        boolean accepted = gatt.readDescriptor(ccc);
        traceRequest(CCC, accepted);
        if (!accepted) {
            fail("ccc_read_rejected", null);
        }
    }

    private void subscribeLocally() {
        enter(Step.SUBSCRIBE_LOCAL);
        boolean accepted = gatt.setCharacteristicNotification(response, true);
        trace.add("local", step.key, RESPONSE, accepted ? "ok" : "request_rejected", null, null);
        if (!accepted) {
            fail("local_subscribe_rejected", null);
        } else if (cccInitiallyEnabled) {
            advance(this::sendCommand);
        } else {
            advance(() -> writeCcc(Step.ENABLE_CCC, NOTIFICATIONS_ON));
        }
    }

    @SuppressWarnings("deprecation")
    private void writeCcc(Step writeStep, byte[] value) {
        enter(writeStep);
        if (writeStep == Step.ENABLE_CCC) {
            recordRestoration("unverified");
            if (!report.persistCheckpoint()) {
                recordRestoration("not_changed");
                fail("checkpoint_persist_failed", null);
                return;
            }
        }
        if (!accept(writeStep, SystemClock.elapsedRealtimeNanos())) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            int status = gatt.writeDescriptor(ccc, value);
            trace.add("tx", step.key, CCC, status == BluetoothStatusCodes.SUCCESS ? "accepted" : "request_rejected",
                    status, null);
            if (status != BluetoothStatusCodes.SUCCESS) {
                fail("ccc_write_rejected", status);
            }
        } else if (!ccc.setValue(value)) {
            fail("ccc_value_rejected", null);
        } else {
            boolean accepted = gatt.writeDescriptor(ccc);
            traceRequest(CCC, accepted);
            if (!accepted) {
                fail("ccc_write_rejected", null);
            }
        }
    }

    private void sendCommand() {
        if(sleepOnly){
            sendFragmented("sleep_history",isolatedSleep.request(headerFlag,System.currentTimeMillis(),java.time.ZoneId.systemDefault()),
                    fragment->isolatedSleep.accept(fragment,notificationReceivedAt,notificationZoneId));
            return;
        }
        if(heartOnly){
            sendFragmented("timing_heart_history",isolatedHeart.request(headerFlag,System.currentTimeMillis(),java.time.ZoneId.systemDefault()),
                    fragment->isolatedHeart.accept(fragment,notificationReceivedAt,notificationZoneId));
            return;
        }
        if(oxygenOnly){
            isolatedOxygen=new OxygenHistory();
            sendFragmented(OXYGEN_KEY,OxygenHistory.request(headerFlag),
                    fragment->isolatedOxygen.accept(fragment,notificationReceivedAt,notificationZoneId));
            return;
        }
        if (automaticCollection) {
            sendDialRead(DialReadback.Query.CURRENT.key, DialReadback.Query.CURRENT, decoded -> {
                report.set(DialReadback.Query.CURRENT.key, decoded);
                if (!autoComplete("ok", null, null)) return;
                sendDialRead(DialReadback.Query.SLOT.key, DialReadback.Query.SLOT, slot -> {
                    report.set(DialReadback.Query.SLOT.key, slot);
                    if (!autoComplete("ok", null, null)) return;
                    sendPhoto();
                });
            });
            return;
        }
        activeKey = sequence.current().key;
        enter(Step.EXCHANGE);
        byte[] request = sequence.start(startedNanos, deadlineNanos);
        if (request == null) {
            fail(sequence.failure(), null);
            return;
        }
        writeCommand(request);
    }

    private void sendPhoto() {
        int subtype = PHOTO_SUBTYPES[photoIndex];
        sendFragmented(PHOTO_KEYS[photoIndex], PhotoDialQuery.request(headerFlag, subtype),
                new PhotoDialQuery(subtype)::accept);
    }

    private void sendFragmented(String key, byte[] request, Function<byte[], JSONObject> decoder) {
        dialReadback = null;
        startFragmented(key, request, decoder);
    }

    private void startFragmented(String key, byte[] request, Function<byte[], JSONObject> decoder) {
        activeKey = key;
        enter(Step.FRAGMENTED);
        fragmented = new NeoReadProtocol.FragmentExchange<>(startedNanos, deadlineNanos, decoder);
        writeCommand(request);
    }

    private void readDialSnapshot(int index) {
        if (index == DIAL_READS.length) {
            if(servicePlan!=null || automaticCollection)finishSubscription();
            else if (transferRequest != null) prepareTransfer(); else sendCommand();
            return;
        }
        DialReadback.Query query = DIAL_READS[index];
        sendDialRead(query.key, query, decoded -> {
            report.set(query.key, decoded);
            if (automaticCollection && !autoComplete("ok", null, null)) return;
            if(servicePlan!=null&&!acceptServiceRead(query.key,"ok".equals(decoded.optString("status"))))return;
            readDialSnapshot(index + 1);
        });
    }

    private void prepareTransfer() {
        activeKey = "photo_transfer";
        try {
            requireTransferBaseline(currentTransferSlot());
            captureTransferBaseline();
            if (headerFlag != 0x20) throw new IOException("transfer_mtu_header_not_supported");
            BluetoothGattService service = command.getService();
            UUID uuid = standardUuid(0xFEE6);
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                if (!uuid.equals(characteristic.getUuid())) continue;
                if (transferData != null) throw new IOException("ambiguous_transfer_characteristic");
                transferData = characteristic;
            }
            if (transferData == null || !hasProperty(transferData,
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) {
                throw new IOException("transfer_characteristic_not_supported");
            }
            transferData.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            if (NeoTransferJournal.hasPending(context)) throw new IOException("pending_transfer_requires_recovery");
            JSONObject description = transferRequest.description();
            put(description, "source_slot", originalTransferSlot());
            report.set("photo_transfer", row("awaiting_confirmation", null, null));
            enter(Step.TRANSFER_CONFIRM);
            handler.removeCallbacks(timeout);
            deadlineNanos = SystemClock.elapsedRealtimeNanos() + 120_000_000_000L;
            transferConsentDeadline = deadlineNanos;
            handler.postDelayed(timeout, 120_000);
            transferConsent.accept(description, accepted -> {
                if (!accept(Step.TRANSFER_CONFIRM, SystemClock.elapsedRealtimeNanos())) return;
                if (!accepted) {
                    report.set("photo_transfer", row("skipped", "transfer_owner_declined", null));
                    finishSubscription();
                    return;
                }
                advance(this::guardTransfer);
            });
        } catch (IOException | RuntimeException e) {
            fail(e.getMessage() == null ? "transfer_preflight_failed" : e.getMessage(), null);
        }
    }

    private int currentTransferSlot() {
        JSONObject slot = report.data().optJSONObject("current_dial_slot");
        return slot == null ? -1 : slot.optInt("value", -1);
    }

    private int originalTransferSlot() {
        return transferBaseline.optJSONObject("current_dial_slot").optInt("value", -1);
    }

    private void requireTransferBaseline(int expectedSlot) throws IOException {
        if (!NeoHostInfo.STANDALONE.equals(context.getPackageName())) throw new IOException("standalone_transfer_only");
        if (transferConsentDeadline != 0 && SystemClock.elapsedRealtimeNanos() >= transferConsentDeadline) {
            throw new IOException("transfer_consent_expired");
        }
        String identity = NeoTransferReceipt.deviceIdentitySha256(gatt.getDevice().getAddress());
        if (transferDeviceIdentity != null && !transferDeviceIdentity.equals(identity)) {
            throw new IOException("transfer_device_identity_changed");
        }
        JSONObject device = report.data().optJSONObject("device");
        JSONObject slot = report.data().optJSONObject("current_dial_slot");
        JSONObject layout = report.data().optJSONObject("watchface_layout");
        JSONObject photos = report.data().optJSONObject("photo_dial_details");
        if (device == null || !"TECNO Watch Neo".equals(device.optString("advertised_name"))
                || !matchesField(DiagnosticReport.Field.MANUFACTURER, "MOYOUNG-V2")
                || !matchesField(DiagnosticReport.Field.FIRMWARE, "JLQFN707MXO1.3")
                || !matchesField(DiagnosticReport.Field.SOFTWARE, "MOY-W6E2-2.0.8")
                || (expectedSlot != 1 && expectedSlot != 6)
                || slot == null || !"ok".equals(slot.optString("status")) || slot.optInt("value", -1) != expectedSlot
                || layout == null || !"ok".equals(layout.optString("status"))
                || photos == null || !"ok".equals(photos.optString("status"))) {
            throw new IOException("transfer_live_profile_or_snapshot_mismatch");
        }
        if (transferBaseline != null && (!transferBaseline.optJSONObject("watchface_layout")
                .optString("raw_payload_hex").equalsIgnoreCase(layout.optString("raw_payload_hex"))
                || !transferBaseline.optJSONObject("photo_dial_details").optString("raw_payload_hex")
                        .equalsIgnoreCase(photos.optString("raw_payload_hex")))) {
            throw new IOException("transfer_prewrite_snapshot_changed");
        }
        JSONObject api = report.data().optJSONObject("photo_api");
        JSONObject geometry = report.data().optJSONObject("photo_geometry");
        JSONObject capacity = report.data().optJSONObject("photo_capacity");
        if (api == null || api.optInt("api_version", -1) != 3 || api.optInt("support_type", -1) != 146
                || geometry == null || geometry.optInt("width_px") != 466 || geometry.optInt("height_px") != 466
                || geometry.optInt("thumb_width_px") != 280 || geometry.optInt("thumb_height_px") != 280
                || geometry.optInt("corner_radius_px") != 233 || geometry.optInt("thumb_corner_radius_px") != 233
                || capacity == null || !"ok".equals(capacity.optString("status"))
                || capacity.optLong("free_bytes", -1) < transferRequest.target.length
                || negotiatedMtu < 247 || headerFlag != 0x20) {
            throw new IOException("transfer_live_capacity_or_profile_mismatch");
        }
        JSONObject legacy = report.data().optJSONObject("legacy_layout_recovery");
        if (legacy == null || !"clear".equals(legacy.optString("status"))) {
            throw new IOException("legacy_layout_recovery_pending");
        }
        if (gatt.getDevice().getBondState() != bondState) throw new IOException("bond_state_changed");
        NeoTransferReceipt.validateUbg(transferRequest.target, transferRequest.photoId);
    }

    private void captureTransferBaseline() throws IOException {
        transferDeviceIdentity = NeoTransferReceipt.deviceIdentitySha256(gatt.getDevice().getAddress());
        JSONObject baseline = new JSONObject();
        for (String key : new String[]{"current_dial_slot", "watchface_layout", "photo_dial_details",
                "photo_api", "photo_geometry", "photo_capacity", "bond_state_at_start"}) {
            put(baseline, key, report.data().opt(key));
        }
        try {
            transferBaseline = new JSONObject(baseline.toString());
        } catch (org.json.JSONException e) {
            throw new IOException("transfer_snapshot_copy_failed", e);
        }
        report.set("transfer_prewrite_observation", transferBaseline);
    }

    private void guardTransfer() {
        sendDialRead("transfer_guard_slot", DialReadback.Query.SLOT, slot -> {
            if (slot.optInt("value", -1) != originalTransferSlot()) {
                fail("transfer_guard_slot_changed", null);
                return;
            }
            report.set("current_dial_slot", slot);
            sendDialRead("transfer_guard_layout", DialReadback.Query.LAYOUT, layout -> {
                report.set("watchface_layout", layout);
                sendDialRead("transfer_guard_photos", DialReadback.Query.PHOTOS, photos -> {
                    report.set("photo_dial_details", photos);
                    armTransfer();
                });
            });
        });
    }

    private void armTransfer() {
        try {
            requireTransferBaseline(originalTransferSlot());
            transferJournal = NeoTransferJournal.arm(context, transferBaseline, transferRequest.target,
                    transferRequest.layout, transferRequest.photoId,
                    NeoTransferReceipt.deviceIdentitySha256(gatt.getDevice().getAddress()));
            report.set("photo_transfer_journal", transferJournal.summary());
            if (!report.persistCheckpoint()) { fail("checkpoint_persist_failed", null); return; }
            if (originalTransferSlot() == 6) selectPhotoDial(); else startTransfer();
        } catch (IOException | RuntimeException e) {
            fail(e.getMessage() == null ? "transfer_arm_failed" : e.getMessage(), null);
        }
    }

    private void selectPhotoDial() throws IOException {
        activeKey = "slot_select";
        enter(Step.SELECT_SLOT);
        requireTransferBaseline(6);
        byte[] frame = DialReadback.selectPhotoDial(headerFlag);
        JSONObject detail = new JSONObject();
        put(detail, "frame_hex", DialReadback.hex(frame));
        put(detail, "source_slot", originalTransferSlot());
        put(detail, "slot", 1);
        if (!recordTransfer("before_slot_select", detail)) return;
        if (SystemClock.elapsedRealtimeNanos() >= transferConsentDeadline) {
            fail("transfer_consent_expired", null);
            return;
        }
        if (!accept(Step.SELECT_SLOT, SystemClock.elapsedRealtimeNanos())) return;
        int status = writeTransfer(command, frame);
        put(detail, "android_result", status);
        trace.add("tx", operation(), COMMAND, status == 0 ? "accepted" : "request_rejected", status, frame);
        if (!recordTransfer("slot_select_write_request", detail)) return;
        if (status != 0) fail("slot_select_write_rejected", status);
    }

    private void verifySelectedPhotoDial() {
        sendDialRead("slot_select_readback", DialReadback.Query.SLOT, slot -> {
            JSONObject detail = new JSONObject();
            put(detail, "frame_hex", DialReadback.hex(dialReadback.acceptedFrame()));
            put(detail, "status", slot.optString("status"));
            put(detail, "slot", slot.optInt("value", -1));
            if (!recordTransfer("slot_select_readback", detail)) return;
            if (slot.optInt("value", -1) != 1) { fail("slot_select_readback_mismatch", null); return; }
            report.set("current_dial_slot", slot);
            sendDialRead("slot_select_layout", DialReadback.Query.LAYOUT, layout -> {
                report.set("watchface_layout", layout);
                sendDialRead("slot_select_photos", DialReadback.Query.PHOTOS, photos -> {
                    report.set("photo_dial_details", photos);
                    startTransfer();
                });
            });
        });
    }

    private void startTransfer() {
        try {
            requireTransferBaseline(1);
            activeKey = "photo_transfer";
            enter(Step.TRANSFER);
            handler.removeCallbacks(timeout);
            deadlineNanos = SystemClock.elapsedRealtimeNanos() + 180_000_000_000L;
            handler.postDelayed(timeout, 180_000);
            transfer = new NeoPhotoTransfer(handler, new NeoPhotoTransfer.Transport() {
                public boolean valid() {
                    return canContinue() && gatt.getDevice().getBondState() == bondState
                            && command.getService() == transferData.getService();
                }
                public int writeControl(byte[] bytes) { return writeTransfer(command, bytes); }
                public int writeData(byte[] bytes) { return writeTransfer(transferData, bytes); }
            }, new NeoPhotoTransfer.Listener() {
                public void committed(JSONObject evidence) {
                    transferEvidence = evidence;
                    put(evidence, "status", "committed");
                    report.set("photo_transfer", evidence);
                    writeTransferredLayout();
                }
                public void failed(String reason) { fail(reason, null); }
            }, transferJournal, transferRequest.target, transferRequest.includeControlBytes);
            transfer.start();
        } catch (IOException | RuntimeException e) {
            fail(e.getMessage() == null ? "transfer_arm_failed" : e.getMessage(), null);
        }
    }

    @SuppressWarnings("deprecation")
    private int writeTransfer(BluetoothGattCharacteristic target, byte[] bytes) {
        if (!canContinue() || gatt.getDevice().getBondState() != bondState
                || command.getWriteType() != writeType
                || transferData != null && transferData.getWriteType() != BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                || target != command && target != transferData) return -1;
        // The first album write follows a journal fsync. Reject expired consent through the
        // transfer's normal failure path so it can log the rejection before closing its journal.
        if (step == Step.TRANSFER && !albumTransferStarted
                && SystemClock.elapsedRealtimeNanos() >= transferConsentDeadline) return -1;
        if (step == Step.TRANSFER) albumTransferStarted = true;
        int selectedType = target == command ? writeType : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return gatt.writeCharacteristic(target, bytes, selectedType);
        }
        target.setWriteType(selectedType);
        return target.setValue(bytes) && gatt.writeCharacteristic(target) ? 0 : -1;
    }

    private void writeTransferredLayout() {
        activeKey = "photo_install";
        enter(Step.SET_LAYOUT);
        byte[] frame = DialReadback.setter(headerFlag, transferRequest.layout);
        JSONObject detail = new JSONObject();
        put(detail, "frame_hex", DialReadback.hex(frame));
        if (!recordTransfer("before_layout_write", detail)) return;
        int status = writeTransfer(command, frame);
        put(detail, "android_result", status);
        recordTransfer("layout_write_request", detail);
        if (status != 0) fail("photo_layout_set_rejected", status);
    }

    private void verifyInstalled() {
        sendDialRead("transfer_post_layout", DialReadback.Query.LAYOUT, layout -> {
            if (!DialReadback.hex(transferRequest.layout).equalsIgnoreCase(layout.optString("raw_payload_hex"))) {
                fail("photo_layout_readback_mismatch", null);
                return;
            }
            report.set("watchface_layout", layout);
            sendDialRead("transfer_post_photos", DialReadback.Query.PHOTOS, photos -> {
                org.json.JSONArray ids = photos.optJSONArray("photo_ids");
                if (photos.optInt("photo_count", -1) != 1 || photos.optInt("pointer_flag", -1) != 0
                        || ids == null || ids.length() != 1 || ids.optLong(0, -1) != transferRequest.photoId) {
                    fail("photo_id_readback_mismatch", null);
                    return;
                }
                report.set("photo_dial_details", photos);
                sendDialRead("transfer_post_slot", DialReadback.Query.SLOT, slot -> {
                    if (slot.optInt("value", -1) != 1) { fail("photo_slot_readback_mismatch", null); return; }
                    report.set("current_dial_slot", slot);
                    JSONObject verified = new JSONObject();
                    put(verified, "status", "verified");
                    put(verified, "layout", layout);
                    put(verified, "photos", photos);
                    put(verified, "slot", slot);
                    put(verified, "transfer", transferEvidence);
                    try {
                        transferJournal.complete(verified);
                        report.set("photo_install", verified);
                        report.set("photo_transfer_journal", transferJournal.summary());
                        finishSubscription();
                    } catch (IOException e) {
                        fail("transfer_completion_save_failed", null);
                    }
                });
            });
        });
    }

    private boolean recordTransfer(String name, JSONObject detail) {
        try {
            transferJournal.append(name, detail);
            return true;
        } catch (IOException | RuntimeException e) {
            fail("transfer_journal_write_failed", null);
            return false;
        }
    }

    private void sendDialRead(String key, DialReadback.Query query, Consumer<JSONObject> completion) {
        dialReadback = new DialReadback(query, headerFlag);
        afterDialRead = completion;
        startFragmented(key, dialReadback.request(), dialReadback::accept);
    }

    private void finishSubscription() {
        activeKey = CLEANUP_KEY;
        if (cccInitiallyEnabled) {
            if(servicePlan!=null||weatherUnitOnly||oxygenOnly||heartOnly||sleepOnly)readCcc(Step.VERIFY_RESTORED);else unsubscribeLocally();
        } else {
            writeCcc(Step.RESTORE_CCC, NOTIFICATIONS_OFF);
        }
    }

    @SuppressWarnings("deprecation")
    private void writeCommand(byte[] request) {
        if (automaticCollection) {
            if (headerFlag != 0x20 || !automaticRequestAllowed(request)) {
                fail("catalog_request_rejected", null);
                return;
            }
            autoExchange = new JSONObject();
            autoFragments = 0;
            autoWriteCallback = false;
            put(autoExchange, "key", activeKey);
            put(autoExchange, "request_hex", DialReadback.hex(request));
            put(autoExchange, "status", "pending");
            put(autoExchange, "started_at_nanos", SystemClock.elapsedRealtimeNanos());
            put(autoExchange, "fragments", new JSONArray());
            put(autoExchange, "write_callbacks", new JSONArray());
            autoExchanges.put(autoExchange);
            if (!autoCheckpoint()) return;
        }
        // report.phase can persist a checkpoint synchronously; revalidate before the actual GATT write.
        if (!accept(step, SystemClock.elapsedRealtimeNanos())) {
            return;
        }
        if (command.getWriteType() != writeType) {
            fail("vendor_write_type_changed", null);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            int status = gatt.writeCharacteristic(command, request, writeType);
            boolean accepted = status == BluetoothStatusCodes.SUCCESS;
            if (automaticCollection) {
                put(autoExchange, "write_accepted", accepted);
                put(autoExchange, "write_acceptance_at_nanos", SystemClock.elapsedRealtimeNanos());
                put(autoExchange, "write_acceptance_android_status", status);
                if (!autoCheckpoint()) return;
            }
            trace.add("tx", operation(), COMMAND, accepted ? "accepted" : "request_rejected", status, request);
            if (!accepted) {
                fail("vendor_write_rejected", status);
            }
        } else {
            boolean accepted = command.setValue(request) && gatt.writeCharacteristic(command);
            if (automaticCollection) {
                put(autoExchange, "write_accepted", accepted);
                put(autoExchange, "write_acceptance_at_nanos", SystemClock.elapsedRealtimeNanos());
                if (!autoCheckpoint()) return;
            }
            trace.add("tx", operation(), COMMAND, accepted ? "accepted" : "request_rejected", null, request);
            if (!accepted) {
                fail("vendor_write_rejected", null);
            }
        }
    }

    private void unsubscribeLocally() {
        if (!canContinue()) {
            return;
        }
        enter(Step.UNSUBSCRIBE_LOCAL);
        boolean accepted = gatt.setCharacteristicNotification(response, false);
        trace.add("local", step.key, RESPONSE, accepted ? "ok" : "request_rejected", null, null);
        if (!accepted) {
            fail("local_unsubscribe_rejected", null);
        } else {
            advance(() -> conclude("ok", null, null, true));
        }
    }

    private void enter(Step next) {
        step = next;
        stepCallbackReceived = false;
        startedNanos = SystemClock.elapsedRealtimeNanos();
        deadlineNanos = startedNanos + STEP_MS * 1_000_000;
        handler.removeCallbacks(timeout);
        handler.postDelayed(timeout, STEP_MS);
        if (next == Step.ACTIVITY || next == Step.EXCHANGE || next == Step.FRAGMENTED) {
            report.phase(activeKey);
        }
    }

    // Drain events already posted on the BLE callback path before issuing another GATT operation.
    private void advance(Runnable action) {
        Step expected = step;
        handler.post(() -> {
            if (accept(expected, SystemClock.elapsedRealtimeNanos())) {
                runGatt(action);
            }
        });
    }

    private boolean acceptDescriptorRead(long received) {
        if (step == Step.READ_CCC || step == Step.VERIFY_ENABLED) {
            return acceptSingle(step, received);
        }
        return acceptSingle(Step.VERIFY_RESTORED, received);
    }

    private boolean acceptSingle(Step expected, long received) {
        if (!accept(expected, received)) {
            return false;
        }
        if (stepCallbackReceived) {
            fail("duplicate_callback", null);
            return false;
        }
        stepCallbackReceived = true;
        return true;
    }

    private boolean acceptVendorCallback(long received) {
        return accept(step == Step.FRAGMENTED ? Step.FRAGMENTED : Step.EXCHANGE, received);
    }

    private boolean accept(Step expected, long received) {
        if (!canContinue()) {
            return false;
        }
        if (SystemClock.elapsedRealtimeNanos() >= deadlineNanos || received >= deadlineNanos) {
            fail("timeout", null);
            return false;
        }
        if (step != expected || received < startedNanos) {
            fail("unexpected_callback", null);
            return false;
        }
        runGatt(() -> {
            if (gatt.getDevice().getBondState() != bondState) {
                fail("bond_state_changed", null);
            }
        });
        return !finished;
    }

    private boolean canContinue() {
        if (!finished && !BleTransportLease.ownsNeo(transportToken)) {
            fail("transport_ownership_lost", null);
            return false;
        }
        if (finished) {
            return false;
        }
        if (report.checkpointFailed()) {
            fail("checkpoint_persist_failed", null);
            return false;
        }
        return true;
    }

    private boolean targetMatches(boolean matches) {
        if (!matches) {
            fail("unexpected_callback_target", null);
        }
        return matches;
    }

    private boolean gattSucceeded(String reason, UUID uuid, int status) {
        if (status == BluetoothGatt.GATT_SUCCESS) {
            return true;
        }
        trace.add("rx", operation(), uuid, "gatt_error", status, null);
        fail(reason, status);
        return false;
    }

    private void traceRequest(UUID uuid, boolean accepted) {
        trace.add("tx", operation(), uuid, accepted ? "accepted" : "request_rejected", null, null);
    }

    private String operation() {
        return step == Step.EXCHANGE || step == Step.FRAGMENTED ? activeKey : step.key;
    }

    private void runGatt(Runnable action) {
        try {
            action.run();
        } catch (SecurityException e) {
            fail("permission_required", null);
        } catch (RuntimeException e) {
            fail("gatt_error", null);
        }
    }

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context ignored, Intent intent) {
            BluetoothDevice device = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class)
                    : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (!finished && BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())
                    && gatt.getDevice().equals(device)
                    && (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) != bondState
                    || intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR) != bondState)) {
                fail("bond_state_changed", null);
            }
        }
    };

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerBondReceiver() {
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android delivers this protected broadcast from the Bluetooth process.
            context.registerReceiver(bondReceiver, filter, null, handler, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(bondReceiver, filter, null, handler);
        }
        bondReceiverRegistered = true;
    }

    private void recordRestoration(String status) {
        cccRestoreStatus = status;
        JSONObject observedSlot = report.data().optJSONObject(NeoReadProtocol.Query.SLOT.key);
        if (observedSlot != null) {
            put(observedSlot, "ccc_restore_status", status);
        }
        report.set("ccc_restore_status", status);
    }

    private JSONObject row(String status, String reason, Integer androidStatus) {
        JSONObject row = new JSONObject();
        put(row, "status", status);
        put(row, "stage", step.key);
        put(row, "reason", reason);
        put(row, "android_status", androidStatus);
        return row;
    }

    private void markUnavailable(String key, String reason) {
        if (!report.data().has(key)) {
            report.set(key, row("skipped", reason, null));
        }
    }

    void interrupt(String reason, Integer androidStatus) {
        conclude("error", reason, androidStatus, false);
    }

    private void skip(String reason) {
        conclude("skipped", reason, null, true);
    }

    private void fail(String reason, Integer androidStatus) {
        conclude("error", reason == null ? "unexpected_state" : reason, androidStatus, true);
    }

    private boolean acceptServiceRead(String key,boolean valid){
        if(servicePlan==null)return true;
        servicePlan.completed(key,valid);
        if(servicePlan.failed()){fail("service_read_plan_failed",null);return false;}
        return true;
    }

    private void conclude(String status, String reason, Integer androidStatus, boolean notifySession) {
        if (finished) {
            return;
        }
        finished = true;
        timedOut="timeout".equals(reason);
        if (automaticCollection) {
            autoComplete("pending".equals(autoExchange == null ? "" : autoExchange.optString("status")) ? "error" : status,
                    reason, androidStatus);
            if (reason != null && !report.data().has("first_failure")) {
                JSONObject failure = row("error", reason, androidStatus);
                put(failure, "key", activeKey);
                put(failure, "received_at_nanos", SystemClock.elapsedRealtimeNanos());
                if (autoExchange != null) {
                    try { put(failure, "exchange", new JSONObject(autoExchange.toString())); }
                    catch (org.json.JSONException ignored) { /* JSONObject was produced locally. */ }
                }
                report.set("first_failure", failure);
            }
            markUnavailable(DialReadback.Query.CURRENT.key, reason == null ? "not_run" : reason);
            if (!CLEANUP_KEY.equals(activeKey)) markUnavailable(CLEANUP_KEY, reason == null ? "not_run" : reason);
        }
        if (transferRequest != null && reason != null) {
            JSONObject failedTransfer = transfer == null ? new JSONObject() : transfer.evidence();
            put(failedTransfer, "status", status);
            put(failedTransfer, "reason", reason);
            put(failedTransfer, "stage", operation());
            report.set("photo_transfer", failedTransfer);
            if (transferEvidence != null) report.set("photo_install", row(status, reason, androidStatus));
        }
        if (transfer != null && transfer.running()) transfer.stop(reason == null ? "session_finished" : reason);
        if (transferJournal != null) {
            report.set("photo_transfer_journal", transferJournal.summary());
            transferJournal.close();
        }
        handler.removeCallbacks(timeout);
        if (sequence != null && reason != null) {
            sequence.stop(reason);
        }
        JSONObject outcome = row(status, reason, androidStatus);
        if (NeoReadProtocol.Query.SLOT.key.equals(activeKey)) {
            put(outcome, "ccc_restore_status", cccRestoreStatus);
        }
        if (step == Step.EXCHANGE && sequence.responseValue() >= 0 && "error".equals(status)) {
            put(outcome, "partial_value", sequence.responseValue());
        }
        if (!report.data().has(activeKey)) {
            report.set(activeKey, outcome);
        }
        String unavailable = step == Step.PROFILE ? reason : "prior_step_stopped";
        markUnavailable(ACTIVITY_KEY, unavailable);
        for (NeoReadProtocol.Query query : NeoReadProtocol.Query.values()) {
            markUnavailable(query.key, unavailable);
        }
        for (String photo : PHOTO_KEYS) {
            markUnavailable(photo, unavailable);
        }
        markUnavailable(OXYGEN_KEY, unavailable);
        markUnavailable(STRESS_KEY, unavailable);
        for (DialReadback.Query query : DIAL_READS) {
            markUnavailable(query.key, unavailable);
        }
        markUnavailable(TRIAL_KEY, unavailable);
        if (bondReceiverRegistered) {
            try {
                context.unregisterReceiver(bondReceiver);
            } catch (RuntimeException e) {
                report.set("bond_monitor_cleanup_error", true);
            }
        }
        trace.add("local", operation(), null, status, androidStatus, null);
        if(servicePlan!=null){servicePlan.completed(CLEANUP_KEY,"ok".equals(status)&&"verified".equals(cccRestoreStatus));}
        if (notifySession) {
            boolean ok=(servicePlan==null||servicePlan.ready())&&(!(weatherUnitOnly||oxygenOnly||heartOnly||sleepOnly)||"verified".equals(cccRestoreStatus))&&"ok".equals(status) && !optionalReadsSkipped;
            if(sleepOnly&&ok){
                try{ok=isolatedSleep.result(System.currentTimeMillis(),java.time.ZoneId.systemDefault())!=null;}
                catch(IllegalArgumentException e){ok=false;}
            }
            if(heartOnly&&ok){
                try{isolatedHeart.validateContext(System.currentTimeMillis(),java.time.ZoneId.systemDefault());}
                catch(IllegalArgumentException e){ok=false;}
            }
            if(oxygenOnly&&ok&&oxygenResult!=null)put(oxygenResult,"ccc_restore_status",cccRestoreStatus);
            if(heartOnly&&ok&&heartResult!=null)put(heartResult,"ccc_restore_status",cccRestoreStatus);
            if(sleepOnly&&ok&&sleepResult!=null)put(sleepResult,"ccc_restore_status",cccRestoreStatus);
            completion.accept(ok);
        }
    }

    // Ordinary diagnostics retain only operation metadata; health rows/wire frames stay in the private receipt.
    private void recordHealthSummary(String key,JSONObject result){
        JSONObject summary=new JSONObject();
        put(summary,"status",result.optString("status"));put(summary,"count",result.optInt("count"));
        put(summary,"frame_sha256",result.optString("frame_sha256"));
        if(result.has("frame_bytes"))put(summary,"frame_bytes",result.optInt("frame_bytes"));
        report.set(key,summary);
    }

    private boolean automaticRequestAllowed(byte[] request) {
        String hex = DialReadback.hex(request);
        return "FEEA2006B410".equals(hex) || "FEEA200529".equals(hex)
                || "FEEA2007B42602".equals(hex) || "FEEA2007B42600".equals(hex)
                || "FEEA2007B42601".equals(hex) || "FEEA2007B42604".equals(hex)
                || "FEEA2007B42605".equals(hex);
    }

    private boolean autoCheckpoint() {
        if (report.persistCheckpoint()) return true;
        fail("checkpoint_persist_failed", null);
        return false;
    }

    private boolean autoComplete(String status, String reason, Integer androidStatus) {
        if (autoExchange == null || !"pending".equals(autoExchange.optString("status"))) return true;
        put(autoExchange, "status", status);
        put(autoExchange, "reason", reason);
        put(autoExchange, "android_status", androidStatus);
        put(autoExchange, "finished_at_nanos", SystemClock.elapsedRealtimeNanos());
        if (finished) return report.persistCheckpoint();
        return autoCheckpoint();
    }

    private static boolean hasProperty(BluetoothGattCharacteristic characteristic, int property) {
        return (characteristic.getProperties() & property) != 0;
    }

    private static UUID standardUuid(int shortId) {
        return new UUID(((long) shortId << 32) | 0x1000L, 0x800000805f9b34fbL);
    }
}
