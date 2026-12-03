package app.chasovoy.neodiag;

import android.Manifest;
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
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.SparseArray;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static app.chasovoy.neodiag.DiagnosticReport.put;

// All state transitions run on this attempt's main-thread handler. Each Bluetooth call is
// authorized by the phase, and completion invalidates the phase before releasing Android objects.
@SuppressLint("MissingPermission")
final class NeoGattSession {
    private static final String NEO_NAME = "TECNO Watch Neo";
    private static final String NEO_MODEL = "WN01";
    private static final long SCAN_MS = 15_000;
    private static final long CONNECT_MS = 12_000;
    private static final long DISCOVERY_MS = 10_000;
    private static final long READ_MS = 5_000;
    private static final long CURRENT_DIAL_MS = 145_000;
    private static final int MAX_CANDIDATES = 24;
    private static final int MAX_ADVERTISED_ITEMS = 32;
    private static final int MAX_SERVICES = 64;
    private static final int MAX_CHARACTERISTICS = 256;
    private static final int MAX_DESCRIPTORS = 512;
    private static final int MAX_TEXT_BYTES = 128;
    private static final Pattern OTHER_MODEL = Pattern.compile(
            "\\b(?:GT(?:[ -]?\\d+)?|WN(?!01\\b)\\d+|TECNO WATCH (?!(?:NEO|DFU)\\b)[A-Z0-9][A-Z0-9-]*)\\b");

    interface Listener {
        void onStatus(int message, Object... args);
        void onCandidates(List<Candidate> candidates);
        void onFinished(NeoGattSession source, DiagnosticReport report, int message);
        default void onReady(DiagnosticReport report) {}
        default void onActivity(DiagnosticReport report) {}
        default void onTransferPrepared(JSONObject description, Consumer<Boolean> consent) { consent.accept(false); }
    }

    static final class Candidate {
        final String name;
        final int rssi;
        private final BluetoothDevice device;
        private final String address;
        private final JSONArray serviceUuids;
        private final JSONArray companyIds;

        private Candidate(String name, int rssi, BluetoothDevice device, String address,
                JSONArray serviceUuids, JSONArray companyIds) {
            this.name = name;
            this.rssi = rssi;
            this.device = device;
            this.address = address;
            this.serviceUuids = serviceUuids;
            this.companyIds = companyIds;
        }

        String addressSuffix() {
            return address.substring(address.length() - 8);
        }

        String addressForCapture() {
            return address;
        }

        JSONObject reportData() {
            JSONObject selected = new JSONObject();
            put(selected, "advertised_name", name);
            put(selected, "rssi_dbm", rssi);
            put(selected, "advertised_service_uuids", serviceUuids);
            put(selected, "advertised_company_ids", companyIds);
            return selected;
        }
    }

    private enum Phase {
        NEW("new"), PERMISSION("permission"), SCANNING("scan"),
        CONNECTING("connect"), DISCOVERING("discover"), READING("read"),
        CURRENT_DIAL("current_dial"), READY_IDLE("ready_idle"), NOTIFICATION_WRITE("notification_write"), TIME_SYNC_WRITE("time_sync_write"), ACTIVITY_REFRESH("activity_refresh"), WEATHER_UNIT_READ("weather_unit_read"), OXYGEN_READ("oxygen_read"), HEART_HISTORY_READ("heart_history_read"), SLEEP_HISTORY_READ("sleep_history_read"), WEATHER_WRITE("weather_write"), WEATHER_PACING("weather_pacing"), FINISHED("finished");

        final String key;

        Phase(String key) {
            this.key = key;
        }
    }

    private final boolean serviceReads;
    private final boolean automaticCollection;
    private final boolean automaticConfigurationValid;
    private final Context context;
    private final Listener listener;
    private final DiagnosticReport report;
    private final NeoGattTrace gattTrace;
    private final long transportToken;
    private final NeoTransferRequest transferRequest;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, Candidate> candidates = new LinkedHashMap<>();
    private final Map<DiagnosticReport.Field, BluetoothGattCharacteristic> targets =
            new EnumMap<>(DiagnosticReport.Field.class);
    private final DiagnosticReport.Field[] fields = DiagnosticReport.Field.values();
    private Phase phase = Phase.NEW;
    private String stage = phase.key;
    private long phaseStartedNanos;
    private long phaseDeadline;
    private long scanStartedNanos;
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private BluetoothGatt gatt;
    private DiagnosticReport.Field pendingField;
    private int nextField;
    private CurrentDialSlotReader currentDialReader;
    private int negotiatedMtu=23;
    private Consumer<Integer> weatherUnitCompletion;
    private Consumer<JSONObject> oxygenCompletion;
    private Consumer<JSONObject> heartHistoryCompletion;
    private Consumer<JSONObject> sleepHistoryCompletion;
    private NeoSession.WeatherRequest weatherRequest;
    private NeoSession.WeatherBatch weatherBatch;
    private java.util.function.BooleanSupplier weatherAuthorization;
    private Consumer<Boolean> weatherCompletion;
    private BluetoothGatt weatherGatt;
    private String weatherAddress;
    private BluetoothGattCharacteristic commandTarget;
    private int commandWriteType,commandOffset,commandFragmentLength;
    private byte[] commandFrame;
    private String commandAddress;
    private Consumer<Boolean> commandCompletion;
    private boolean commandAttempted;
    private Phase commandWritePhase=Phase.NOTIFICATION_WRITE;
    private BluetoothGattCharacteristic activityRefreshTarget;
    private String activityRefreshAddress;

    NeoGattSession(Context context, long transportToken, Listener listener, NeoTransferRequest transferRequest) {
        this(context,transportToken,listener,transferRequest,false);
    }

    NeoGattSession(Context context,long transportToken,Listener listener,NeoTransferRequest transferRequest,boolean serviceReads){
        this(context, transportToken, listener, transferRequest, serviceReads, false);
    }

    NeoGattSession(Context context,long transportToken,Listener listener,NeoTransferRequest transferRequest,
            boolean serviceReads, boolean automaticCollection){
        this.serviceReads=serviceReads;
        this.automaticCollection=automaticCollection;
        this.automaticConfigurationValid=!automaticCollection || (NeoHostInfo.STANDALONE.equals(context.getPackageName())
                && !serviceReads && transferRequest == null);
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.transportToken = transportToken;
        this.transferRequest = NeoHostInfo.STANDALONE.equals(context.getPackageName()) ? transferRequest : null;
        report = new DiagnosticReport(this.context);
        gattTrace = new NeoGattTrace(report);
        if (automaticCollection) {
            report.set("run_mode", "automatic_catalog_collection");
            for (String key : new String[]{"activity_snapshot","steps_history","sleep","heart_rate","spo2","stress",
                    "workouts","time","time_format","weather","weather_unit","wrist_raise","background_heart_rate",
                    "notifications","calls","read_alarms"}) {
                report.scenario(key,"skipped","not_required_for_catalog",null);
            }
        }
    }

    DiagnosticReport report() {
        return report;
    }

