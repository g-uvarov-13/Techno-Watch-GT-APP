package app.chasovoy.neodiag;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity implements NeoGattSession.Listener {
    private static final int BLE_PERMISSION = 1;
    private static final int CREATE_REPORT = 3;
    private static final int BACKGROUND = 0xfffafbf9;
    private static final int SURFACE = 0xffffffff;
    private static final int INK = 0xff172321;
    private static final int MUTED = 0xff4c605c;
    private static final int ACCENT = 0xff145a57;
    private static final int BORDER = 0xffc8d5d1;

    private final ExecutorService documentWorker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "neo-document");
        thread.setDaemon(true);
        return thread;
    });

    private NeoGattSession session;
    private DiagnosticReport report;
    private DiagnosticReport previousReport;
    private boolean showingPrevious;
    private CancellationSignal documentJob;
    private boolean foreground;
    private boolean preparingTheme;
    private boolean pendingPicker;
    private boolean detailsExpanded;
    private TextView status;
    private TextView summary;
    private TextView details;
    private TextView storageMessage;
    private TextView recoveryHint;
    private LinearLayout results;
    private Button scanButton;
    private Button stopButton;
    private long transportToken;
    private NeoTransferRequest transferRequest;
    private Button shareButton;
    private Button exportButton;
    private Button detailsButton;
    private Button reportSwitch;
    private TextView reportHeading;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        transportToken = NeoHostInfo.MAIN.equals(getPackageName())
                ? BleTransportLease.consumeNeo(getIntent().getLongExtra(BleTransportLease.EXTRA_GRANT, 0))
                : BleTransportLease.acquireStandaloneNeo();
        if (transportToken == 0) {
            android.widget.Toast.makeText(this, "Bluetooth занят другой сессией. Откройте Watch Neo через устройство.",
                    android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        transferRequest = NeoTransferRequest.consume(this, getIntent().getLongExtra(NeoTransferRequest.EXTRA, 0));
        buildScreen();
        if (transferRequest != null) scanButton.setText("Проверить часы и подготовить передачу");
        if (state != null) {
            pendingPicker = state.getBoolean("pending_picker");
            detailsExpanded = state.getBoolean("details_expanded");
            showingPrevious = state.getBoolean("showing_previous");
        }
        try {
            report = DiagnosticReport.load(this);
            if (report != null && report.recoverInterruptedRun()) {
                saveReport(report);
            }
        } catch (IOException e) {
            storageMessage(R.string.storage_read_error);
        }
        try {
            previousReport = DiagnosticReport.loadPrevious(this);
        } catch (IOException e) {
            storageMessage(R.string.storage_previous_error);
        }
        if (report != null && !report.data().has("theme_preparation")
                && report.data().optJSONObject("photo_geometry") != null
                && report.data().optJSONObject("app").optInt("version_code") == NeoHostInfo.app(this).optInt("version_code")) {
            prepareTheme(report);
        } else {
            renderReport();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground = true;
        if (session != null && session.awaitingPermission() && NeoGattSession.hasPermissions(this)) {
            session.startScan();
        }
    }

    @Override
    protected void onPause() {
        foreground = false;
        if (session != null && !session.awaitingPermission()) {
            session.background();
        }
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("pending_picker", pendingPicker);
        out.putBoolean("details_expanded", detailsExpanded);
        out.putBoolean("showing_previous", showingPrevious);
        super.onSaveInstanceState(out);
    }

    @Override
    protected void onDestroy() {
        if (session != null) {
            session.background();
        }
        if (documentJob != null) {
            documentJob.cancel();
            documentJob = null;
        }
        documentWorker.shutdownNow();
        BleTransportLease.release(transportToken);
        transportToken = 0;
        super.onDestroy();
    }

    private void start() {
        if (!foreground || session != null || preparingTheme || pendingPicker || documentJob != null) {
            return;
        }
        NeoGattSession next = new NeoGattSession(this, transportToken, this, transferRequest);
        DiagnosticReport started = next.report();
        if (report != null) {
            try {
                report.saveAsPrevious(this);
            } catch (IOException | RuntimeException e) {
                storageMessage(R.string.storage_previous_error);
                return;
            }
        }
        if (!saveReport(started)) {
            storageMessage(R.string.storage_start_error);
            return;
        }
        if (report != null) {
            previousReport = report;
        }
        session = next;
        transferRequest = null;
        report = started;
        showingPrevious = false;
        started.setCheckpoint(() -> saveReport(started));
        detailsExpanded = false;
        renderReport();
        if (NeoGattSession.hasPermissions(this)) {
            session.startScan();
        } else {
            session.awaitPermission();
            if (session != null) {
                requestPermissions(NeoGattSession.permissions(), BLE_PERMISSION);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != BLE_PERMISSION || session == null || !session.awaitingPermission()) {
            return;
        }
        if (!NeoGattSession.hasPermissions(this)) {
            session.permissionDenied();
        } else if (foreground) {
            session.startScan();
        }
    }

    @Override
    public void onTransferPrepared(JSONObject description, java.util.function.Consumer<Boolean> consent) {
        if (!foreground || isFinishing()) { consent.accept(false); return; }
        int sourceSlot = description.optInt("source_slot", -1);
        String message = "Фотоальбом Jieli · текущий слот " + sourceSlot + "\n"
                + description.optString("file_name") + " · " + description.optInt("file_bytes") + " байт\n"
                + "SHA-256 " + description.optString("file_sha256") + "\n\n"
                + (sourceSlot == 6 ? "Перед передачей будет автоматически выбран фотоциферблат (слот 6 → 1).\n\n" : "")
                + "Будет заменён весь фотоальбом часов. Прежние изображения не сохранены.\n"
                + "Для восстановления используйте My Health.\n\n"
                + "Передать файл и применить разметку к фотоциферблату? Подтверждение действует 120 секунд.";
        new android.app.AlertDialog.Builder(this).setTitle("Передача «Орбиты» на Watch Neo")
                .setMessage(message).setNegativeButton("Отмена", (dialog, which) -> consent.accept(false))
                .setPositiveButton("Передать и применить", (dialog, which) -> consent.accept(true))
                .setOnCancelListener(dialog -> consent.accept(false)).show();
    }

    @Override
    public void onStatus(int message, Object... args) {
        status.setText(getString(message, args));
        status.setVisibility(View.VISIBLE);
    }

    @Override
    public void onCandidates(List<NeoGattSession.Candidate> candidates) {
        // The session handles a single exact candidate and stops if the scan is ambiguous.
    }

    @Override
    public void onFinished(NeoGattSession source, DiagnosticReport result, int message) {
        if (session != source) {
            return;
        }
        result.setCheckpoint(null);
        session = null;
        report = result;
        prepareTheme(result);
    }

    private void prepareTheme(DiagnosticReport result) {
        preparingTheme = true;
        status.setText(R.string.building_theme);
        renderReport();
        JSONObject geometry = result.data().optJSONObject("photo_geometry");
        documentWorker.execute(() -> {
            JSONObject prepared;
            try {
                prepared = ThemePreparation.prepare(getApplicationContext(), geometry);
            } catch (RuntimeException e) {
                prepared = new JSONObject();
                DiagnosticReport.put(prepared, "status", "error");
                DiagnosticReport.put(prepared, "reason", "local_preparation_failed");
            }
            JSONObject ready = prepared;
            runOnUiThread(() -> {
                if (isDestroyed() || report != result) return;
                result.set("theme_preparation", ready);
                preparingTheme = false;
                if (result.checkpointFailed()) {
                    storageMessage(R.string.storage_save_error);
                } else {
                    saveReport(result);
                }
                renderReport();
            });
        });
    }

    private boolean saveReport(DiagnosticReport value) {
        try {
            value.save(this);
            storageMessage(0);
            return true;
        } catch (IOException | RuntimeException e) {
            storageMessage(R.string.storage_save_error);
            return false;
        }
    }

    private void storageMessage(int message) {
        storageMessage.setVisibility(message == 0 ? View.GONE : View.VISIBLE);
        if (message != 0) {
            storageMessage.setText(message);
        }
    }

    private void shareReport() {
        if (!canExport()) {
            return;
        }
        try {
            startActivity(DocumentEvidence.share(this, displayedReport().toBytes()));
        } catch (IOException | RuntimeException e) {
            storageMessage(R.string.share_error);
        }
    }

    private boolean canExport() {
        return displayedReport() != null && session == null && !preparingTheme && !pendingPicker && documentJob == null;
    }

    private DiagnosticReport displayedReport() {
        return showingPrevious && previousReport != null ? previousReport : report;
    }

    private void openSavePicker() {
        if (!canExport()) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        intent.setType(DocumentEvidence.MIME_JSON);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        intent.putExtra(Intent.EXTRA_TITLE, DocumentEvidence.fileName());
        pendingPicker = true;
        updateControls();
        try {
            startActivityForResult(intent, CREATE_REPORT);
        } catch (ActivityNotFoundException | SecurityException e) {
            pendingPicker = false;
            storageMessage(R.string.picker_error);
            updateControls();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CREATE_REPORT || !pendingPicker) {
            return;
        }
        pendingPicker = false;
        if (result == RESULT_OK) {
            Uri uri = data == null ? null : data.getData();
            if (displayedReport() == null || uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                storageMessage(R.string.export_error);
            } else {
                writeDocument(uri);
            }
        }
        updateControls();
    }

    private void writeDocument(Uri uri) {
        byte[] json = displayedReport().toBytes();
        CancellationSignal job = new CancellationSignal();
        documentJob = job;
        storageMessage(R.string.export_progress);
        documentWorker.execute(() -> {
            int message;
            try {
                DocumentEvidence.write(getContentResolver(), uri, json, job);
                message = R.string.export_done;
            } catch (IOException | RuntimeException e) {
                message = R.string.export_error;
            }
            int completedMessage = message;
            runOnUiThread(() -> {
                if (documentJob == job) {
                    documentJob = null;
                    storageMessage(completedMessage);
                    updateControls();
                }
            });
        });
    }

    private void updateControls() {
        scanButton.setEnabled(session == null && !preparingTheme && !pendingPicker && documentJob == null);
        stopButton.setVisibility(session == null ? View.GONE : View.VISIBLE);
        shareButton.setEnabled(canExport());
        exportButton.setEnabled(canExport());
        reportSwitch.setEnabled(!preparingTheme && !pendingPicker && documentJob == null);
    }

    private void renderReport() {
        recoveryHint.setVisibility(session == null && ThemeTrialJournal.needsRecovery(this)
                ? View.VISIBLE : View.GONE);
        DiagnosticReport selected = displayedReport();
        boolean finished = selected != null && session == null && !preparingTheme;
        status.setVisibility(session == null && !preparingTheme ? View.GONE : View.VISIBLE);
        results.setVisibility(finished ? View.VISIBLE : View.GONE);
        if (finished) {
            JSONObject data = selected.data();
            reportHeading.setText(showingPrevious ? R.string.previous_report : R.string.report);
            reportSwitch.setVisibility(previousReport == null || report == null
                    || previousReport.data().optString("run_id").equals(report.data().optString("run_id")) ? View.GONE : View.VISIBLE);
            reportSwitch.setText(showingPrevious ? R.string.show_latest_report : R.string.show_previous_report);
            summary.setText(summaryText(selected));
            details.setVisibility(detailsExpanded ? View.VISIBLE : View.GONE);
            detailsButton.setText(detailsExpanded ? R.string.hide_details : R.string.show_details);
            if (detailsExpanded) {
                details.setText(detailsText(data));
            }
        }
        updateControls();
    }

    private String summaryText(DiagnosticReport selected) {
        JSONObject data = selected.data();
        StringBuilder text = new StringBuilder(getString(terminalMessage(data.optString("status"))));
        JSONObject device = data.optJSONObject("device");
        if (device != null) {
            text.append(getString(R.string.summary_device, device.optString("advertised_name")));
        }
        JSONObject slot = data.optJSONObject("current_dial_slot");
        if (slot != null) {
            int value = slot.optInt("value", -1);
            if ("ok".equals(slot.optString("status")) && value >= 1 && value <= 127) {
                text.append(getString(R.string.summary_slot, value));
            } else {
                text.append(getString(R.string.summary_slot_unavailable));
            }
        }
        JSONObject battery = selected.read(DiagnosticReport.Field.BATTERY);
        if ("ok".equals(battery.optString("status"))) {
            text.append(getString(R.string.summary_battery, battery.optInt("value")));
        }
        JSONObject geometry = data.optJSONObject("photo_geometry");
        if (geometry != null && "ok".equals(geometry.optString("status"))) {
            int width = geometry.optInt("width_px");
            int height = geometry.optInt("height_px");
            if (width > 0 && height > 0) {
                text.append(getString(R.string.summary_photo_geometry, width, height));
                text.append(getString(R.string.summary_thumbnail, geometry.optInt("thumb_width_px"),
                        geometry.optInt("thumb_height_px"), geometry.optInt("thumb_corner_radius_px")));
            }
        }
        JSONObject api = data.optJSONObject("photo_api");
        if (api != null && "ok".equals(api.optString("status"))) {
            text.append(getString(R.string.summary_photo_api, api.optInt("api_version"), api.optInt("support_type")));
        }
        JSONObject photos = data.optJSONObject("photo_dial_details");
        if (photos != null && "ok".equals(photos.optString("status"))) {
            text.append(getString(R.string.summary_photo_ids, photos.optJSONArray("photo_ids")));
        }
        JSONObject theme = data.optJSONObject("theme_preparation");
        if (theme != null) {
            String state = theme.optString("status");
            JSONObject file = theme.optJSONObject("watch_file");
            if (file != null && file.optInt("size_bytes") > 0) {
                text.append(getString(R.string.summary_file_ready, file.optInt("size_bytes")));
            } else {
                text.append(getString("prepared".equals(state) || "ok".equals(state)
                        ? R.string.summary_theme_prepared : R.string.summary_theme_unavailable));
            }
        }
        if ("unverified".equals(data.optString("ccc_restore_status"))) {
            text.append(getString(R.string.summary_subscription_unverified));
        }
        JSONObject activity = data.optJSONObject("activity_snapshot");
        if (activity != null && "ok".equals(activity.optString("status")) && activity.has("steps")) {
            text.append(getString(R.string.summary_steps, activity.optInt("steps")));
            text.append(getString(R.string.summary_activity_raw,
                    activity.optLong("distance_raw"), activity.optLong("calories_raw")));
        }
        JSONObject oxygen = data.optJSONObject("oxygen_history");
        if (oxygen != null) {
            int count = oxygen.optInt("count", -1);
            if (("ok".equals(oxygen.optString("status")) || "empty".equals(oxygen.optString("status"))) && count >= 0) {
                text.append(count == 0 ? getString(R.string.summary_oxygen_empty)
                        : getResources().getQuantityString(R.plurals.summary_oxygen, count, count));
            }
        }
        JSONObject scenarios = data.optJSONObject("scenarios");
        JSONObject transfer = scenarios == null ? null : scenarios.optJSONObject("dial_transfer");
        if (transfer != null && "skipped".equals(transfer.optString("status"))) {
            text.append(getString("photo_album_bytes_unavailable_for_restore".equals(transfer.optString("reason"))
                    && theme != null && theme.has("watch_file")
                    ? R.string.summary_album_preserved : R.string.summary_transfer_skipped));
        }
        return text.toString();
    }

    private String detailsText(JSONObject data) {
        JSONObject scenarios = data.optJSONObject("scenarios");
        if (scenarios == null) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        Iterator<String> keys = scenarios.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            int title = scenarioTitle(key);
            JSONObject item = scenarios.optJSONObject(key);
            if (title != 0 && item != null) {
                if (text.length() != 0) {
                    text.append('\n');
                }
                text.append(getString(R.string.scenario_line, getString(title),
                        getString(scenarioStatus(item.optString("status")))));
            }
        }
        return text.toString();
    }

    private static int scenarioTitle(String key) {
        return switch (key) {
            case "connection" -> R.string.scenario_connection;
            case "gatt_profile" -> R.string.scenario_profile;
            case "device_information" -> R.string.scenario_device;
            case "battery" -> R.string.read_battery;
            case "current_dial_slot" -> R.string.scenario_slot;
            case "activity_snapshot" -> R.string.scenario_activity;
            case "photo_capacity" -> R.string.scenario_photo_capacity;
            case "photo_api" -> R.string.scenario_photo_api;
            case "photo_geometry" -> R.string.scenario_photo_geometry;
            case "theme_preparation" -> R.string.scenario_theme_preparation;
            case "watchface_layout" -> R.string.scenario_layout;
            case "photo_dial_details" -> R.string.scenario_photo_details;
            case "current_dial_inventory" -> R.string.scenario_dial_support;
            case "dial_trial" -> R.string.scenario_dial_trial;
            case "dial_inventory" -> R.string.scenario_inventory;
            case "dial_transfer" -> R.string.scenario_transfer;
            case "dial_crc" -> R.string.scenario_crc;
            case "dial_install" -> R.string.scenario_install;
            case "dial_restore" -> R.string.scenario_restore;
            case "steps_history" -> R.string.scenario_steps_history;
            case "sleep" -> R.string.scenario_sleep;
            case "heart_rate" -> R.string.scenario_heart_rate;
            case "spo2" -> R.string.scenario_oxygen;
            case "stress" -> R.string.scenario_stress;
            case "workouts" -> R.string.scenario_workouts;
            case "time" -> R.string.scenario_time;
            case "time_format" -> R.string.scenario_time_format;
            case "weather" -> R.string.scenario_weather;
            case "weather_unit" -> R.string.scenario_weather_unit;
            case "wrist_raise" -> R.string.scenario_wrist_raise;
            case "background_heart_rate" -> R.string.scenario_background_heart_rate;
            case "notifications" -> R.string.scenario_notifications;
            case "calls" -> R.string.scenario_calls;
            case "read_alarms" -> R.string.scenario_alarms;
            default -> 0;
        };
    }

    private static int scenarioStatus(String value) {
        return switch (value) {
            case "verified" -> R.string.scenario_verified;
            case "empty" -> R.string.scenario_empty;
            case "failure" -> R.string.scenario_failure;
            case "running" -> R.string.scenario_running;
            default -> R.string.scenario_skipped;
        };
    }

    private static int terminalMessage(String terminal) {
        return switch (terminal) {
            case "completed" -> R.string.end_completed;
            case "partial" -> R.string.end_partial;
            case "interrupted" -> R.string.end_interrupted;
            case DiagnosticReport.CHECKPOINT_FAILED -> R.string.end_checkpoint_failure;
            case "permission_denied" -> R.string.end_permission_denied;
            case "permission_required" -> R.string.end_permission_required;
            case "no_matches" -> R.string.end_no_matches;
            case "multiple_matches" -> R.string.end_multiple_matches;
            case "bluetooth_off" -> R.string.end_bluetooth_off;
            case "bluetooth_unavailable" -> R.string.end_bluetooth_unavailable;
            case "location_off" -> R.string.end_location_off;
            case "scan_failed" -> R.string.end_scan_failed;
            case "limit_reached" -> R.string.end_limit;
            case "cancelled" -> R.string.end_cancelled;
            case "background" -> R.string.end_background;
            case "timeout" -> R.string.end_timeout;
            case "disconnected" -> R.string.end_disconnected;
            case "gatt_error", "request_rejected" -> R.string.end_gatt_error;
            case "malformed" -> R.string.end_malformed;
            case "model_mismatch" -> R.string.end_model_mismatch;
            case "model_unrecognized" -> R.string.end_model_unrecognized;
            case "model_ambiguous" -> R.string.end_model_ambiguous;
            case "official_only" -> R.string.end_legacy_report;
            default -> R.string.end_unexpected;
        };
    }

    @SuppressWarnings("deprecation")
    private void buildScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
        }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets applied = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(applied.left, applied.top, applied.right, applied.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout page = column();
        page.setPadding(dp(20), dp(20), dp(20), dp(32));
        page.setFocusableInTouchMode(true);
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));

        heading(page, R.string.neo_screen_title, 28, 0);
        label(page, R.string.intro, 16, MUTED, 4);
        recoveryHint = label(page, R.string.recovery_hint, 16, INK, 8);
        scanButton = button(page, R.string.scan, true);
        scanButton.setOnClickListener(view -> start());
        status = label(page, R.string.state_ready, 16, INK, 8);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        stopButton = button(page, R.string.cancel, false);
        stopButton.setOnClickListener(view -> {
            if (session != null) {
                session.cancel();
            }
        });

        storageMessage = label(page, R.string.storage_read_error, 16, INK, 8);
        storageMessage.setVisibility(View.GONE);
        storageMessage.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        results = column();
        page.addView(results, new LinearLayout.LayoutParams(-1, -2));
        reportHeading = heading(results, R.string.report, 20, 24);
        shareButton = button(results, R.string.share_report, true);
        shareButton.setOnClickListener(view -> shareReport());
        summary = label(results, R.string.end_completed, 16, INK, 8);
        summary.setPadding(dp(12), dp(12), dp(12), dp(12));
        summary.setBackground(shape(SURFACE, BORDER));
        summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        exportButton = button(results, R.string.export, false);
        exportButton.setOnClickListener(view -> openSavePicker());
        reportSwitch = button(results, R.string.show_previous_report, false);
        reportSwitch.setOnClickListener(view -> {
            showingPrevious = !showingPrevious;
            detailsExpanded = false;
            renderReport();
        });
        detailsButton = button(results, R.string.show_details, false);
        detailsButton.setOnClickListener(view -> {
            detailsExpanded = !detailsExpanded;
            renderReport();
        });
        details = label(results, R.string.report, 15, MUTED, 8);
        details.setTextIsSelectable(true);

        setContentView(root);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(flags, flags);
            }
        }
        root.requestApplyInsets();
        page.requestFocus();
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView heading(LinearLayout parent, int text, int size, int margin) {
        TextView title = label(parent, text, size, INK, margin);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            title.setAccessibilityHeading(true);
        }
        return title;
    }

    private TextView label(LinearLayout parent, int text, int size, int color, int margin) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2), 1f);
        add(parent, view, margin);
        return view;
    }

    private Button button(LinearLayout parent, int text, boolean primary) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setMinHeight(dp(48));
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        int foregroundColor = primary ? Color.WHITE : ACCENT;
        int fill = primary ? ACCENT : SURFACE;
        int disabledFill = primary ? 0xffe0e9e7 : BACKGROUND;
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[0]},
                new int[]{MUTED, foregroundColor}));
        android.graphics.drawable.StateListDrawable background = new android.graphics.drawable.StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, shape(disabledFill, BORDER));
        background.addState(new int[0], new RippleDrawable(ColorStateList.valueOf(primary ? 0x38ffffff : 0x26145a57),
                shape(fill, primary ? ACCENT : BORDER), null));
        button.setBackground(background);
        add(parent, button, 8);
        return button;
    }

    private GradientDrawable shape(int fill, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(12));
        shape.setStroke(dp(1), stroke);
        return shape;
    }

    private void add(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(child, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