    static String[] permissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    static boolean hasPermissions(Context context) {
        for (String permission : permissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    void awaitPermission() {
        if (phase == Phase.NEW) {
            phase = Phase.PERMISSION;
            stage = phase.key;
            report.phase(stage);
            if (!stopIfCheckpointFailed()) {
                listener.onStatus(R.string.state_permission);
            }
        }
    }

    boolean awaitingPermission() {
        return phase == Phase.PERMISSION;
    }

    void permissionDenied() {
        if (phase == Phase.PERMISSION) {
            finish("permission_denied", R.string.end_permission_denied, null);
        }
    }

    void startScan() {
        if (!automaticConfigurationValid) {
            finish("automatic_configuration_rejected", R.string.end_unexpected, null);
            return;
        }
        if (!BleTransportLease.ownsNeo(transportToken)) {
            finish("transport_ownership_lost", R.string.end_unexpected, null);
            return;
        }
        if (phase != Phase.NEW && phase != Phase.PERMISSION) {
            return;
        }
        if (!hasPermissions(context)) {
            finish("permission_required", R.string.end_permission_required, null);
            return;
        }
        if (!context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            finish("bluetooth_unavailable", R.string.end_bluetooth_unavailable, null);
            return;
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            finish("bluetooth_unavailable", R.string.end_bluetooth_unavailable, null);
            return;
        }
        try {
            if (!adapter.isEnabled()) {
                finish("bluetooth_off", R.string.end_bluetooth_off, null);
                return;
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && !legacyLocationEnabled()) {
                finish("location_off", R.string.end_location_off, null);
                return;
            }
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                finish("bluetooth_unavailable", R.string.end_bluetooth_unavailable, null);
                return;
            }
            ScanCallback callback = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    handleScanResult(this, result);
                }

                @Override
                public void onScanFailed(int errorCode) {
                    if (phase == Phase.SCANNING && this == scanCallback) {
                        finish("scan_failed", R.string.end_scan_failed, errorCode);
                    }
                }
            };
            scanCallback = callback;
            scanStartedNanos = SystemClock.elapsedRealtimeNanos();
            if (!startPhase(Phase.SCANNING, SCAN_MS, R.string.state_scan)) {
                return;
            }
            scanner.startScan(Arrays.asList(new ScanFilter.Builder().setDeviceName(NEO_NAME).build(),
                            new ScanFilter.Builder().setDeviceName(NEO_MODEL).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    callback);
        } catch (SecurityException e) {
            finish("permission_required", R.string.end_permission_required, null);
        } catch (RuntimeException e) {
            finish("scan_failed", R.string.end_scan_failed, null);
        }
    }

    @SuppressWarnings("deprecation")
    private boolean legacyLocationEnabled() {
        LocationManager location = context.getSystemService(LocationManager.class);
        if (location == null) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return location.isLocationEnabled();
        }
        return location.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void handleScanResult(ScanCallback source, ScanResult result) {
        if (phase != Phase.SCANNING || source != scanCallback || result == null) {
            return;
        }
        if (SystemClock.elapsedRealtime() >= phaseDeadline) {
            endScan();
            return;
        }
        long seen = result.getTimestampNanos();
        if (seen < scanStartedNanos || seen > SystemClock.elapsedRealtimeNanos()) {
            return;
        }
        ScanRecord record = result.getScanRecord();
        String name = record == null ? null : record.getDeviceName();
        if (!NEO_NAME.equals(name) && !NEO_MODEL.equals(name)) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        if (device == null || !BluetoothAdapter.checkBluetoothAddress(device.getAddress())) {
            finish("malformed", R.string.end_malformed, null);
            return;
        }
        String address = device.getAddress();
        List<ParcelUuid> services = record.getServiceUuids();
        SparseArray<byte[]> manufacturers = record.getManufacturerSpecificData();
        if ((!candidates.containsKey(address) && candidates.size() >= MAX_CANDIDATES)
                || (services != null && services.size() > MAX_ADVERTISED_ITEMS)
                || (manufacturers != null && manufacturers.size() > MAX_ADVERTISED_ITEMS)) {
            finish("limit_reached", R.string.end_limit, null);
            return;
        }
        JSONArray serviceUuids = new JSONArray();
        if (services != null) {
            for (ParcelUuid uuid : services) {
                if (uuid == null) {
                    finish("malformed", R.string.end_malformed, null);
                    return;
                }
                serviceUuids.put(uuid.toString());
            }
        }
        JSONArray companyIds = new JSONArray();
        if (manufacturers != null) {
            for (int i = 0; i < manufacturers.size(); i++) {
                companyIds.put(manufacturers.keyAt(i));
            }
        }
        candidates.put(address, new Candidate(name, result.getRssi(), device, address, serviceUuids, companyIds));
        report.set("scan_match_count", candidates.size());
        stopIfCheckpointFailed();
    }

    private void endScan() {
        if (phase != Phase.SCANNING) {
            return;
        }
        if (!stopScan()) {
            finish("scan_failed", R.string.end_scan_failed, null);
        } else if (candidates.isEmpty()) {
            finish("no_matches", R.string.end_no_matches, null);
        } else {
            Candidate choice = NeoReadProtocol.onlyCandidate(candidates.values());
            if (choice == null) {
                finish("multiple_matches", R.string.end_multiple_matches, null);
                return;
            }
            select(choice);
        }
    }

    void connectSelected(BluetoothDevice device,String advertisedName,int rssi){
        if (!automaticConfigurationValid) {
            finish("automatic_configuration_rejected", R.string.end_unexpected, null); return;
        }
        if(phase!=Phase.NEW||!serviceReads)return;
        if(!BleTransportLease.ownsNeo(transportToken)||device==null
                ||(!NEO_NAME.equals(advertisedName)&&!NEO_MODEL.equals(advertisedName))
                ||!BluetoothAdapter.checkBluetoothAddress(device.getAddress())){
            finish("malformed",R.string.end_malformed,null);return;
        }
        Candidate selected=new Candidate(advertisedName,rssi,device,device.getAddress(),new JSONArray(),new JSONArray());
        candidates.put(device.getAddress(),selected);phase=Phase.SCANNING;
        report.set("run_mode","service_proven_reads");
        select(selected);
    }

    void select(Candidate choice) {
        if (phase != Phase.SCANNING || scanner != null || NeoReadProtocol.onlyCandidate(candidates.values()) != choice) {
            return;
        }
        report.set("device", choice.reportData());
        report.set("model_confidence", "advertised_candidate");
        candidates.clear();
        if (!hasPermissions(context)) {
            finish("permission_required", R.string.end_permission_required, null);
            return;
        }
        if (!startPhase(Phase.CONNECTING, CONNECT_MS, R.string.state_connect)) {
            return;
        }
        try {
            gatt = choice.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            gattTrace.add("tx", "connect", null, gatt == null ? "request_rejected" : "accepted", null, null);
            if (stopIfCheckpointFailed()) {
                return;
            }
            if (gatt == null) {
                finish("gatt_error", R.string.end_gatt_error, null);
            }
        } catch (SecurityException e) {
            finish("permission_required", R.string.end_permission_required, null);
        } catch (RuntimeException e) {
            finish("gatt_error", R.string.end_gatt_error, null);
        }
    }

    void cancel() {
        finish("cancelled", R.string.end_cancelled, null);
    }

    void background() {
        finish("background", R.string.end_background, null);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt source, int status, int state) {
            long received = SystemClock.elapsedRealtimeNanos();
            handler.post(() -> handleConnection(source, status, state, received));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt source, int status) {
            long received = SystemClock.elapsedRealtimeNanos();
            handler.post(() -> handleServices(source, status, received));
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic,
                byte[] value, int status) {
            dispatchRead(source, characteristic, value, status);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic,
                int status) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                dispatchRead(source, characteristic, characteristic == null ? null : characteristic.getValue(), status);
            }
        }

        @Override
        public void onServiceChanged(BluetoothGatt source) {
            dispatchUnexpected(source);
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic characteristic,
                byte[] value) {
            dispatchNotification(source, characteristic, value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic characteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                dispatchNotification(source, characteristic, characteristic == null ? null : characteristic.getValue());
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt source, int mtu, int status) {
            long received = SystemClock.elapsedRealtimeNanos();
            handler.post(()->{
                if(isCurrentGatt(source)&&status==BluetoothGatt.GATT_SUCCESS&&mtu>=23&&mtu<=517)negotiatedMtu=mtu;
                handleCurrentDial(source,received,reader->reader.mtuChanged(mtu,status,received));
            });
        }

        @Override
        public void onDescriptorRead(BluetoothGatt source, BluetoothGattDescriptor descriptor,
                int status, byte[] value) {
            dispatchDescriptorRead(source, descriptor, status, value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onDescriptorRead(BluetoothGatt source, BluetoothGattDescriptor descriptor, int status) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                dispatchDescriptorRead(source, descriptor, status, descriptor == null ? null : descriptor.getValue());
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt source, BluetoothGattDescriptor descriptor, int status) {
            long received = SystemClock.elapsedRealtimeNanos();
            dispatchCurrentDial(source, received, reader -> reader.descriptorWritten(descriptor, status, received));
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic characteristic,
                int status) {
            long received = SystemClock.elapsedRealtimeNanos();
            handler.post(()->{
                if(phase==Phase.NOTIFICATION_WRITE||phase==Phase.TIME_SYNC_WRITE||phase==Phase.WEATHER_WRITE)commandWritten(source,characteristic,status,received);
                else if((phase==Phase.READY_IDLE||phase==Phase.ACTIVITY_REFRESH)&&commandAttempted&&isCurrentGatt(source))
                    finish("unexpected_command_callback",R.string.end_unexpected,status);
                else handleCurrentDial(source,received,reader->reader.characteristicWritten(characteristic,status,received));
            });
        }
    };

    void sendNotification(String title,String text,String address,Consumer<Boolean> completion) {
        sendCommand(limit->NeoNotificationProtocol.frame(title,text,limit),address,Phase.NOTIFICATION_WRITE,completion);
    }

    void sendTime(long phoneTimeMillis,java.time.ZoneId zone,String address,Consumer<Boolean> completion){
        sendCommand(limit->NeoTimeProtocol.frame(phoneTimeMillis,zone,limit),address,Phase.TIME_SYNC_WRITE,completion);
    }

    private void sendCommand(java.util.function.IntFunction<byte[]> frame,String address,Phase writePhase,Consumer<Boolean> completion){
        if(!serviceReads||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt)||commandCompletion!=null){completion.accept(false);return;}
        commandWritePhase=writePhase;
        try {
            BluetoothGattService service=gatt.getService(UUID.fromString("0000feea-0000-1000-8000-00805f9b34fb"));
            commandTarget=service==null?null:service.getCharacteristic(UUID.fromString("0000fee2-0000-1000-8000-00805f9b34fb"));
            if(commandTarget==null)throw new IllegalStateException("Command target missing");
            commandWriteType=commandTarget.getWriteType();
            int properties=commandTarget.getProperties();
            if((properties&BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)==0
                    ||commandWriteType!=BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    &&(commandWriteType!=BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ||(properties&BluetoothGattCharacteristic.PROPERTY_WRITE)==0))
                throw new IllegalStateException("Command write type unavailable");
            commandFrame=frame.apply(commandPacketLimit());
            commandAddress=address;commandOffset=0;commandCompletion=completion;
            writeCommandFragment();
        } catch(RuntimeException e) {
            if(commandCompletion==null)commandCompletion=completion;
            finish(commandWritePhase.key+"_error",R.string.end_gatt_error,null);
        }
    }

    private int commandPacketLimit(){return Math.max(20,((Math.min(negotiatedMtu,250)-3)/4)*4);}

    private void writeCommandFragment() {
        if(weatherRequest!=null&&!weatherAuthorized()){finish("weather_authorization_changed",R.string.end_unexpected,null);return;}
        if(stopIfCheckpointFailed())return;
        if(!isCurrentGatt(gatt)||commandTarget==null
                ||!gatt.getDevice().getAddress().equals(commandAddress)
                ||commandTarget.getService()!=gatt.getService(commandTarget.getService().getUuid())
                ||commandTarget.getService().getCharacteristic(commandTarget.getUuid())!=commandTarget
                ||commandTarget.getWriteType()!=commandWriteType){
            finish(commandWritePhase.key+"_transport_changed",R.string.end_unexpected,null);return;
        }
        handler.removeCallbacks(deadlineReached);
        phase=commandWritePhase;stage=phase.key;
        commandAttempted=true;
        phaseStartedNanos=SystemClock.elapsedRealtimeNanos();phaseDeadline=SystemClock.elapsedRealtime()+READ_MS;
        handler.postDelayed(deadlineReached,READ_MS);
        commandFragmentLength=Math.min(commandPacketLimit(),commandFrame.length-commandOffset);
        byte[] fragment=Arrays.copyOfRange(commandFrame,commandOffset,commandOffset+commandFragmentLength);
        boolean accepted;
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.TIRAMISU)
            accepted=gatt.writeCharacteristic(commandTarget,fragment,commandWriteType)==android.bluetooth.BluetoothStatusCodes.SUCCESS;
        else {
            accepted=commandTarget.setValue(fragment)&&gatt.writeCharacteristic(commandTarget);
        }
        if(!accepted)finish(commandWritePhase.key+"_rejected",R.string.end_gatt_error,null);
    }

    private void commandWritten(BluetoothGatt source,BluetoothGattCharacteristic characteristic,int status,long received) {
        if(!acceptCallback(source,commandWritePhase,received))return;
        if(characteristic!=commandTarget||status!=BluetoothGatt.GATT_SUCCESS){
            finish(commandWritePhase.key+"_failed",R.string.end_gatt_error,status);return;
        }
        commandOffset+=commandFragmentLength;
        if(commandOffset<commandFrame.length){
            try{writeCommandFragment();}catch(RuntimeException e){finish(commandWritePhase.key+"_error",R.string.end_gatt_error,null);}
            return;
        }
        handler.removeCallbacks(deadlineReached);
        phase=Phase.READY_IDLE;stage=phase.key;
        Consumer<Boolean> completion=commandCompletion;
        clearCommand();
        completion.accept(true);
    }

    private void clearCommand(){
        commandFrame=null;commandAddress=null;commandTarget=null;commandCompletion=null;
        commandOffset=0;commandFragmentLength=0;
    }

    private void dispatchNotification(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value) {
        long received = SystemClock.elapsedRealtimeNanos();
        long receivedAt=System.currentTimeMillis();String zoneId=java.time.ZoneId.systemDefault().getId();
        byte[] snapshot = value == null ? null : value.length <= CurrentDialSlotReader.MAX_NOTIFICATION_BYTES ? value.clone()
                : automaticCollection ? Arrays.copyOf(value, 64) : null;
        int receivedBytes = value == null ? -1 : value.length;
        dispatchCurrentDial(source, received, reader -> reader.notified(characteristic, snapshot, received, receivedBytes,receivedAt,zoneId));
    }

    private void dispatchDescriptorRead(BluetoothGatt source, BluetoothGattDescriptor descriptor,
            int status, byte[] value) {
        long received = SystemClock.elapsedRealtimeNanos();
        byte[] snapshot = value != null && value.length == 2 ? value.clone() : null;
        dispatchCurrentDial(source, received, reader -> reader.descriptorRead(descriptor, status, snapshot, received));
    }

    private void dispatchCurrentDial(BluetoothGatt source, long received, Consumer<CurrentDialSlotReader> event) {
        handler.post(() -> handleCurrentDial(source, received, event));
    }

    private void handleCurrentDial(BluetoothGatt source, long received, Consumer<CurrentDialSlotReader> event) {
        if(weatherRequest!=null&&!weatherAuthorized()){finish("weather_authorization_changed",R.string.end_unexpected,null);return;}
        if (automaticCollection && isCurrentGatt(source) && phase == Phase.CURRENT_DIAL && currentDialReader != null) {
            // The reader checkpoints raw evidence before its own strict per-exchange deadline validation.
            event.accept(currentDialReader);
            stopIfCheckpointFailed();
            return;
        }
        if (acceptCallback(source,phase==Phase.WEATHER_UNIT_READ?Phase.WEATHER_UNIT_READ:phase==Phase.OXYGEN_READ?Phase.OXYGEN_READ:phase==Phase.HEART_HISTORY_READ?Phase.HEART_HISTORY_READ:phase==Phase.SLEEP_HISTORY_READ?Phase.SLEEP_HISTORY_READ:Phase.CURRENT_DIAL,received) && currentDialReader != null) {
            event.accept(currentDialReader);
            stopIfCheckpointFailed();
        }
    }

    private void dispatchUnexpected(BluetoothGatt source) {
        handler.post(() -> {
            if (isCurrentGatt(source)) {
                finish("unexpected_callback", R.string.end_unexpected, null);
            }
        });
    }

    private void dispatchRead(BluetoothGatt source, BluetoothGattCharacteristic characteristic, byte[] value, int status) {
        long received = SystemClock.elapsedRealtimeNanos();
        long receivedAt=System.currentTimeMillis();
        String phoneZoneId=java.time.ZoneId.systemDefault().getId();
        byte[] snapshot = value != null && value.length <= MAX_TEXT_BYTES ? value.clone() : null;
        handler.post(() -> {
            if(phase==Phase.ACTIVITY_REFRESH){
                try{activityRefreshed(source,characteristic,snapshot,status,received,receivedAt,phoneZoneId);}
                catch(RuntimeException e){finish("activity_refresh_error",R.string.end_gatt_error,null);}
            } else if (phase == Phase.CURRENT_DIAL) {
                handleCurrentDial(source, received,
                        reader -> reader.activityRead(characteristic, snapshot, status, received,receivedAt,phoneZoneId));
            } else {
                handleRead(source, characteristic, snapshot, status, received);
            }
        });
    }

    boolean sendWeather(NeoSession.WeatherRequest request,String address,java.util.function.BooleanSupplier authorized,Consumer<Boolean> completion){
        if(request==null||authorized==null||completion==null||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt)||weatherRequest!=null)return false;
        weatherRequest=request;weatherAddress=address;weatherGatt=gatt;weatherAuthorization=authorized;weatherCompletion=completion;
        if(!weatherAuthorized()){clearWeather();return false;}
        boolean started=readWeatherUnit(address,unit->{
            if(unit<0||phase==Phase.FINISHED)return;
            if(!weatherAuthorized()){finish("weather_authorization_changed",R.string.end_unexpected,null);return;}
            try{weatherBatch=new NeoSession.WeatherBatch(request,unit,commandPacketLimit());sendWeatherFrame();}
            catch(RuntimeException e){finish("weather_batch_invalid",R.string.end_unexpected,null);}
        });
        if(!started)clearWeather();return started;
    }
    private boolean weatherAuthorized(){
        try{return weatherRequest!=null&&weatherGatt==gatt&&isCurrentGatt(weatherGatt)&&gatt.getDevice().getAddress().equals(weatherAddress)&&weatherAuthorization.getAsBoolean();}
        catch(RuntimeException e){return false;}
    }
    private void sendWeatherFrame(){
        if(!weatherAuthorized()){finish("weather_authorization_changed",R.string.end_unexpected,null);return;}
        byte[] frame=weatherBatch.next(SystemClock.elapsedRealtime());
        if(weatherBatch.failed()){finish("weather_pacing_timeout",R.string.end_timeout,null);return;}
        if(weatherBatch.complete()){
            Consumer<Boolean> done=weatherCompletion;clearWeather();phase=Phase.READY_IDLE;stage=phase.key;done.accept(true);return;
        }
        if(frame==null){finish("weather_pacing_invalid",R.string.end_unexpected,null);return;}
        phase=Phase.READY_IDLE;
        sendCommand(limit->frame,weatherAddress,Phase.WEATHER_WRITE,ok->{
            if(phase==Phase.FINISHED)return;
            if(!ok){finish("weather_frame_refused",R.string.end_gatt_error,null);return;}
            weatherBatch.transmitted(SystemClock.elapsedRealtime());phase=Phase.WEATHER_PACING;stage=phase.key;
            handler.postDelayed(()->{if(phase==Phase.WEATHER_PACING&&weatherBatch!=null)sendWeatherFrame();},160);
        });
    }
    private void clearWeather(){
        weatherRequest=null;weatherBatch=null;weatherGatt=null;weatherAddress=null;weatherAuthorization=null;weatherCompletion=null;
    }

    boolean readWeatherUnit(String address,Consumer<Integer> completion){
        if(!serviceReads||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt)||currentDialReader!=null||weatherUnitCompletion!=null)return false;
        weatherUnitCompletion=completion;
        try{
            if(!gatt.getDevice().getAddress().equals(address)){finish("weather_unit_address_changed",R.string.end_unexpected,null);return true;}
            handler.removeCallbacks(deadlineReached);phase=Phase.WEATHER_UNIT_READ;stage=phase.key;
            phaseStartedNanos=SystemClock.elapsedRealtimeNanos();phaseDeadline=SystemClock.elapsedRealtime()+60000;
            handler.postDelayed(deadlineReached,60000);report.phase(stage);
            if(stopIfCheckpointFailed())return true;
            currentDialReader=CurrentDialSlotReader.weatherUnit(context,transportToken,handler,gatt,report,gattTrace,negotiatedMtu,ok->{
                if(phase!=Phase.WEATHER_UNIT_READ)return;
                if(!ok){boolean timeout=currentDialReader.timedOut();finish(timeout?"timeout":"weather_unit_read_failed",timeout?R.string.end_timeout:R.string.end_gatt_error,null);return;}
                JSONObject row=report.data().optJSONObject("weather_unit");int unit=row==null?-1:row.optInt("value",-1);
                if(unit!=0&&unit!=1){finish("weather_unit_value_invalid",R.string.end_unexpected,null);return;}
                handler.removeCallbacks(deadlineReached);currentDialReader=null;phase=Phase.READY_IDLE;stage=phase.key;
                Consumer<Integer> done=weatherUnitCompletion;weatherUnitCompletion=null;done.accept(unit);
            });
            currentDialReader.start();
        }catch(RuntimeException e){finish("weather_unit_read_error",R.string.end_gatt_error,null);}
        return true;
    }

    boolean refreshOxygen(String address,Consumer<JSONObject> completion){
        java.util.Objects.requireNonNull(completion);
        if(!serviceReads||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt)||currentDialReader!=null||oxygenCompletion!=null)return false;
        oxygenCompletion=completion;
        BluetoothGatt expectedGatt=gatt;
        try{
            if(!expectedGatt.getDevice().getAddress().equals(address)){finish("oxygen_address_changed",R.string.end_unexpected,null);return true;}
            handler.removeCallbacks(deadlineReached);phase=Phase.OXYGEN_READ;stage=phase.key;
            phaseStartedNanos=SystemClock.elapsedRealtimeNanos();phaseDeadline=SystemClock.elapsedRealtime()+60000;
            handler.postDelayed(deadlineReached,60000);report.phase(stage);
            if(stopIfCheckpointFailed())return true;
            currentDialReader=CurrentDialSlotReader.oxygen(context,transportToken,handler,expectedGatt,report,gattTrace,negotiatedMtu,ok->{
                if(phase!=Phase.OXYGEN_READ)return;
                if(!ok){finish("oxygen_read_failed",R.string.end_gatt_error,null);return;}
                if(!isCurrentGatt(expectedGatt)||!expectedGatt.getDevice().getAddress().equals(address)){
                    finish("oxygen_transport_changed",R.string.end_unexpected,null);return;
                }
                JSONObject result=currentDialReader.oxygenResult();
                if(result==null||!"ok".equals(result.optString("status"))||!"verified".equals(result.optString("ccc_restore_status"))){
                    finish("oxygen_result_invalid",R.string.end_unexpected,null);return;
                }
                final JSONObject snapshot;
                try{snapshot=new JSONObject(result.toString());}catch(org.json.JSONException e){finish("oxygen_result_invalid",R.string.end_unexpected,null);return;}
                handler.removeCallbacks(deadlineReached);currentDialReader=null;phase=Phase.READY_IDLE;stage=phase.key;
                Consumer<JSONObject> done=oxygenCompletion;oxygenCompletion=null;done.accept(snapshot);
            });
            currentDialReader.start();
        }catch(RuntimeException e){finish("oxygen_read_error",R.string.end_gatt_error,null);}
        return true;
    }

    boolean refreshHeartHistory(String address,Consumer<JSONObject> completion){
        java.util.Objects.requireNonNull(completion);
        if(!serviceReads||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt)||currentDialReader!=null||heartHistoryCompletion!=null)return false;
        heartHistoryCompletion=completion;
        BluetoothGatt expectedGatt=gatt;
        long now=System.currentTimeMillis();java.time.ZoneId zone=java.time.ZoneId.systemDefault();
        try{
            if(!expectedGatt.getDevice().getAddress().equals(address)){finish("heart_history_address_changed",R.string.end_unexpected,null);return true;}
            handler.removeCallbacks(deadlineReached);phase=Phase.HEART_HISTORY_READ;stage=phase.key;
            phaseStartedNanos=SystemClock.elapsedRealtimeNanos();phaseDeadline=SystemClock.elapsedRealtime()+60000;
            handler.postDelayed(deadlineReached,60000);report.phase(stage);
            if(stopIfCheckpointFailed())return true;
            currentDialReader=CurrentDialSlotReader.heart(context,transportToken,handler,expectedGatt,report,gattTrace,negotiatedMtu,now,zone,ok->{
                if(phase!=Phase.HEART_HISTORY_READ)return;
                if(!ok){finish("heart_history_read_failed",R.string.end_gatt_error,null);return;}
                if(!isCurrentGatt(expectedGatt)||!expectedGatt.getDevice().getAddress().equals(address)){
                    finish("heart_history_transport_changed",R.string.end_unexpected,null);return;
                }
                JSONObject result=currentDialReader.heartResult();
                if(result==null||!"ok".equals(result.optString("status"))||!"verified".equals(result.optString("ccc_restore_status"))){
                    finish("heart_history_result_invalid",R.string.end_unexpected,null);return;
                }
                final JSONObject snapshot;
                try{snapshot=new JSONObject(result.toString());}catch(org.json.JSONException e){finish("heart_history_result_invalid",R.string.end_unexpected,null);return;}
                handler.removeCallbacks(deadlineReached);currentDialReader=null;phase=Phase.READY_IDLE;stage=phase.key;
                Consumer<JSONObject> done=heartHistoryCompletion;heartHistoryCompletion=null;done.accept(snapshot);
            });
            currentDialReader.start();
        }catch(RuntimeException e){finish("heart_history_read_error",R.string.end_gatt_error,null);}
        return true;
    }

    boolean refreshSleepHistory(String address,Consumer<JSONObject> completion){
        java.util.Objects.requireNonNull(completion);
        if(!serviceReads||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt)||currentDialReader!=null||sleepHistoryCompletion!=null)return false;
        sleepHistoryCompletion=completion;
        BluetoothGatt expectedGatt=gatt;
        long now=System.currentTimeMillis();java.time.ZoneId zone=java.time.ZoneId.systemDefault();
        try{
            if(!expectedGatt.getDevice().getAddress().equals(address)){finish("sleep_history_address_changed",R.string.end_unexpected,null);return true;}
            handler.removeCallbacks(deadlineReached);phase=Phase.SLEEP_HISTORY_READ;stage=phase.key;
            phaseStartedNanos=SystemClock.elapsedRealtimeNanos();phaseDeadline=SystemClock.elapsedRealtime()+60000;
            handler.postDelayed(deadlineReached,60000);report.phase(stage);
            if(stopIfCheckpointFailed())return true;
            currentDialReader=CurrentDialSlotReader.sleep(context,transportToken,handler,expectedGatt,report,gattTrace,negotiatedMtu,now,zone,ok->{
                if(phase!=Phase.SLEEP_HISTORY_READ)return;
                if(!ok){finish("sleep_history_read_failed",R.string.end_gatt_error,null);return;}
                if(!isCurrentGatt(expectedGatt)||!expectedGatt.getDevice().getAddress().equals(address)){
                    finish("sleep_history_transport_changed",R.string.end_unexpected,null);return;
                }
                JSONObject result=currentDialReader.sleepResult();
                if(result==null||!"ok".equals(result.optString("status"))||!"verified".equals(result.optString("ccc_restore_status"))){
                    finish("sleep_history_result_invalid",R.string.end_unexpected,null);return;
                }
                final JSONObject snapshot;
                try{snapshot=new JSONObject(result.toString());}catch(org.json.JSONException e){finish("sleep_history_result_invalid",R.string.end_unexpected,null);return;}
                handler.removeCallbacks(deadlineReached);currentDialReader=null;phase=Phase.READY_IDLE;stage=phase.key;
                Consumer<JSONObject> done=sleepHistoryCompletion;sleepHistoryCompletion=null;done.accept(snapshot);
            });
            currentDialReader.start();
        }catch(RuntimeException e){finish("sleep_history_read_error",R.string.end_gatt_error,null);}
        return true;
    }

    boolean refreshActivity(String address){
        if(!serviceReads||phase!=Phase.READY_IDLE||!isCurrentGatt(gatt))return false;
        try{
            BluetoothGattService profile=null;
            UUID serviceUuid=UUID.fromString("0000feea-0000-1000-8000-00805f9b34fb");
            UUID activityUuid=UUID.fromString("0000fee1-0000-1000-8000-00805f9b34fb");
            for(BluetoothGattService service:gatt.getServices())if(serviceUuid.equals(service.getUuid())){
                if(profile!=null)throw new IllegalStateException("Ambiguous activity service");
                profile=service;
            }
            activityRefreshTarget=null;
            if(profile!=null)for(BluetoothGattCharacteristic characteristic:profile.getCharacteristics())if(activityUuid.equals(characteristic.getUuid())){
                if(activityRefreshTarget!=null)throw new IllegalStateException("Ambiguous activity target");
                activityRefreshTarget=characteristic;
            }
            if(profile==null||profile.getType()!=BluetoothGattService.SERVICE_TYPE_PRIMARY||activityRefreshTarget==null
                    ||(activityRefreshTarget.getProperties()&BluetoothGattCharacteristic.PROPERTY_READ)==0
                    ||!gatt.getDevice().getAddress().equals(address))throw new IllegalStateException("Activity target unavailable");
            activityRefreshAddress=address;
            if(stopIfCheckpointFailed())return true;
            handler.removeCallbacks(deadlineReached);
            phase=Phase.ACTIVITY_REFRESH;stage=phase.key;
            phaseStartedNanos=SystemClock.elapsedRealtimeNanos();phaseDeadline=SystemClock.elapsedRealtime()+READ_MS;
            handler.postDelayed(deadlineReached,READ_MS);
            if(!gatt.readCharacteristic(activityRefreshTarget))finish("activity_refresh_rejected",R.string.end_gatt_error,null);
        }catch(RuntimeException e){finish("activity_refresh_error",R.string.end_gatt_error,null);}
        return true;
    }

    private void activityRefreshed(BluetoothGatt source,BluetoothGattCharacteristic characteristic,byte[] value,int status,long received,long receivedAt,String phoneZoneId){
        if(!acceptCallback(source,Phase.ACTIVITY_REFRESH,received))return;
        if(characteristic!=activityRefreshTarget||status!=BluetoothGatt.GATT_SUCCESS
                ||!source.getDevice().getAddress().equals(activityRefreshAddress)){
            finish("activity_refresh_failed",R.string.end_gatt_error,status);return;
        }
        NeoReadProtocol.Activity decoded=NeoReadProtocol.decodeActivity(value);
        if(decoded==null){finish("malformed_activity_response",R.string.end_unexpected,null);return;}
        JSONObject row=new JSONObject();
        put(row,"status","ok");put(row,"steps",decoded.steps);put(row,"distance_raw",decoded.distanceRaw);
        put(row,"calories_raw",decoded.caloriesRaw);put(row,"time_raw",decoded.timeRaw);
        put(row,"raw_units","unspecified");put(row,"received_at_ms",receivedAt);
        put(row,"phone_zone_id",phoneZoneId);
        report.set("activity_snapshot",row);
        if(stopIfCheckpointFailed())return;
        handler.removeCallbacks(deadlineReached);
        activityRefreshTarget=null;activityRefreshAddress=null;
        phase=Phase.READY_IDLE;stage=phase.key;
        listener.onActivity(report);
    }

    private void handleConnection(BluetoothGatt source, int status, int state, long received) {
        if (!isCurrentGatt(source)) {
            return;
        }
        String outcome = state == BluetoothProfile.STATE_DISCONNECTED ? "disconnected"
                : status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED ? "ok" : "gatt_error";
        gattTrace.add("rx", "connection_state", null, outcome, status, null);
        if (stopIfCheckpointFailed()) {
            return;
        }
        if (state == BluetoothProfile.STATE_DISCONNECTED) {
            finish("disconnected", R.string.end_disconnected, status);
        } else if (status != BluetoothGatt.GATT_SUCCESS) {
            finish("gatt_error", R.string.end_gatt_error, status);
        } else if (acceptCallback(source, Phase.CONNECTING, received)) {
            if (state != BluetoothProfile.STATE_CONNECTED) {
                finish("unexpected_callback", R.string.end_unexpected, null);
                return;
            }
            if (!startPhase(Phase.DISCOVERING, DISCOVERY_MS, R.string.state_discover)) {
                return;
            }
            try {
                boolean accepted = source.discoverServices();
                gattTrace.add("tx", "discover", null, accepted ? "accepted" : "request_rejected", null, null);
                if (stopIfCheckpointFailed()) {
                    return;
                }
                if (!accepted) {
                    finish("request_rejected", R.string.end_gatt_error, null);
                }
            } catch (SecurityException e) {
                finish("permission_required", R.string.end_permission_required, null);
            } catch (RuntimeException e) {
                finish("gatt_error", R.string.end_gatt_error, null);
            }
        }
    }

    private void handleServices(BluetoothGatt source, int status, long received) {
        if (!acceptCallback(source, Phase.DISCOVERING, received)) {
            return;
        }
        gattTrace.add("rx", "discover", null,
                status == BluetoothGatt.GATT_SUCCESS ? "ok" : "gatt_error", status, null);
        if (stopIfCheckpointFailed()) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            finish("gatt_error", R.string.end_gatt_error, status);
            return;
        }
        List<BluetoothGattService> services = source.getServices();
        report.set("topology_status", "partial");
        if (stopIfCheckpointFailed()) {
            return;
        }
        String topologyError = captureTopology(services);
        if (topologyError != null) {
            finish(topologyError, "limit_reached".equals(topologyError) ? R.string.end_limit : R.string.end_malformed, null);
            return;
        }
        findReadTargets(services);
        report.set("topology_status", "complete");
        if (stopIfCheckpointFailed()) {
            return;
        }
        if ("ambiguous".equals(report.read(DiagnosticReport.Field.MODEL).optString("status"))) {
            finish("model_ambiguous", R.string.end_model_ambiguous, null);
            return;
        }
        readNext();
    }

    private String captureTopology(List<BluetoothGattService> services) {
        if (services == null || services.isEmpty()) {
            return "malformed";
        }
        int totalCharacteristics = 0;
        int totalDescriptors = 0;
        for (BluetoothGattService service : services) {
            if (report.topology().length() >= MAX_SERVICES) {
                return "limit_reached";
            }
            if (service == null || service.getUuid() == null || service.getCharacteristics() == null) {
                return "malformed";
            }
            JSONObject serviceRow = new JSONObject();
            JSONArray characteristicRows = new JSONArray();
            put(serviceRow, "uuid", service.getUuid().toString());
            put(serviceRow, "instance_id", service.getInstanceId());
            put(serviceRow, "type", service.getType());
            put(serviceRow, "characteristics", characteristicRows);
            report.topology().put(serviceRow);
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                if (++totalCharacteristics > MAX_CHARACTERISTICS) {
                    return "limit_reached";
                }
                if (characteristic == null || characteristic.getUuid() == null
                        || characteristic.getService() != service || characteristic.getDescriptors() == null) {
                    return "malformed";
                }
                JSONObject characteristicRow = new JSONObject();
                JSONArray descriptorRows = new JSONArray();
                put(characteristicRow, "uuid", characteristic.getUuid().toString());
                put(characteristicRow, "instance_id", characteristic.getInstanceId());
                put(characteristicRow, "properties", characteristic.getProperties());
                put(characteristicRow, "descriptors", descriptorRows);
                characteristicRows.put(characteristicRow);
                for (BluetoothGattDescriptor descriptor : characteristic.getDescriptors()) {
                    if (++totalDescriptors > MAX_DESCRIPTORS) {
                        return "limit_reached";
                    }
                    if (descriptor == null || descriptor.getUuid() == null
                            || descriptor.getCharacteristic() != characteristic) {
                        return "malformed";
                    }
                    JSONObject descriptorRow = new JSONObject();
                    put(descriptorRow, "uuid", descriptor.getUuid().toString());
                    // Android's public API does not expose the descriptor instance ID.
                    put(descriptorRow, "index_in_characteristic", descriptorRows.length());
                    descriptorRows.put(descriptorRow);
                }
            }
        }
        return null;
    }

    private void findReadTargets(List<BluetoothGattService> services) {
        for (DiagnosticReport.Field field : fields) {
            BluetoothGattCharacteristic match = null;
            int matchingInstances = 0;
            for (BluetoothGattService service : services) {
                if (field.service.equals(service.getUuid())) {
                    for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                        if (field.characteristic.equals(characteristic.getUuid())) {
                            match = characteristic;
                            matchingInstances++;
                        }
                    }
                }
            }
            JSONObject row = report.read(field);
            if (matchingInstances > 1) {
                put(row, "status", "ambiguous");
                put(row, "matching_instances", matchingInstances);
            } else if (match == null) {
                put(row, "status", "missing");
            } else {
                put(row, "service_instance_id", match.getService().getInstanceId());
                put(row, "characteristic_instance_id", match.getInstanceId());
                if ((match.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
                    put(row, "status", "not_readable");
                } else {
                    targets.put(field, match);
                }
            }
        }
    }

    private void readNext() {
        if (stopIfCheckpointFailed() || phase == Phase.FINISHED) {
            return;
        }
        while (nextField < fields.length) {
            DiagnosticReport.Field field = fields[nextField++];
            BluetoothGattCharacteristic characteristic = targets.get(field);
            if (characteristic == null) {
                continue;
            }
            pendingField = field;
            put(report.read(field), "status", "pending");
            if (!startPhase(Phase.READING, READ_MS, R.string.state_read, context.getString(field.label))) {
                return;
            }
            try {
                boolean accepted = gatt.readCharacteristic(characteristic);
                gattTrace.add("tx", stage, field.characteristic, accepted ? "accepted" : "request_rejected", null, null);
                if (stopIfCheckpointFailed()) {
                    return;
                }
                if (!accepted) {
                    put(report.read(field), "status", "request_rejected");
                    finish("request_rejected", R.string.end_gatt_error, null);
                }
            } catch (SecurityException e) {
                finish("permission_required", R.string.end_permission_required, null);
            } catch (RuntimeException e) {
                finish("gatt_error", R.string.end_gatt_error, null);
            }
            return;
        }
        report.set("base_profile_completed", true);
        if (!startPhase(Phase.CURRENT_DIAL, transferRequest == null ? CURRENT_DIAL_MS : 450_000, R.string.state_current_dial)) {
            return;
        }
        currentDialReader = new CurrentDialSlotReader(context, transportToken, handler, gatt, report, gattTrace, successful -> {
            if (successful&&serviceReads) {
                handler.removeCallbacks(deadlineReached);
                currentDialReader=null;
                phase=Phase.READY_IDLE;stage=phase.key;
                report.phase(stage);
                if(!stopIfCheckpointFailed())listener.onReady(report);
            } else if (successful) {
                finish("completed", R.string.end_completed, null);
            } else {
                finish("partial", R.string.end_current_dial_partial, null);
            }
        }, transferRequest, listener::onTransferPrepared,serviceReads,automaticCollection);
        currentDialReader.start();
        stopIfCheckpointFailed();
    }

    private void handleRead(BluetoothGatt source, BluetoothGattCharacteristic actual,
            byte[] value, int status, long received) {
        if (!acceptCallback(source, Phase.READING, received)) {
            return;
        }
        DiagnosticReport.Field field = pendingField;
        BluetoothGattCharacteristic expected = targets.get(field);
        if (!matchesRead(field, expected, actual)) {
            finish("unexpected_callback", R.string.end_unexpected, null);
            return;
        }
        JSONObject row = report.read(field);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            gattTrace.add("rx", stage, field.characteristic, "gatt_error", status, null);
            put(row, "status", "gatt_error");
            put(row, "android_status", status);
            finish("gatt_error", R.string.end_gatt_error, status);
            return;
        }
        Object decoded = decode(field, value);
        if (decoded == null) {
            gattTrace.add("rx", stage, field.characteristic, "malformed", null, null);
            put(row, "status", "malformed");
            finish("malformed", R.string.end_malformed, null);
            return;
        }
        put(row, "status", "ok");
        put(row, "value", decoded instanceof String ? DiagnosticReport.redactAddresses((String) decoded) : decoded);
        gattTrace.add("rx", stage, field.characteristic, "ok", null, null);
        report.phase("read_" + field.key + "_ok");
        pendingField = null;
        if (stopIfCheckpointFailed()) {
            return;
        }
        if (field != DiagnosticReport.Field.MODEL || acceptModel((String) decoded)) {
            handler.post(() -> {
                if (phase == Phase.READING && pendingField == null) {
                    if (SystemClock.elapsedRealtime() >= phaseDeadline) {
                        timeout();
                    } else {
                        readNext();
                    }
                }
            });
        }
    }

    private boolean acceptModel(String model) {
        String normalized = model.replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        if (NEO_MODEL.equals(normalized) || "TECNO WN01".equals(normalized)) {
            report.set("model_confidence", "confirmed_wn01");
            return true;
        }
        if (OTHER_MODEL.matcher(normalized).find()) {
            report.set("model_confidence", "other_model_reported");
            finish("model_mismatch", R.string.end_model_mismatch, null);
            return false;
        }
        // The official SDK also uses 2A24 to identify DFU platform variants.
        if (model.contains("DFU")) {
            report.set("model_confidence", "platform_marker_model_unconfirmed");
            return true;
        }
        report.set("model_confidence", "unrecognized_model_value");
        finish("model_unrecognized", R.string.end_model_unrecognized, null);
        return false;
    }

    private static boolean matchesRead(DiagnosticReport.Field field, BluetoothGattCharacteristic expected,
            BluetoothGattCharacteristic actual) {
        if (field == null || expected == null || actual != expected || actual.getService() == null) {
            return false;
        }
        BluetoothGattService service = actual.getService();
        return field.characteristic.equals(actual.getUuid()) && field.service.equals(service.getUuid())
                && actual.getInstanceId() == expected.getInstanceId()
                && service.getInstanceId() == expected.getService().getInstanceId();
    }

    private static Object decode(DiagnosticReport.Field field, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        if (field == DiagnosticReport.Field.BATTERY) {
            int percent = Byte.toUnsignedInt(bytes[0]);
            return bytes.length == 1 && percent <= 100 ? percent : null;
        }
        try {
            String value = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            if (value.codePoints().anyMatch(code -> Character.isISOControl(code)
                    || Character.getType(code) == Character.FORMAT)) {
                return null;
            }
            String trimmed = value.trim();
            return trimmed.isEmpty() ? null : trimmed;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private boolean isCurrentGatt(BluetoothGatt source) {
        return BleTransportLease.ownsNeo(transportToken) && phase != Phase.FINISHED && source != null && source == gatt;
    }

    private boolean acceptCallback(BluetoothGatt source, Phase expected, long received) {
        if (!isCurrentGatt(source) || stopIfCheckpointFailed()) {
            return false;
        }
        if (SystemClock.elapsedRealtime() >= phaseDeadline || received >= phaseDeadline * 1_000_000) {
            timeout();
            return false;
        }
        if (phase != expected || received < phaseStartedNanos) {
            finish("unexpected_callback", R.string.end_unexpected, null);
            return false;
        }
        return true;
    }

    private final Runnable deadlineReached = () -> {
        if (phase == Phase.SCANNING) {
            endScan();
        } else if (phase != Phase.NEW && phase != Phase.PERMISSION && phase != Phase.FINISHED && phase != Phase.READY_IDLE) {
            timeout();
        }
    };

    private boolean startPhase(Phase next, long duration, int message, Object... args) {
        if (stopIfCheckpointFailed()) {
            return false;
        }
        if (!BleTransportLease.ownsNeo(transportToken)) {
            finish("transport_ownership_lost", R.string.end_unexpected, null);
            return false;
        }
        handler.removeCallbacks(deadlineReached);
        phase = next;
        phaseStartedNanos = SystemClock.elapsedRealtimeNanos();
        phaseDeadline = SystemClock.elapsedRealtime() + duration;
        stage = next == Phase.READING ? "read_" + pendingField.key : next.key;
        report.phase(stage);
        if (stopIfCheckpointFailed()) {
            return false;
        }
        handler.postDelayed(deadlineReached, duration);
        listener.onStatus(message, args);
        return true;
    }

    private boolean stopScan() {
        BluetoothLeScanner previousScanner = scanner;
        ScanCallback previousCallback = scanCallback;
        scanner = null;
        scanCallback = null;
        if (previousScanner == null || previousCallback == null) {
            return true;
        }
        try {
            previousScanner.stopScan(previousCallback);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void timeout() {
        finish("timeout", R.string.end_timeout, null);
    }

    private boolean stopIfCheckpointFailed() {
        if (!report.checkpointFailed()) {
            return false;
        }
        finish(DiagnosticReport.CHECKPOINT_FAILED, R.string.end_checkpoint_failure, null);
        return true;
    }

    private void finish(String status, int message, Integer androidStatus) {
        if (phase == Phase.FINISHED) {
            return;
        }
        if (report.checkpointFailed()) {
            status = DiagnosticReport.CHECKPOINT_FAILED;
            message = R.string.end_checkpoint_failure;
        }
        Consumer<Boolean> weatherBatchDone=weatherCompletion;if(weatherBatch!=null)weatherBatch.fail();clearWeather();
        Consumer<Integer> weatherDone=weatherUnitCompletion;weatherUnitCompletion=null;
        Consumer<JSONObject> oxygenDone=oxygenCompletion;oxygenCompletion=null;
        Consumer<JSONObject> heartDone=heartHistoryCompletion;heartHistoryCompletion=null;
        Consumer<JSONObject> sleepDone=sleepHistoryCompletion;sleepHistoryCompletion=null;
        Consumer<Boolean> commandDone=commandCompletion;
        clearCommand();
        activityRefreshTarget=null;activityRefreshAddress=null;
        phase = Phase.FINISHED;
        handler.removeCallbacksAndMessages(null);
        if (currentDialReader != null) {
            currentDialReader.interrupt(status, androidStatus);
            currentDialReader = null;
        } else {
            recordUnavailable("activity_snapshot", status);
            for (NeoReadProtocol.Query query : NeoReadProtocol.Query.values()) {
                recordUnavailable(query.key, status);
            }
            recordUnavailable("photo_capacity", status);
            recordUnavailable("photo_api", status);
            recordUnavailable("photo_geometry", status);
            recordUnavailable("oxygen_history", status);
            recordUnavailable("stress_history", status);
        }
        if (pendingField != null && "pending".equals(report.read(pendingField).optString("status"))) {
            put(report.read(pendingField), "status", "interrupted");
            put(report.read(pendingField), "interruption", status);
        }
        if (automaticCollection) {
            if (!"completed".equals(status) && !report.data().has("first_failure")) {
                JSONObject failure = new JSONObject();
                put(failure,"reason",status); put(failure,"stage",stage);
                put(failure,"android_status",androidStatus);
                put(failure,"received_at_nanos",SystemClock.elapsedRealtimeNanos());
                report.set("first_failure",failure);
            }
            recordUnavailable("current_dial_inventory",status);
            recordUnavailable("watchface_layout",status);
            recordUnavailable("photo_dial_details",status);
            recordUnavailable("subscription_cleanup",status);
        }
        pendingField = null;
        if (!stopScan()) {
            report.set("scan_stop_error", true);
        }
        BluetoothGatt previous = gatt;
        gatt = null;
        if (previous != null) {
            try {
                previous.close();
            } catch (RuntimeException e) {
                report.set("gatt_close_error", true);
            }
        }
        candidates.clear();
        targets.clear();
        gattTrace.finish();
        report.finish(status, stage, androidStatus);
        listener.onFinished(this, report, message);
        if(commandDone!=null)commandDone.accept(false);
        if(weatherDone!=null)weatherDone.accept(-1);
        if(weatherBatchDone!=null)weatherBatchDone.accept(false);
        if(oxygenDone!=null)oxygenDone.accept(null);
        if(heartDone!=null)heartDone.accept(null);
        if(sleepDone!=null)sleepDone.accept(null);
    }

    private void recordUnavailable(String key, String reason) {
        if(report.data().has(key))return;
        JSONObject row = new JSONObject();
        put(row, "status", "skipped");
        put(row, "reason", reason);
        put(row, "stage", "base_profile");
        report.set(key, row);
    }
}
