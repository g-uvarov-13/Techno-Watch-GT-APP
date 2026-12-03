package app.gtdial.lab;

import android.Manifest;
import android.app.Service;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.time.ZoneId;
import android.util.AtomicFile;
import android.util.Base64;
import org.json.JSONObject;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Process owner for the long-lived BLE session. The Activity only attaches its view listener. */
public final class WatchSessionService extends Service implements BleWatchSession.Listener {
    static final String ACTION_DISCONNECT="app.gtdial.lab.DISCONNECT";
    static final String ACTION_DRAIN_NOTIFICATIONS="app.gtdial.lab.DRAIN_NOTIFICATIONS";
    private static final String CHANNEL="watch_session";
    private final CopyOnWriteArrayList<BleWatchSession.Listener> listeners=new CopyOnWriteArrayList<>();
    public final class LocalBinder extends Binder {
        LocalBinder session() { return this; }
        WatchCapabilities capabilities(){return latestConnection.capabilities();}
        boolean isNeo(){return coordinator.family()==WatchDiscovery.Family.NEO;}
        boolean neoInstallActive(){return neoAttempt!=null;}
        boolean neoActivityReadPending(){return neoActivityReadPending;}
        boolean neoTimeSyncPending(){return neoTimeInFlight;}
        boolean setNeoWeatherEnabled(boolean enabled){
            AppPreferences prefs=new AppPreferences(WatchSessionService.this);
            if(prefs.activeFamily()!=WatchDiscovery.Family.NEO)return false;
            NeoWeatherSettings settings=new NeoWeatherSettings(WatchSessionService.this);
            if(enabled&&neoWeatherAttempt!=null&&!settings.enabled(prefs.savedDevice()))return false;
            if(!settings.enabled(prefs.savedDevice(),enabled))return false;
            if(!enabled&&neoWeatherAttempt!=null)neoWeatherAttempt.cancelled=true;
            if(enabled)pumpNeoWeather();
            return true;
        }
        boolean resumeNeoWeather(){
            AppPreferences prefs=new AppPreferences(WatchSessionService.this);
            NeoWeatherSettings settings=new NeoWeatherSettings(WatchSessionService.this);
            if(prefs.activeFamily()!=WatchDiscovery.Family.NEO||!settings.enabled(prefs.savedDevice())||neoWeatherAttempt!=null)return false;
            if(!settings.save(settings.load().resume()))return false;
            pumpNeoWeather();return true;
        }
        NeoTimeConfirmation prepareNeoTimeSync(){return WatchSessionService.this.prepareNeoTimeSync();}
        boolean confirmNeoTimeSync(NeoTimeConfirmation prepared){return WatchSessionService.this.confirmNeoTimeSync(prepared);}
        void cancelNeoTimeSync(NeoTimeConfirmation prepared){if(neoTimeConfirmation==prepared)neoTimeConfirmation=null;}
        boolean neoSelected(){return selectedCandidate!=null&&selectedCandidate.family==WatchDiscovery.Family.NEO&&scanDevices.containsKey(selectedCandidate.address);}
        void installNeoDial(String id,String palette){ui.post(()->startNeoDial(id,palette,0,null));}
        void installNeoProject(String id,int revision,String sha){ui.post(()->startNeoDial(id,null,revision,sha));}
        void cancelNeoDial(String attemptId){ui.post(()->{if(neoAttempt!=null&&neoAttempt.id.equals(attemptId))cancelNeoDialAttempt("cancelled_by_user");});}
        void startScan(){ui.post(WatchSessionService.this::startSharedScan);}
        void selectWatch(long generation,String address){ui.post(()->selectSharedWatch(generation,address));}
        void connectFoundWatch(){ui.post(WatchSessionService.this::connectSelectedWatch);}
        void disconnect(){ui.post(WatchSessionService.this::disconnectSelectedWatch);}
        boolean runActivitySnapshot(){
            if(isNeo())return startNeoActivityRefresh();
            if(!gtActive())return false;
            session.runActivitySnapshot();return true;
        }
        void refreshCurrentDialNow(){runGt(session::refreshCurrentDialNow);}
        void runSportsPage(){runGt(session::runSportsPage);}
        void runAlarmRead(){runGt(session::runAlarmRead);}
        void runAlarmWrite(AlarmTransferPlan plan){runGt(()->session.runAlarmWrite(plan));}
        void runLatestHeartRate(){runGt(session::runLatestHeartRate);}
        void runSleepHistoryPage(long from,long to){runGt(()->session.runSleepHistoryPage(from,to));}
        void readWeatherState(){runGt(session::readWeatherState);}
        void restoreWeather(){runGt(session::restoreWeather);}
        void sendWeather(WeatherSnapshot snapshot,String city,boolean forecast){runGt(()->session.sendWeather(snapshot,city,forecast));}
        void runReadOnlyProtocolProbe(){runGt(session::runReadOnlyProtocolProbe);}
        void recoverCapturedDynamicDialReceipt(){runGt(session::recoverCapturedDynamicDialReceipt);}
        void acquireCapturedStaging(){runGt(session::acquireCapturedStaging);}
        void recoverCapturedFragment(){runGt(session::recoverCapturedFragment);}
        boolean isAlbumConfigurationAvailable(){return gtActive()&&session.isAlbumConfigurationAvailable();}
        boolean isAlbumStageAvailable(){return gtActive()&&session.isAlbumStageAvailable();}
        void stageAlbumImage(byte[] image,String name,int pos,int color){runGt(()->session.stageAlbumImage(image,name,pos,color));}
        void installBundledDynamicDial(BundledDynamicDial.VerifiedPackage selected){runGt(()->session.installBundledDynamicDial(selected));}
        void installLocalDynamicDial(DynamicDialPackage selected,String name,String[] fields){runGt(()->session.installLocalDynamicDial(selected,name,fields));}
        void installLocalDynamicDial(DynamicDialPackage selected){runGt(()->session.installLocalDynamicDial(selected));}
        boolean hasPendingLocalRecovery(){return gtActive()&&session.hasPendingLocalRecovery();}
        void preparePendingLocalRecovery(){latestDynamicResult=null;runGt(()->session.preparePendingLocalRecovery());}
        void prepareLocalDynamicDial(String sha){latestDynamicResult=null;runGt(()->session.prepareLocalDynamicDial(sha));}
        void installConfirmedLocalDynamicDial(DynamicDialAuthorization.LocalConsent consent){latestDynamicResult=null;runGt(()->session.installConfirmedLocalDynamicDial(consent));}
        void cancelLocalDynamicDial(DynamicDialAuthorization.PreparedLocal prepared){runGt(()->session.cancelLocalDynamicDial(prepared));}
        DiagnosticLog journal() { return journal; }
        boolean hasFreshHealthRequest(String profile,long requestedAt){
            if(isNeo())return profile.equals(neoHealthProfile)&&requestedAt!=0
                &&(neoHealthRequestedAt==requestedAt||neoHealthFinishedAt==requestedAt);
            HealthEvidenceImporter.FreshRequest request=freshHealthRequest;
            return request!=null&&request.requestedAt==requestedAt&&request.profile.equals(profile);
        }
        boolean readFreshHealth(String profile,long requestedAt){
            if(isNeo())return startNeoHealth(profile,requestedAt);
            if(!gtActive())return false;
            freshHealthRequest=new HealthEvidenceImporter.FreshRequest(profile,latestAddress==null?"":latestAddress,requestedAt);
            if("SLEEP_PAGE".equals(profile)){long to=System.currentTimeMillis()/1000;session.runSleepHistoryPage(to-TsdbReadProtocol.MAX_RANGE_SECONDS,to);}
            else if("SPO2_PAGE".equals(profile))session.runSpo2Page();else if("HEART_LAST".equals(profile))session.runLatestHeartRate();
            return true;
        }
        void preparePhoneTimeSync(java.util.function.Consumer<PhoneTimeSyncProtocol.Prepared> ready,java.util.function.Consumer<String> refused){if(!gtActive()){refused.accept("Watch Neo: синхронизация времени пока недоступна");return;}latestPhoneTimeResult=null;latestPhoneTimeDetail="";session.preparePhoneTimeSync(prepared->ui.post(()->ready.accept(prepared)),error->ui.post(()->refused.accept(error)));}
        void confirmPhoneTimeSync(PhoneTimeSyncProtocol.Prepared prepared){runGt(()->session.confirmPhoneTimeSync(prepared));}
        void cancelPhoneTimeSync(PhoneTimeSyncProtocol.Prepared prepared){runGt(()->session.cancelPhoneTimeSync(prepared));}
        void fetchPhoneWeather(){ui.post(()->{if(phoneWeather!=null)phoneWeather.fetch(true);});}
        boolean phoneWeatherRunning(){return phoneWeather!=null&&phoneWeather.isRunning();}
        void phoneWeatherUiActive(boolean active){ui.post(()->{phoneWeatherUiActive=active;updateWeatherUsage();});}
        void resumeWeatherAfterFullExperiment(WeatherDeliveryController.Hold expected,java.util.function.Consumer<Boolean> done){
            if(!gtActive()){done.accept(false);return;}session.resumeWeatherAfterFullExperiment(expected,ok->ui.post(()->{if(ok&&weatherDelivery!=null)weatherDelivery.refreshed();done.accept(ok);}));
        }
        void enableWeeklyWeather(WeatherDeliveryController.Hold expected,java.util.function.Consumer<Boolean> done){
            if(!gtActive()){done.accept(false);return;}session.enableWeeklyWeather(expected,ok->ui.post(()->{if(ok&&weatherDelivery!=null)weatherDelivery.refreshed();done.accept(ok);}));
        }
        void pauseWeeklyWeather(java.util.function.Consumer<Boolean> done){if(!gtActive()){done.accept(false);return;}session.pauseWeeklyWeather(ok->ui.post(()->done.accept(ok)));}
        void setAutomaticWeeklyEnabled(boolean enabled,java.util.function.Consumer<Boolean> done){if(!gtActive()){done.accept(false);return;}session.setAutomaticWeeklyEnabled(enabled,ok->ui.post(()->{if(ok&&weatherDelivery!=null)weatherDelivery.refreshed();done.accept(ok);}));}
        ActivityHistoryStore history() { return activityHistory; }
        String activityDeviceAddress() { return latestAddress; }
        void attach(BleWatchSession.Listener listener) { if(listener!=null){listeners.addIfAbsent(listener);ui.post(()->{listener.onState(latestState);if(latestName!=null&&(coordinator.gtAllowed()||selectedCandidate!=null))listener.onWatchFound(latestName,latestAddress);listener.onProbeReady(latestReady);listener.onConnectionSnapshot(latestConnection);if(latestNeo!=null)listener.onNeoSnapshot(latestNeo);if(neoHealthFinishedAt!=0)listener.onNeoHealthFinished(neoHealthFinishedAt,neoHealthCount);listener.onNeoDialCurrent(latestNeoCurrent);if(latestNeoAttemptId!=null)listener.onNeoDialAttempt(latestNeoAttemptId);if(latestNeoResult!=null)listener.onNeoDialFinished(latestNeoAttemptId,latestNeoResult,latestNeoReason);if(!latestCandidates.isEmpty())listener.onWatchCandidates(scanGeneration,latestCandidates);listener.onPhoneWeatherChanged(phoneWeather!=null&&phoneWeather.isRunning(),latestPhoneWeatherMessage);if(latestBackup!=null)listener.onBackupReady(latestBackup);if(latestAlbumResult!=null)listener.onAlbumFinished(latestAlbumResult);if(latestStageResult!=null)listener.onStageFinished(latestStageResult,latestStageName,latestPriorAlias);if(latestActivityResult!=null&&!neoActivityReadPending)listener.onActivityFinished(latestActivityResult,latestActivity);if(latestWeatherResult!=null)listener.onWeatherReadFinished(latestWeatherResult,latestWeather);if(latestWeatherSendResult!=null)listener.onWeatherSendFinished(latestWeatherSendResult,latestWeatherSendDetail);if(latestPhoneTimeResult!=null&&!neoTimeInFlight)listener.onPhoneTimeSyncFinished(latestPhoneTimeResult,latestPhoneTimeDetail);if(latestDialProgress!=null)listener.onDialInstallProgress(latestDialProgress);if(latestDynamicResult!=null)listener.onDynamicDialFinished(latestDynamicResult);if(latestRecoveryResult!=null)listener.onDynamicDialRecoveryFinished(latestRecoveryResult);if(latestStagingBinary!=null&&latestStagingMetadata!=null)listener.onStagingAcquisitionReady(latestStagingBinary,latestStagingMetadata);if(latestAcquisitionResult!=null)listener.onStagingAcquisitionFinished(latestAcquisitionResult);if(latestFragmentResult!=null)listener.onFragmentRecoveryFinished(latestFragmentResult);if(latestCurrentDial!=null)listener.onCurrentDialSnapshot(latestCurrentDial);if(latestSleepHistory!=null)listener.onSleepHistoryFinished(latestSleepHistory);if(latestHeartRate!=null)listener.onLatestHeartRateFinished(latestHeartRate);if(latestSpo2!=null)listener.onSpo2Finished(latestSpo2);if(latestSports!=null)listener.onSportsPageFinished(latestSports);if(latestAlarms!=null)listener.onAlarmFinished(latestAlarms);});} }
        void detach(BleWatchSession.Listener listener) { listeners.remove(listener); }
    }
    private final IBinder binder = new LocalBinder();
    private final Handler ui=new Handler(Looper.getMainLooper());
    private BleWatchSession session;
    private final WatchSessionCoordinator coordinator=new WatchSessionCoordinator();
    private android.bluetooth.le.BluetoothLeScanner sharedScanner;
    private android.bluetooth.le.ScanCallback sharedScanCallback;
    private WatchDiscovery discovery;
    private WatchDiscovery.Candidate selectedCandidate;
    private final java.util.Map<String,android.bluetooth.BluetoothDevice> scanDevices=new java.util.HashMap<>();
    private java.util.List<WatchDiscovery.Candidate> latestCandidates=java.util.Collections.emptyList();
    private long scanGeneration,scanGrant,scanStartedNanos;
    private volatile boolean serviceStopping;
    private boolean transportUncertain;
    private volatile boolean scanPreparing,sharedScanning;
    private app.chasovoy.neodiag.NeoSession neoSession;
    private app.chasovoy.neodiag.NeoSession.Snapshot latestNeo;
    private boolean neoNotificationInFlight;
    private long neoNotificationReadyAt;
    private boolean neoActivityReadPending;
    private long neoHealthRequestedAt;
    private long neoHealthFinishedAt;
    private int neoHealthCount;
    private String neoHealthProfile="";
    private boolean neoTimeInFlight;
    private NeoTimeConfirmation neoTimeConfirmation;
    static final class NeoTimeConfirmation {
        final long generation,phoneTimeMillis,preparedElapsed;
        final String address;
        final ZoneId zone;
        final app.chasovoy.neodiag.NeoSession session;
        NeoTimeConfirmation(long generation,String address,app.chasovoy.neodiag.NeoSession session){
            this.generation=generation;this.address=address;this.session=session;
            phoneTimeMillis=System.currentTimeMillis();zone=ZoneId.systemDefault();preparedElapsed=android.os.SystemClock.elapsedRealtime();
        }
    }
    private NeoInstallAttempt neoAttempt;
    private app.chasovoy.neodiag.NeoOrdinaryDialPackage latestNeoCurrent;
    private String latestNeoAttemptId,latestNeoReason="";
    private Boolean latestNeoResult;
    /** The user request binds device, generation and exact verified package for its whole lifetime. */
    private static final class NeoInstallAttempt {
        final String id,address;
        final long generation,startedAt;
        final android.bluetooth.BluetoothDevice device;
        final boolean restoreConnection;
        final app.chasovoy.neodiag.NeoOrdinaryDialPackage selected;
        final app.chasovoy.neodiag.NeoOrdinaryDialJournal journal;
        app.chasovoy.neodiag.NeoOrdinaryDialSession installer;
        boolean cancelled,mutationStarted;
        int covered;
        long lastPublished;
        String lastPhase="PREPARE";
        NeoInstallAttempt(long generation,android.bluetooth.BluetoothDevice device,String address,boolean restoreConnection,
                app.chasovoy.neodiag.NeoOrdinaryDialPackage selected,app.chasovoy.neodiag.NeoOrdinaryDialJournal journal) {
            this.id=journal.attemptId;this.generation=generation;this.device=device;this.address=address;this.restoreConnection=restoreConnection;
            this.selected=selected;this.journal=journal;startedAt=android.os.SystemClock.elapsedRealtime();
        }
    }
    private final Runnable sharedScanTimeout=()->finishSharedScan(scanGeneration);
    private boolean gtActive(){return !serviceStopping&&!transportUncertain&&coordinator.gtAllowed()&&!scanPreparing&&!sharedScanning&&scanGrant==0;}
    private void runGt(Runnable action){if(gtActive())action.run();else publishState("Эта функция пока недоступна для Watch Neo");}

    private PhoneWeatherController phoneWeather;
    private WeatherDeliveryController weatherDelivery;
    private boolean phoneWeatherUiActive;
    private void updateWeatherUsage(){if(phoneWeather!=null)phoneWeather.setActive(phoneWeatherUiActive||latestConnection.isConnected());}
    private String latestPhoneWeatherMessage="Погода телефона обновляется автоматически каждые 30 минут";
    private DiagnosticLog journal;
    private volatile HealthEvidenceImporter.FreshRequest freshHealthRequest;
    private ActivityHistoryStore activityHistory;
    private final ExecutorService historyExecutor=Executors.newSingleThreadExecutor();
    private final Object historyLifecycle=new Object();
    private boolean historyStopping;
    private String latestState="Готово к поиску", latestName;
    private volatile String latestAddress;
    private boolean latestReady;
    private File latestBackup;
    private Boolean latestAlbumResult,latestStageResult,latestActivityResult,latestDynamicResult,latestRecoveryResult,latestAcquisitionResult;
    private File latestStagingBinary,latestStagingMetadata;
    private Boolean latestFragmentResult;
    private Boolean latestWeatherResult;
    private Boolean latestWeatherSendResult;
    private Boolean latestPhoneTimeResult;
    private String latestPhoneTimeDetail="";
    private String latestWeatherSendDetail;
    private String latestStageName,latestPriorAlias;
    private ActivitySnapshot latestActivity;
    private WeatherReadProtocol.Result latestWeather;
    private CurrentDialSnapshot latestCurrentDial;
    private DialInstallProgress latestDialProgress;
    private TsdbReadProtocol.Result latestSleepHistory,latestHeartRate,latestSpo2;
    private TsdbReadProtocol.Result latestSports;
    private AlarmProtocol.Result latestAlarms;
    private ConnectionSnapshot latestConnection=ConnectionSnapshot.notReady("Готово к поиску");
    private String lastNotification=""; private long lastNotificationAt;
    private NeoWeatherAttempt neoWeatherAttempt;

    private static final class NeoWeatherAttempt {
        final app.chasovoy.neodiag.NeoSession session;
        final String address,selection,revision;
        final long generation,fetchedAt;
        final NeoWeatherDeliveryState state;
        boolean cancelled;
        NeoWeatherAttempt(app.chasovoy.neodiag.NeoSession session,String address,String selection,long generation,long fetchedAt,String revision,NeoWeatherDeliveryState state){
            this.session=session;this.address=address;this.selection=selection;this.generation=generation;this.fetchedAt=fetchedAt;this.revision=revision;this.state=state;
        }
    }

    private void pumpNeoWeather(){
        if(neoWeatherAttempt!=null||!neoTimeAvailable()||android.os.SystemClock.elapsedRealtime()<neoNotificationReadyAt)return;
        String address=selectedCandidate.address;
        NeoWeatherSettings settings=new NeoWeatherSettings(this);
        if(!settings.enabled(address))return;
        WeatherDeliveryController.Delivery delivery=WeatherDeliveryController.cached(this);
        if(delivery==null)return;
        NeoWeatherDeliveryState state=settings.load();
        WeatherSnapshot snapshot=delivery.snapshot;
        java.util.List<app.chasovoy.neodiag.NeoSession.WeatherDay> forecast=null;
        if(new WeatherPayload(snapshot).readyForWeekly()){
            forecast=new java.util.ArrayList<>(7);
            forecast.add(neoWeatherDay(snapshot.wmoCode,snapshot.dailyMinC,snapshot.dailyMaxC));
            for(WeatherSnapshot.ForecastDay day:snapshot.forecast)
                forecast.add(neoWeatherDay(day.wmoCode,day.lowC,day.highC));
        }
        String identity=NeoWeatherDeliveryState.identity(address,delivery.selectionIdentity,delivery.snapshotIdentity,
            forecast==null?null:snapshot.forecastJson());
        String revision=WeatherDeliveryController.weeklyIdentity(address,delivery);
        if(!state.canStart(identity)||!settings.freshAfterReadFailure(state,snapshot.fetchedAtMs,revision))return;
        app.chasovoy.neodiag.NeoSession.WeatherRequest request;
        try{
            request=new app.chasovoy.neodiag.NeoSession.WeatherRequest(
                delivery.city,WeatherCodeMapper.neoDescribe(snapshot.wmoCode),(int)Math.round(snapshot.temperatureC),forecast);
        }catch(IllegalArgumentException invalid){
            onLog("NEO_WEATHER input rejected");return;
        }
        NeoWeatherDeliveryState started=state.start(identity);
        if(!settings.save(started))return;
        NeoWeatherAttempt attempt=new NeoWeatherAttempt(neoSession,address,delivery.selectionIdentity,scanGeneration,snapshot.fetchedAtMs,revision,started);
        neoWeatherAttempt=attempt;
        boolean weekly=forecast!=null;
        if(!attempt.session.sendWeather(request,()->neoWeatherAuthorized(attempt,snapshot,weekly),
                ok->ui.post(()->finishNeoWeather(attempt,ok)))){
            neoWeatherAttempt=null;
            settings.save(state);
        }else each(l->l.onPhoneWeatherChanged(phoneWeather!=null&&phoneWeather.isRunning(),latestPhoneWeatherMessage));
    }

    private static app.chasovoy.neodiag.NeoSession.WeatherDay neoWeatherDay(int wmo,double low,double high){
        return new app.chasovoy.neodiag.NeoSession.WeatherDay(WeatherCodeMapper.neoDescribe(wmo),(int)Math.round(low),(int)Math.round(high));
    }

    private boolean neoWeatherAuthorized(NeoWeatherAttempt attempt,WeatherSnapshot snapshot,boolean weekly){
        AppPreferences prefs=new AppPreferences(this);
        return !serviceStopping&&!attempt.cancelled&&neoWeatherAttempt==attempt&&neoSession==attempt.session&&coordinator.current(attempt.generation)
            &&prefs.activeFamily()==WatchDiscovery.Family.NEO&&prefs.savedDevice().equals(attempt.address)
            &&new NeoWeatherSettings(this).enabled(attempt.address)
            &&attempt.selection.equals(WeatherDeliveryController.selectionIdentity(
                getSharedPreferences("gt_dial_preferences",MODE_PRIVATE)))
            &&(weekly?new WeatherPayload(snapshot).readyForWeekly():new WeatherPayload(snapshot).readyForBle());
    }

    private void finishNeoWeather(NeoWeatherAttempt attempt,boolean ok){
        finishNeoWeather(attempt,ok,false);
    }

    private void finishNeoWeather(NeoWeatherAttempt attempt,boolean ok,boolean prewriteLinkLost){
        if(neoWeatherAttempt!=attempt)return;
        neoWeatherAttempt=null;
        NeoWeatherSettings settings=new NeoWeatherSettings(this);
        if(settings.enabled(attempt.address)){
            boolean saved=settings.complete(attempt.state,attempt.address,ok,prewriteLinkLost?attempt.fetchedAt:0,attempt.revision);
            onLog("NEO_WEATHER transmitted="+ok+" status_saved="+saved);
        }
        each(l->l.onPhoneWeatherChanged(phoneWeather!=null&&phoneWeather.isRunning(),latestPhoneWeatherMessage));
        if(ok)drainNotifications();
    }

    private final Runnable strengthIdleTick=new Runnable(){public void run(){WorkoutInactivityController.reconcile(WatchSessionService.this);DiagnosticRetention.request(WatchSessionService.this);ui.postDelayed(this,30000);}};
    private final Runnable notificationSignal=()->ui.post(this::drainNotifications);
    private boolean neoNotificationsAllowed(){
        AppPreferences preferences=new AppPreferences(this);
        return !serviceStopping&&!transportUncertain&&!scanPreparing&&!sharedScanning&&neoAttempt==null
            &&neoSession!=null&&latestConnection.isConnected()&&latestNeo!=null
            &&selectedCandidate!=null&&selectedCandidate.family==WatchDiscovery.Family.NEO
            &&coordinator.family()==WatchDiscovery.Family.NEO
            &&preferences.activeFamily()==WatchDiscovery.Family.NEO
            &&selectedCandidate.address.equals(preferences.savedDevice())
            &&selectedCandidate.address.equals(latestNeo.deviceAddress)
            &&preferences.notificationForwardingEnabled()
            &&androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(this).contains(getPackageName());
    }
    private void drainNotifications(){
        if(session!=null&&gtActive()){session.onNotificationAvailable();return;}
        if(neoTimeInFlight||neoWeatherAttempt!=null)return;
        if(neoActivityReadPending||neoHealthRequestedAt!=0)return;
        if(!neoNotificationsAllowed()){NotificationForwardingService.clearPending();pumpNeoWeather();return;}
        if(neoNotificationInFlight||android.os.SystemClock.elapsedRealtime()<neoNotificationReadyAt)return;
        AppPreferences preferences=new AppPreferences(this);
        NotificationRequest request;
        do{request=NotificationForwardingService.drainPending();}
        while(request!=null&&(!request.matchesDestination("NEO",selectedCandidate.address)||!preferences.notificationPackages().contains(request.packageName)));
        if(request==null){pumpNeoWeather();return;}
        app.chasovoy.neodiag.NeoSession sending=neoSession;
        long generation=scanGeneration;
        String address=selectedCandidate.address;
        String sourcePackage=request.packageName;
        neoNotificationInFlight=true;
        NotificationDiagnostics.event(this,"NEO",sourcePackage,"BLE_STARTED");
        sending.sendNotification(request.title,request.text,ok->ui.post(()->{
            NotificationDiagnostics.event(this,"NEO",sourcePackage,ok?"ANDROID_BLE_WRITE_OK":"BLE_FAILED");
            if(serviceStopping||!coordinator.current(generation)||neoSession!=sending)return;
            neoNotificationInFlight=false;
            if(!ok){NotificationForwardingService.clearPending();return;}
            getSharedPreferences("gt_dial_preferences",MODE_PRIVATE).edit()
                .putLong("notification.neo.last-transmitted-at",System.currentTimeMillis())
                .putString("notification.neo.last-transmitted-address",address).apply();
            neoNotificationReadyAt=android.os.SystemClock.elapsedRealtime()+160;
            ui.postDelayed(()->{if(coordinator.current(generation)&&neoSession==sending)drainNotifications();},160);
        }));
    }
    private boolean startNeoActivityRefresh(){
        AppPreferences preferences=new AppPreferences(this);
        if(serviceStopping||transportUncertain||scanPreparing||sharedScanning||neoAttempt!=null||neoActivityReadPending
                ||neoHealthRequestedAt!=0||neoNotificationInFlight||neoTimeInFlight||neoWeatherAttempt!=null||neoSession==null||latestNeo==null||!latestConnection.isConnected()
                ||coordinator.family()!=WatchDiscovery.Family.NEO||preferences.activeFamily()!=WatchDiscovery.Family.NEO
                ||selectedCandidate==null||selectedCandidate.family!=WatchDiscovery.Family.NEO
                ||!selectedCandidate.address.equals(preferences.savedDevice()))return false;
        neoActivityReadPending=true;
        if(!neoSession.refreshActivity()){neoActivityReadPending=false;return false;}
        return true;
    }
    private boolean neoTimeAvailable(){
        AppPreferences preferences=new AppPreferences(this);
        return !serviceStopping&&!transportUncertain&&!scanPreparing&&!sharedScanning&&neoAttempt==null
            &&!neoActivityReadPending&&neoHealthRequestedAt==0&&!neoNotificationInFlight&&!neoTimeInFlight&&neoWeatherAttempt==null
            &&neoSession!=null&&latestNeo!=null&&latestConnection.isConnected()
            &&coordinator.family()==WatchDiscovery.Family.NEO&&preferences.activeFamily()==WatchDiscovery.Family.NEO
            &&selectedCandidate!=null&&selectedCandidate.family==WatchDiscovery.Family.NEO
            &&selectedCandidate.address.equals(preferences.savedDevice())&&selectedCandidate.address.equals(latestNeo.deviceAddress);
    }
    private NeoTimeConfirmation prepareNeoTimeSync(){
        if(!neoTimeAvailable())return null;
        NeoTimeConfirmation prepared=new NeoTimeConfirmation(scanGeneration,selectedCandidate.address,neoSession);
        if(!neoTimeInRange(prepared.phoneTimeMillis,prepared.zone))return null;
        neoTimeConfirmation=prepared;return prepared;
    }
    private static boolean neoTimeInRange(long millis,ZoneId zone){
        if(millis<0)return false;
        long seconds=Math.floorDiv(millis,1000L)+zone.getRules().getOffset(java.time.Instant.ofEpochMilli(millis)).getTotalSeconds()-28800L;
        return seconds>=0&&seconds<=0xFFFFFFFFL;
    }
    private boolean confirmNeoTimeSync(NeoTimeConfirmation prepared){
        if(prepared==null||neoTimeConfirmation!=prepared)return false;
        neoTimeConfirmation=null;
        long now=System.currentTimeMillis(),elapsed=android.os.SystemClock.elapsedRealtime();
        if(!neoTimeAvailable()||!coordinator.current(prepared.generation)||neoSession!=prepared.session
                ||!prepared.address.equals(selectedCandidate.address)||!prepared.zone.equals(ZoneId.systemDefault())
                ||elapsed<prepared.preparedElapsed||elapsed-prepared.preparedElapsed>120000
                ||Math.abs((now-prepared.phoneTimeMillis)-(elapsed-prepared.preparedElapsed))>2000
                ||!neoTimeInRange(now,prepared.zone))return false;
        neoTimeInFlight=true;latestPhoneTimeResult=null;latestPhoneTimeDetail="";
        prepared.session.sendTime(now,prepared.zone,ok->ui.post(()->{
            if(serviceStopping||!coordinator.current(prepared.generation)||!neoTimeInFlight)return;
            neoTimeInFlight=false;latestPhoneTimeResult=ok;
            latestPhoneTimeDetail=ok?"NEO_BLUETOOTH_TX":"SESSION_STOPPED: NEO_TIME_TX";
            each(l->l.onPhoneTimeSyncFinished(ok,latestPhoneTimeDetail));
            if(ok){
                neoNotificationReadyAt=android.os.SystemClock.elapsedRealtime()+160;
                ui.postDelayed(()->{if(coordinator.current(prepared.generation)&&neoSession==prepared.session)drainNotifications();},160);
            }else NotificationForwardingService.clearPending();
        }));
        return true;
    }
    private boolean startNeoHealth(String profile,long requestedAt){
        if(!neoTimeAvailable()||requestedAt<=0)return false;
        boolean oxygen="SPO2_PAGE".equals(profile),sleep="SLEEP_PAGE".equals(profile);
        if(!oxygen&&!sleep&&!"HEART_LAST".equals(profile))return false;
        app.chasovoy.neodiag.NeoSession session=neoSession;
        long generation=scanGeneration;
        String device=selectedCandidate.address;
        neoHealthRequestedAt=requestedAt;
        neoHealthFinishedAt=0;
        neoHealthProfile=profile;
        java.util.function.Consumer<org.json.JSONObject> completion=result->ui.post(()->{
            if(neoSession!=session||!coordinator.current(generation)||neoHealthRequestedAt!=requestedAt)return;
            if(result==null){finishNeoHealth(requestedAt,-1);return;}
            synchronized(historyLifecycle){
                if(historyStopping){finishNeoHealth(requestedAt,-1);return;}
                historyExecutor.execute(()->{
                    int saved=-1;
                    try{saved=NeoHealthImport.save(ExpansionStore.get(this),device,result,requestedAt,profile);}
                    catch(Exception failure){onLog("NEO_HEALTH import failed: "+failure.getClass().getSimpleName());}
                    int count=saved;
                    ui.post(()->{
                        if(neoSession==session&&coordinator.current(generation))finishNeoHealth(requestedAt,count);
                    });
                });
            }
        });
        if(oxygen?session.refreshOxygen(completion):sleep?session.refreshSleepHistory(completion):session.refreshHeartHistory(completion))return true;
        neoHealthRequestedAt=0;
        return false;
    }
    private void finishNeoHealth(long requestedAt,int count){
        if(requestedAt==0||neoHealthRequestedAt!=requestedAt)return;
        neoHealthRequestedAt=0;
        neoHealthFinishedAt=requestedAt;
        neoHealthCount=count;
        if(count>0)new AppPreferences(this).lastSourceAt("SPO2_PAGE".equals(neoHealthProfile)?"spo2":"SLEEP_PAGE".equals(neoHealthProfile)?"sleep":"heart",System.currentTimeMillis());
        each(listener->listener.onNeoHealthFinished(requestedAt,count));
        drainNotifications();
    }
    private void saveNeoActivity(app.chasovoy.neodiag.NeoSession.Snapshot snapshot,long generation,boolean restoringConnection){
        final String device=snapshot.deviceAddress;
        final ZoneId zone=ZoneId.of(snapshot.phoneZoneId);
        synchronized(historyLifecycle){
            if(historyStopping)return;
            historyExecutor.execute(()->{
                ActivitySnapshot activity=null;boolean saved=false;
                try{
                    activity=ActivitySnapshot.fromNeo(snapshot);
                    activityHistory.recordNeo(device,activity,zone);saved=true;
                }catch(RuntimeException e){onLog("ACTIVITY_HISTORY Neo save failed: "+e.getClass().getSimpleName());}
                final ActivitySnapshot result=activity;final boolean success=saved;
                ui.post(()->{
                    if(serviceStopping||!coordinator.current(generation)||selectedCandidate==null
                            ||selectedCandidate.family!=WatchDiscovery.Family.NEO||!device.equals(selectedCandidate.address))return;
                    neoActivityReadPending=false;latestActivityResult=success;
                    if(success)latestActivity=result;
                    each(l->l.onActivityFinished(success,result));
                    if(!success)publishState("Показатели Neo прочитаны, но сохранить их не удалось");
                    if(restoringConnection)NotificationForwardingService.clearPending();
                    else drainNotifications();
                });
            });
        }
    }
    @Override public void onCreate() {
        super.onCreate();
        WeatherDeliveryController.initializeAutomaticPolicy(this);
        NeoWeatherSettings neoWeather=new NeoWeatherSettings(this);
        NeoWeatherDeliveryState recovered=neoWeather.load();
        if(recovered.phase==NeoWeatherDeliveryState.Phase.TRANSMITTING)neoWeather.save(recovered.finish(false));
        journal = new DiagnosticLog(this);
        activityHistory=new ActivityHistoryStore(this);
        session = new BleWatchSession(this, this);
        AppPreferences initialPreferences=new AppPreferences(this);
        coordinator.selected(0,initialPreferences.activeFamily(),()->{});
        if(initialPreferences.activeFamily()==WatchDiscovery.Family.NEO){
            latestName=initialPreferences.savedDeviceName();latestAddress=initialPreferences.savedDevice();
            latestState="Watch Neo отключены";latestConnection=ConnectionSnapshot.neo(false,false,latestState);
        }
        NotificationSessionBridge.install(notificationSignal);
        createChannel();
        startForeground(7, notification("Watch session ready"));
        weatherDelivery=new WeatherDeliveryController(this,ui,(delivery,accepted)->{if(gtActive())session.offerWeather(delivery,accepted);else accepted.accept(false);},this::onLog);
        phoneWeather=new PhoneWeatherController(this,ui,new PhoneWeatherController.Listener(){
            public void changed(boolean busy,String message){latestPhoneWeatherMessage=message;each(l->l.onPhoneWeatherChanged(busy,message));}
            public void snapshotSaved(){weatherDelivery.refreshed();pumpNeoWeather();}
            public void log(String message){onLog(message);}
        });
        updateWeatherUsage();
        if(new AppPreferences(this).activeFamily()==WatchDiscovery.Family.GT)session.recoverPersistedSession();
        ui.post(strengthIdleTick);
    }
    @Override public IBinder onBind(Intent intent) { return binder; }
    @Override public int onStartCommand(Intent intent, int flags, int startId) { if(intent!=null&&ACTION_DISCONNECT.equals(intent.getAction()))disconnectSelectedWatch(); return START_STICKY; }
    @Override public void onDestroy() { serviceStopping=true;NotificationForwardingService.clearPending();stopSharedScan();coordinator.stop();releaseScanGrant(); ui.removeCallbacks(strengthIdleTick); if(weatherDelivery!=null)weatherDelivery.close();if(phoneWeather!=null)phoneWeather.close(); NotificationSessionBridge.clear(notificationSignal); if (session != null) session.close(); session = null; listeners.clear(); synchronized(historyLifecycle){historyStopping=true;historyExecutor.execute(activityHistory::close);historyExecutor.shutdown();} if(journal!=null)journal.close();super.onDestroy(); }
    @android.annotation.SuppressLint("MissingPermission")
    private void startSharedScan(){
        if(neoAttempt!=null){publishState("Дождитесь завершения установки или отмените её");return;}
        if(serviceStopping||transportUncertain){publishState("Bluetooth остановлен после ошибки. Перезапустите приложение");return;}
        if(latestConnection.isConnected()||latestConnection.isConnecting()){publishState("Сначала отключите часы перед новым поиском");return;}
        scanPreparing=true;
        scanGeneration=coordinator.begin();
        if(transportUncertain){scanPreparing=false;publishState("Bluetooth остановлен после ошибки закрытия соединения. Перезапустите приложение");return;}
        final long generation=scanGeneration;
        if(!stopSharedScan()){releaseScanGrant();scanPreparing=false;publishState("Не удалось остановить поиск Bluetooth");return;}releaseScanGrant();
        selectedCandidate=null;latestCandidates=java.util.Collections.emptyList();
        discovery=new WatchDiscovery();scanDevices.clear();
        latestReady=false;latestNeo=null;
        each(l->{l.onProbeReady(false);l.onNeoSnapshot(null);l.onWatchCandidates(generation,java.util.Collections.emptyList());});
        publishState("Подготавливаю поиск часов…");
        session.prepareNeo(grant->ui.post(()->{
            if(!coordinator.current(generation)){app.chasovoy.neodiag.BleTransportLease.release(grant);return;}
            scanGrant=grant;
            try{
                android.bluetooth.BluetoothManager manager=getSystemService(android.bluetooth.BluetoothManager.class);
                android.bluetooth.BluetoothAdapter adapter=manager==null?null:manager.getAdapter();
                if(adapter==null||!adapter.isEnabled()){failSharedScan(generation,"Bluetooth выключен");return;}
                sharedScanner=adapter.getBluetoothLeScanner();
                if(sharedScanner==null){failSharedScan(generation,"BLE-сканер недоступен");return;}
                sharedScanCallback=new android.bluetooth.le.ScanCallback(){
                    @Override public void onScanResult(int type,android.bluetooth.le.ScanResult result){
                        ui.post(()->acceptSharedScan(generation,this,result));
                    }
                    @Override public void onScanFailed(int code){
                        ui.post(()->{if(coordinator.current(generation)&&this==sharedScanCallback)failSharedScan(generation,"Ошибка сканирования: "+code);});
                    }
                };
                scanPreparing=false;sharedScanning=true;
                scanStartedNanos=android.os.SystemClock.elapsedRealtimeNanos();
                sharedScanner.startScan(null,new android.bluetooth.le.ScanSettings.Builder().setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY).build(),sharedScanCallback);
                ui.postDelayed(sharedScanTimeout,15_000);
                publishState("Ищу TECNO Watch GT и Neo…");
            }catch(RuntimeException e){failSharedScan(generation,"Не удалось начать поиск Bluetooth");}
        }),reason->ui.post(()->{if(coordinator.current(generation))failSharedScan(generation,reason);}));
    }

    @android.annotation.SuppressLint("MissingPermission")
    private void acceptSharedScan(long generation,android.bluetooth.le.ScanCallback callback,android.bluetooth.le.ScanResult result){
        if(!coordinator.current(generation)||callback!=sharedScanCallback||!sharedScanning||result==null)return;
        long received=android.os.SystemClock.elapsedRealtimeNanos();
        if(received-scanStartedNanos>=15_000_000_000L){finishSharedScan(generation);return;}
        if(result.getTimestampNanos()<scanStartedNanos||result.getTimestampNanos()>received)return;
        try{
            android.bluetooth.le.ScanRecord record=result.getScanRecord();
            android.bluetooth.BluetoothDevice device=result.getDevice();
            String advertised=record==null?null:record.getDeviceName();
            String fallback=device==null?null:device.getName();
            if(discovery.add(advertised,fallback,device==null?null:device.getAddress(),result.getRssi())){
                if(record!=null&&((record.getServiceUuids()!=null&&record.getServiceUuids().size()>32)
                        ||(record.getManufacturerSpecificData()!=null&&record.getManufacturerSpecificData().size()>32))){
                    failSharedScan(generation,"Превышен предел данных объявления");return;
                }
                scanDevices.put(device.getAddress().toUpperCase(java.util.Locale.ROOT),device);
            }
        }catch(RuntimeException e){failSharedScan(generation,"Некорректные данные поиска Bluetooth");}
    }

    private void finishSharedScan(long generation){
        if(!coordinator.current(generation)||!sharedScanning)return;
        if(!stopSharedScan()){failSharedScan(generation,"Не удалось остановить поиск Bluetooth");return;}
        latestCandidates=discovery.candidates();
        WatchDiscovery.Candidate only=discovery.onlyCandidate();
        if(only!=null){selectSharedWatch(generation,only.address);return;}
        if(latestCandidates.isEmpty()){failSharedScan(generation,"Часы не найдены");return;}
        publishState("Выберите найденные часы");
        each(l->l.onWatchCandidates(generation,latestCandidates));
    }

    private boolean stopSharedScan(){
        ui.removeCallbacks(sharedScanTimeout);
        android.bluetooth.le.BluetoothLeScanner previous=sharedScanner;
        android.bluetooth.le.ScanCallback callback=sharedScanCallback;
        sharedScanner=null;sharedScanCallback=null;sharedScanning=false;
        if(previous==null||callback==null)return true;
        try {
            previous.stopScan(callback);
            return true;
        } catch (SecurityException revoked) {
            onLog("BLE scan stop denied: permission revoked");
        } catch (RuntimeException failure) {
            onLog("BLE scan stop failed");
        }
        transportUncertain=true;
        return false;
    }
    private void releaseScanGrant(){
        app.chasovoy.neodiag.BleTransportLease.release(scanGrant);scanGrant=0;
    }
    private void failSharedScan(long generation,String reason){
        if(!coordinator.current(generation))return;
        stopSharedScan();releaseScanGrant();scanPreparing=false;
        selectedCandidate=null;latestCandidates=java.util.Collections.emptyList();scanDevices.clear();
        each(l->l.onWatchCandidates(generation,java.util.Collections.emptyList()));
        publishState(reason);
    }

    private void clearBackendResults(){
        neoHealthRequestedAt=0;
        neoHealthFinishedAt=0;
        neoHealthProfile="";
        if(neoWeatherAttempt!=null)finishNeoWeather(neoWeatherAttempt,false);
        neoTimeInFlight=false;neoTimeConfirmation=null;
        neoActivityReadPending=false;
        neoNotificationInFlight=false;neoNotificationReadyAt=0;
        latestNeoCurrent=null;latestNeoResult=null;latestNeoAttemptId=null;
        each(l->l.onNeoDialCurrent(null));
        latestNeo=null;latestReady=false;freshHealthRequest=null;
        latestCurrentDial=null;latestActivity=null;latestActivityResult=null;
        latestSleepHistory=null;latestHeartRate=null;latestSpo2=null;latestSports=null;latestAlarms=null;
        latestWeather=null;latestWeatherResult=null;latestWeatherSendResult=null;latestPhoneTimeResult=null;
        latestBackup=null;latestAlbumResult=null;latestStageResult=null;latestDynamicResult=null;
        latestRecoveryResult=null;latestAcquisitionResult=null;latestFragmentResult=null;latestDialProgress=null;
        latestStagingBinary=null;latestStagingMetadata=null;
        NotificationForwardingService.clearPending();
        each(l->{l.onConnectionReset();l.onProbeReady(false);l.onNeoSnapshot(null);});
    }
    private void selectSharedWatch(long generation,String address){
        if(neoAttempt!=null||!coordinator.current(generation)||sharedScanning||scanPreparing||scanGrant==0||discovery==null)return;
        WatchDiscovery.Candidate candidate=discovery.byAddress(address);
        android.bluetooth.BluetoothDevice device=scanDevices.get(address);
        if(candidate==null||device==null)return;
        AppPreferences preferences=new AppPreferences(this);
        if(!preferences.selectDevice(candidate.family,candidate.address,candidate.name)){
            failSharedScan(generation,"Не удалось сохранить выбранные часы");return;
        }
        clearBackendResults();
        selectedCandidate=candidate;latestCandidates=java.util.Collections.emptyList();
        coordinator.selected(generation,candidate.family,()->{});
        latestName=candidate.name;latestAddress=candidate.address;
        latestConnection=candidate.family==WatchDiscovery.Family.NEO?ConnectionSnapshot.neo(false,false,"Watch Neo выбраны"):ConnectionSnapshot.notReady("Watch GT выбраны");
        each(l->{l.onWatchFound(candidate.name,candidate.address);l.onConnectionSnapshot(latestConnection);});
        if(candidate.family==WatchDiscovery.Family.GT){
            releaseScanGrant();
            session.selectCandidate(device,candidate.name,()->{});
        }
        publishState("Часы найдены. Нажмите «Подключить»");
    }

    private void connectSelectedWatch(){
        connectSelectedWatch(false);
    }
    private void connectSelectedWatch(boolean restoringConnection){
        if(neoAttempt!=null){publishState("Дождитесь завершения установки или отмените её");return;}
        if(serviceStopping||transportUncertain)return;
        WatchDiscovery.Candidate candidate=selectedCandidate;
        if(candidate==null){if(gtActive()){session.connectFoundWatch();return;}publishState("Сначала найдите и выберите часы");return;}
        if(sharedScanning||scanPreparing){publishState("Дождитесь завершения поиска часов");return;}
        if(candidate.family==WatchDiscovery.Family.GT){runGt(session::connectFoundWatch);return;}
        if(neoSession!=null)return;
        // A new ordinary session owns a fresh grant, including after a dial install.
        if(scanGrant==0) {
            scanGeneration=coordinator.begin();
            if(transportUncertain){
                latestConnection=ConnectionSnapshot.neo(false,false,"Bluetooth остановлен после ошибки закрытия соединения. Перезапустите приложение");
                each(l->l.onConnectionSnapshot(latestConnection));publishState(latestConnection.connectionMessage());updateWeatherUsage();return;
            }
            scanGrant=app.chasovoy.neodiag.BleTransportLease.grantNeo(0);
            if(scanGrant==0){
                latestConnection=ConnectionSnapshot.neo(false,false,"Bluetooth занят другой сессией");
                each(l->l.onConnectionSnapshot(latestConnection));publishState(latestConnection.connectionMessage());updateWeatherUsage();return;
            }
        }
        latestNeoCurrent=null;each(l->l.onNeoDialCurrent(null));
        long generation=scanGeneration;
        latestConnection=ConnectionSnapshot.neoConnecting("Подключаю Watch Neo…");each(l->l.onConnectionSnapshot(latestConnection));
        try{
            neoSession=new app.chasovoy.neodiag.NeoSession(this,scanGrant,
                app.chasovoy.neodiag.NeoSession.Mode.SERVICE_PROVEN_READS,new app.chasovoy.neodiag.NeoSession.Listener(){
                    public void onStatus(String message){if(coordinator.current(generation)){latestConnection=ConnectionSnapshot.neoConnecting(message);each(l->l.onConnectionSnapshot(latestConnection));publishState(message);}}
                    public void onReady(app.chasovoy.neodiag.NeoSession.Snapshot snapshot){
                        if(!coordinator.current(generation))return;
                        neoActivityReadPending=true;
                        neoNotificationInFlight=false;neoNotificationReadyAt=0;NotificationForwardingService.clearPending();
                        if((snapshot.currentId>=0&&snapshot.currentId!=100)||(snapshot.currentSlot>=0&&snapshot.currentSlot!=6)){
                            if(!new AppPreferences(WatchSessionService.this).clearNeoReceipt(candidate.address))
                                journal.append("Neo: не удалось сохранить сброс сведений о текущем циферблате");
                            latestNeoCurrent=null;each(l->l.onNeoDialCurrent(null));
                        }
                        latestNeo=snapshot;latestConnection=ConnectionSnapshot.neo(true,true,"TECNO Watch Neo готовы");
                        each(l->{l.onConnectionSnapshot(latestConnection);l.onNeoSnapshot(snapshot);});
                        saveNeoActivity(snapshot,generation,restoringConnection);
                        publishState("TECNO Watch Neo готовы");
                        if(restoringConnection){if(phoneWeather!=null)phoneWeather.armAfterConnectionRestore();}
                        else updateWeatherUsage();
                    }
                    public void onActivity(app.chasovoy.neodiag.NeoSession.Snapshot snapshot){
                        if(!coordinator.current(generation)||!candidate.address.equals(snapshot.deviceAddress))return;
                        latestNeo=snapshot;each(l->l.onNeoSnapshot(snapshot));
                        saveNeoActivity(snapshot,generation,false);
                    }
                    public void onStopped(String reason,String phase,Integer androidStatus,boolean closedCleanly){
                        if(!closedCleanly)transportUncertain=true;
                        journal.append("NEO_LINK terminal reason="+reason+" phase="+phase
                            +" androidStatus="+(androidStatus==null?"unavailable":androidStatus)+" closedCleanly="+closedCleanly);
                        if(!coordinator.current(generation))return;
                        if(neoWeatherAttempt!=null){
                            boolean prewriteLinkLost=closedCleanly&&!neoWeatherAttempt.cancelled&&"weather_unit_read".equals(phase)
                                &&("timeout".equals(reason)||"disconnected".equals(reason));
                            finishNeoWeather(neoWeatherAttempt,false,prewriteLinkLost);
                        }
                        boolean timePending=neoTimeInFlight;neoTimeInFlight=false;neoTimeConfirmation=null;
                        if(timePending){latestPhoneTimeResult=false;latestPhoneTimeDetail="SESSION_STOPPED: NEO_TIME_TX";}
                        neoNotificationInFlight=false;neoNotificationReadyAt=0;NotificationForwardingService.clearPending();
                        boolean activityPending=neoActivityReadPending;neoActivityReadPending=false;
                        if(activityPending)latestActivityResult=false;
                        neoSession=null;latestNeo=null;latestReady=false;
                        finishNeoHealth(neoHealthRequestedAt,-1);
                        selectedCandidate=null;scanDevices.clear();
                        latestConnection=ConnectionSnapshot.neo(false,false,"Watch Neo отключены: "+reason);
                        each(l->{
                            if(timePending)l.onPhoneTimeSyncFinished(false,latestPhoneTimeDetail);
                            if(activityPending)l.onActivityFinished(false,null);
                            l.onWatchCandidates(generation,java.util.Collections.emptyList());
                            l.onProbeReady(false);
                            l.onNeoSnapshot(null);
                            l.onConnectionSnapshot(latestConnection);
                        });
                        publishState("Watch Neo отключены: "+reason);updateWeatherUsage();
                    }
                });
            scanGrant=0;
            coordinator.selected(generation,WatchDiscovery.Family.NEO,neoSession::close);
            if(transportUncertain){neoSession.close();return;}
            neoSession.connect(scanDevices.get(candidate.address),candidate.name,candidate.rssi);
        }catch(RuntimeException e){
            if(neoSession!=null){
                app.chasovoy.neodiag.NeoSession closing=neoSession;
                try{closing.close();}catch(RuntimeException closeFailure){transportUncertain=true;}
                if(!closing.transportClosedCleanly())transportUncertain=true;
            }
            neoSession=null;releaseScanGrant();
            latestConnection=ConnectionSnapshot.neo(false,false,"Не удалось подключить Watch Neo");
            each(l->l.onConnectionSnapshot(latestConnection));publishState(latestConnection.connectionMessage());updateWeatherUsage();
        }
    }
    @android.annotation.SuppressLint("MissingPermission")
    private void startNeoDial(String id,String palette,int revision,String expectedSha) {
        if(serviceStopping||transportUncertain||neoAttempt!=null||scanPreparing||sharedScanning||neoActivityReadPending||neoHealthRequestedAt!=0||neoTimeInFlight||neoWeatherAttempt!=null||neoNotificationInFlight
                ||(neoSession!=null&&!latestConnection.isReady())) {
            publishState("Установка недоступна: дождитесь завершения текущей операции");return;
        }
        WatchDiscovery.Candidate candidate=selectedCandidate;
        android.bluetooth.BluetoothDevice device=candidate==null?null:scanDevices.get(candidate.address);
        if(candidate==null||candidate.family!=WatchDiscovery.Family.NEO||!coordinator.current(scanGeneration)
                ||!coordinator.family().equals(WatchDiscovery.Family.NEO)||device==null
                ||!candidate.address.equals(device.getAddress())||!"TECNO Watch Neo".equals(candidate.name)) {
            publishState("Сначала найдите и выберите TECNO Watch Neo");return;
        }
        final app.chasovoy.neodiag.NeoOrdinaryDialPackage selected;
        final byte[] bytes;
        final app.chasovoy.neodiag.NeoOrdinaryDialJournal evidence;
        try {
            if(revision>0){
                NeoProjectArtifactStore.Artifact artifact=new NeoProjectArtifactStore(this).loadForInstall(id,revision,expectedSha);
                selected=artifact.face;
                bytes=artifact.bytes;
            }else{
                selected=new NeoDialRepository(this).resolve(id,palette);
                bytes=selected.load(this);
            }
            evidence=new app.chasovoy.neodiag.NeoOrdinaryDialJournal(this,selected);
        } catch(Exception e) {publishState("Пакет Neo не прошёл проверку: "+e.getMessage());return;}
        // begin invalidates old callbacks BEFORE synchronous NeoSession.close can publish stopped.
        app.chasovoy.neodiag.NeoSession previousNeoSession=neoSession;
        boolean restoreConnection=previousNeoSession!=null&&latestConnection.isReady()&&latestNeo!=null
                &&candidate.address.equals(latestNeo.deviceAddress);
        long generation=coordinator.begin();scanGeneration=generation;neoSession=null;
        neoActivityReadPending=false;
        neoNotificationInFlight=false;neoNotificationReadyAt=0;NotificationForwardingService.clearPending();
        NeoInstallAttempt attempt=new NeoInstallAttempt(generation,device,candidate.address,restoreConnection,selected,evidence);
        neoAttempt=attempt;latestNeoAttemptId=attempt.id;latestNeoResult=null;latestNeoReason="";
        latestNeoCurrent=null;latestNeo=null;latestReady=false;
        latestConnection=ConnectionSnapshot.neoConnecting("Установка циферблата Neo…");
        each(l->{l.onNeoDialCurrent(null);l.onNeoSnapshot(null);l.onProbeReady(false);l.onNeoDialAttempt(attempt.id);l.onConnectionSnapshot(latestConnection);});
        publishNeoProgress(attempt,"PREPARE",0,bytes.length,false,"");
        if(previousNeoSession!=null&&!previousNeoSession.transportClosedCleanly())transportUncertain=true;
        if(transportUncertain){releaseScanGrant();finishNeoDial(attempt,false,"prior_neo_transport_close_unconfirmed");return;}
        if(!stopSharedScan()){releaseScanGrant();finishNeoDial(attempt,false,"scan_close_error");return;}
        releaseScanGrant();
        long lease=app.chasovoy.neodiag.BleTransportLease.acquireStandaloneNeo();
        if(lease==0){finishNeoDial(attempt,false,"transport_lease_busy");return;}
        try {
            attempt.installer=new app.chasovoy.neodiag.NeoOrdinaryDialSession(this,lease,selected,bytes,evidence,
                new app.chasovoy.neodiag.NeoOrdinaryDialSession.Listener(){
                    public void status(String text){if(currentNeoAttempt(attempt))publishState(text);}
                    public void consent(String text,java.util.function.Consumer<Boolean> answer){
                        boolean valid=currentNeoAttempt(attempt)&&selectedCandidate==candidate
                            &&attempt.device==scanDevices.get(attempt.address)&&candidate.address.equals(attempt.address);
                        if(valid) {
                            try {org.json.JSONObject intent=new org.json.JSONObject();intent.put("attempt_id",attempt.id);intent.put("source","main_catalog_install_click");evidence.event("ordinary_install_intent",intent);}
                            catch(java.io.IOException|org.json.JSONException|RuntimeException e){answer.accept(false);return;}
                        }
                        answer.accept(valid);
                    }
                    public boolean beforeMutation(){
                        if(!currentNeoAttempt(attempt)||selectedCandidate!=candidate
                                ||attempt.device!=scanDevices.get(attempt.address)||!candidate.address.equals(attempt.address))return false;
                        boolean cleared=new AppPreferences(WatchSessionService.this).clearNeoReceipt(attempt.address);
                        latestNeoCurrent=null;each(l->l.onNeoDialCurrent(null));
                        if(!cleared)journal.append("Neo: не удалось сохранить сброс сведений перед установкой");
                        return cleared;
                    }
                    public void progress(String phase,int covered,int total,boolean mutation){
                        if(!currentNeoAttempt(attempt))return;
                        // finished() carries the final reason after cleanup, including any close error.
                        if("COMPLETE".equals(phase)||"FAILED".equals(phase)){
                            attempt.covered=covered;attempt.mutationStarted=mutation;return;
                        }
                        String mapped=switch(phase){case "TRANSFER"->"UPLOAD";case "INSTALL_PACING","INSTALL"->"INSTALL";
                            case "POSTREAD","SELECT_BIN","SELECT_POSTREAD"->"APPLY";
                            default->"CHECK";};
                        publishNeoProgress(attempt,mapped,covered,total,mutation,"");
                    }
                    public void finished(boolean success,String reason){
                        if(reason!=null&&(reason.contains("gatt_disconnect_error")||reason.contains("gatt_close_error")
                                ||reason.contains("scan_close_error")||reason.contains("receiver_close_error")))transportUncertain=true;
                        if(currentNeoAttempt(attempt))finishNeoDial(attempt,success,reason);
                    }
                });
            coordinator.selected(generation,WatchDiscovery.Family.NEO,()->attempt.installer.cancel("backend_replaced"));
            attempt.installer.startSelected(device,candidate.address,candidate.name);
        } catch(RuntimeException e) {
            if(attempt.installer!=null)attempt.installer.cancel("start_failed_"+e.getMessage());
            else {app.chasovoy.neodiag.BleTransportLease.release(lease);finishNeoDial(attempt,false,"start_failed_"+e.getMessage());}
        }
    }
    private boolean currentNeoAttempt(NeoInstallAttempt attempt){return neoAttempt==attempt&&coordinator.current(attempt.generation);}
    private void publishNeoProgress(NeoInstallAttempt attempt,String phase,int covered,int total,boolean mutation,String error) {
        if(!currentNeoAttempt(attempt))return;
        attempt.covered=covered;attempt.mutationStarted=mutation;
        String activePhase="FAILED".equals(phase)||"CANCELLED".equals(phase)?attempt.lastPhase:phase;
        DialInstallProgress progress=new DialInstallProgress(phase,covered,total,attempt.startedAt,"NEO:"+error,mutation,activePhase,true);
        latestDialProgress=progress;
        long now=android.os.SystemClock.elapsedRealtime();
        boolean publish=progress.terminal()||!phase.equals(attempt.lastPhase)||now-attempt.lastPublished>=100;
        attempt.lastPhase=phase;
        if(publish){attempt.lastPublished=now;each(l->l.onDialInstallProgress(progress));}
    }
    private void finishNeoDial(NeoInstallAttempt attempt,boolean success,String reason) {
        if(!currentNeoAttempt(attempt))return;
        // The shared session has already closed GATT, fsynced terminal state and released its lease.
        if(attempt.installer==null)try{attempt.journal.finish(false,reason);}catch(java.io.IOException|RuntimeException e){reason+=";journal_terminal_error";}
        boolean completedTransferTimeout="response_timeout_INSTALL".equals(reason)&&"INSTALL".equals(attempt.lastPhase)
                &&attempt.mutationStarted&&attempt.covered==attempt.selected.sizeBytes;
        boolean restore=attempt.restoreConnection&&!attempt.cancelled&&!transportUncertain&&attempt.installer!=null
                &&(success||completedTransferTimeout);
        publishNeoProgress(attempt,success?"COMPLETE":attempt.cancelled?"CANCELLED":"FAILED",attempt.covered,attempt.selected.sizeBytes,attempt.mutationStarted,reason);
        neoAttempt=null;latestNeoResult=success;latestNeoReason=reason;
        boolean receiptSaved=success&&new AppPreferences(this).saveNeoReceipt(attempt.address,attempt.selected);
        if(success&&!receiptSaved)
            journal.append("Neo: не удалось сохранить сведения об установленном циферблате");
        latestNeoCurrent=receiptSaved?attempt.selected:null;
        latestConnection=restore?ConnectionSnapshot.neoConnecting("Восстанавливаю подключение к Watch Neo…")
                :ConnectionSnapshot.neo(false,false,success?"Циферблат Neo установлен; соединение закрыто":"Установка Neo остановлена; соединение закрыто");
        final String detail=reason;
        each(l->{l.onNeoDialCurrent(latestNeoCurrent);l.onNeoDialFinished(attempt.id,success,detail);l.onConnectionSnapshot(latestConnection);});
        publishState(latestConnection.connectionMessage());
        // Deliver the terminal snapshot before advancing the ordinary session's generation.
        if(restore)ui.post(()->restoreNeoConnection(attempt));
        else updateWeatherUsage();
    }
    private void restoreNeoConnection(NeoInstallAttempt attempt){
        if(serviceStopping||!coordinator.current(attempt.generation)||neoAttempt!=null||neoSession!=null
                ||!attempt.id.equals(latestNeoAttemptId))return;
        AppPreferences prefs=new AppPreferences(this);
        if(transportUncertain||scanPreparing||sharedScanning||scanGrant!=0||coordinator.family()!=WatchDiscovery.Family.NEO
                ||selectedCandidate==null||selectedCandidate.family!=WatchDiscovery.Family.NEO
                ||!attempt.address.equals(selectedCandidate.address)||scanDevices.get(attempt.address)!=attempt.device
                ||prefs.activeFamily()!=WatchDiscovery.Family.NEO||!attempt.address.equals(prefs.savedDevice())){
            latestConnection=ConnectionSnapshot.neo(false,false,"Обычное подключение Watch Neo не восстановлено");
            each(l->l.onConnectionSnapshot(latestConnection));publishState(latestConnection.connectionMessage());updateWeatherUsage();return;
        }
        connectSelectedWatch(true);
    }
    private void cancelNeoDialAttempt(String reason){
        NeoInstallAttempt attempt=neoAttempt;if(attempt==null)return;attempt.cancelled=true;
        if(attempt.installer!=null)attempt.installer.cancel(reason);else finishNeoDial(attempt,false,reason);
    }

    private void disconnectSelectedWatch(){
        cancelNeoDialAttempt("cancelled_by_disconnect");
        boolean gt=coordinator.gtAllowed();scanPreparing=true;
        scanGeneration=coordinator.begin();stopSharedScan();releaseScanGrant();
        neoSession=null;selectedCandidate=null;latestCandidates=java.util.Collections.emptyList();scanDevices.clear();
        if(gt)session.disconnect();
        scanPreparing=false;clearBackendResults();
        latestConnection=gt?ConnectionSnapshot.notReady("Часы отключены"):ConnectionSnapshot.neo(false,false,"Watch Neo отключены");
        long generation=scanGeneration;
        each(l->{
            if(!gt)l.onWatchCandidates(generation,java.util.Collections.emptyList());
            l.onConnectionSnapshot(latestConnection);
        });
        publishState("Отключено");updateWeatherUsage();
    }

    private void createChannel(){if(Build.VERSION.SDK_INT>=26)((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(new NotificationChannel(CHANNEL,"Часовой — часы",NotificationManager.IMPORTANCE_LOW));}
    private Notification notification(String text){Intent i=new Intent(this,WatchSessionService.class).setAction(ACTION_DISCONNECT);PendingIntent p=PendingIntent.getService(this,1,i,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);return new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setContentTitle("Часовой").setContentText(text).addAction(new Notification.Action.Builder(null,"Disconnect",p).build()).build();}
    /** Reject old backend callbacks before they can mutate the facade or its replay cache. */
    private void onGtEvent(long generation,Runnable event){onGtEvent(generation,event,()->{});}
    private void onGtEvent(long generation,Runnable event,Runnable refused){
        ui.post(()->{if(serviceStopping||generation!=scanGeneration||!gtActive()){refused.run();return;}event.run();});
    }
    private void each(java.util.function.Consumer<BleWatchSession.Listener> e){long generation=scanGeneration;ui.post(()->{if(serviceStopping||generation!=scanGeneration)return;for(BleWatchSession.Listener l:listeners)e.accept(l);});}
    @Override public void onPhoneTimeSyncFinished(boolean success,String detail){
        onGtEvent(scanGeneration,()->{latestPhoneTimeResult=success;latestPhoneTimeDetail=detail;each(l->l.onPhoneTimeSyncFinished(success,detail));});
    }
    @Override public void onState(String s){onGtEvent(scanGeneration,()->{publishState(s);});}
    private void publishState(String s){latestState=s;journal.append(s);long now=android.os.SystemClock.elapsedRealtime();boolean terminal=s.contains("Отключ")||s.contains("Ошибка")||s.contains("готов");if((terminal||!s.equals(lastNotification))&&(terminal||now-lastNotificationAt>=1000)){lastNotification=s;lastNotificationAt=now;if(Build.VERSION.SDK_INT<33||checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).notify(7,notification(s));}each(l->l.onState(s));}
    @Override public void onLog(String s){journal.append(s);each(l->l.onLog(s));}
    @Override public void onWatchFound(String name,String address){
        onGtEvent(scanGeneration,()->{
            boolean changed=!java.util.Objects.equals(latestAddress,address);
            latestName=name;latestAddress=address;
            AppPreferences preferences=new AppPreferences(this);preferences.savedDevice(address);preferences.savedDeviceName(name==null?"GT01":name);
            if(changed){latestActivity=null;latestActivityResult=null;latestSleepHistory=null;latestHeartRate=null;latestSpo2=null;latestSports=null;latestAlarms=null;}
            each(l->l.onWatchFound(name,address));
        });
    }
    @Override public void onProbeReady(boolean ready){
        long generation=scanGeneration;
        onGtEvent(generation,()->{
            latestReady=ready;each(l->l.onProbeReady(ready));
            if(ready)onGtEvent(generation,()->{if(weatherDelivery!=null)weatherDelivery.ready();});
        });
    }
    @Override public void onBackupReady(File f){onGtEvent(scanGeneration,()->{latestBackup=f;each(l->l.onBackupReady(f));});}
    @Override public void onAlbumFinished(boolean ok){onGtEvent(scanGeneration,()->{latestAlbumResult=ok;each(l->l.onAlbumFinished(ok));});}
    @Override public void onStageFinished(boolean ok,String n,String a){onGtEvent(scanGeneration,()->{latestStageResult=ok;latestStageName=n;latestPriorAlias=a;each(l->l.onStageFinished(ok,n,a));});}
    @Override public void onActivityFinished(boolean ok,ActivitySnapshot a){long eventGeneration=scanGeneration;onGtEvent(eventGeneration,()->{
        final String device=latestAddress;
        final ZoneId phoneZone=ZoneId.systemDefault();
        final long receivedElapsed=android.os.SystemClock.elapsedRealtime();
        synchronized(historyLifecycle){
            if(historyStopping)return;
            historyExecutor.execute(()->{
                if(ok&&a!=null){
                    try{
                        if(device==null||device.isBlank())throw new IllegalStateException("device identity unavailable");
                        activityHistory.record(device,a,phoneZone);
                        ExpansionStore local=ExpansionStore.get(this);local.submit(()->{new WorkoutRecorder(this,local).observeActivity(device,a,receivedElapsed,phoneZone.getId());return true;},(recorded,error)->{if(!error.isEmpty())onLog("WORKOUT_OBSERVATION activity save failed: "+error);});
                        onLog("ACTIVITY_HISTORY save success source=current_snapshot");
                    }catch(RuntimeException e){
                        onLog("ACTIVITY_HISTORY save failed: "+e.getClass().getSimpleName()+": "+e.getMessage());
                        onState("Историю активности не удалось сохранить");
                    }
                }
                onGtEvent(eventGeneration,()->{
                    if(!java.util.Objects.equals(device,latestAddress))return;
                    latestActivityResult=ok;
                    if(ok&&a!=null)latestActivity=a;
                    for(BleWatchSession.Listener l:listeners)l.onActivityFinished(ok,latestActivity);
                });
            });
        }
    });}
    @Override public void onSleepHistoryFinished(TsdbReadProtocol.Result result){onGtEvent(scanGeneration,()->{freshHealthRequest=null;if(result.evidenceFile!=null||result.detail.startsWith("LOCAL_GATE:")){latestSleepHistory=result;each(l->l.onSleepHistoryFinished(result));}else saveHealthEvidence(result,false);});}
    @Override public void onSleepHistoryPage(TsdbReadProtocol.Result result,java.util.function.Consumer<TsdbReadProtocol.Result> acknowledged){
        onGtEvent(scanGeneration,()->saveHealthEvidence(result,false,acknowledged),()->acknowledged.accept(null));
    }
    @Override public void onSpo2Finished(TsdbReadProtocol.Result result){long eventGeneration=scanGeneration;onGtEvent(eventGeneration,()->{if(result.detail.startsWith("LOCAL_GATE:")){freshHealthRequest=null;latestSpo2=result;each(l->l.onSpo2Finished(result));}else saveHealthEvidence(result,false,saved->{TsdbReadProtocol.Result delivered=saved==null?result.saveFailed("Local SpO2 evidence import failed"):saved;if(eventGeneration!=scanGeneration||!gtActive()||!java.util.Objects.equals(delivered.deviceAddress,latestAddress))return;latestSpo2=delivered;for(BleWatchSession.Listener listener:listeners)listener.onSpo2Finished(delivered);});});}
    @Override public void onLatestHeartRateFinished(TsdbReadProtocol.Result result){onGtEvent(scanGeneration,()->{if(result.detail.startsWith("LOCAL_GATE:")){freshHealthRequest=null;latestHeartRate=result;each(l->l.onLatestHeartRateFinished(result));}else saveHealthEvidence(result,true);});}
    @Override public void onSportsPageFinished(TsdbReadProtocol.Result result){onGtEvent(scanGeneration,()->{saveHealthEvidence(result,false);});}
    @Override public void onAlarmFinished(AlarmProtocol.Result result){long eventGeneration=scanGeneration;onGtEvent(eventGeneration,()->{
        synchronized(historyLifecycle){
            if(historyStopping)return;
            historyExecutor.execute(()->{
                AlarmProtocol.Result delivered=result;
                try{delivered=result.saved(AlarmProtocol.saveEvidence(this,result));}
                catch(Exception e){delivered=result.saveFailed();OperationJournal.get(this).stage(result.operationId,"alarm_evidence","save","FAILED","FAILED","LOCAL_EVIDENCE",0,0,0);}
                final AlarmProtocol.Result evidenceResult=delivered;
                // This survives Activity recreation and follows the pending save on the storage executor.
                ExpansionStore local=ExpansionStore.get(this);
                local.submit(()->{local.finishAlarmTransfer(evidenceResult);return evidenceResult;},(applied,error)->{
                    AlarmProtocol.Result saved=error.isEmpty()?applied:evidenceResult.saveFailed();
                    if(!error.isEmpty())OperationJournal.get(this).stage(result.operationId,"alarm_binding","save","FAILED","FAILED","LOCAL_BINDING",0,0,0);
                    if(("COMPLETE".equals(saved.state)||"VERIFIED".equals(saved.state))&&saved.snapshot!=null)new AppPreferences(this).lastSourceAt("alarms",saved.receivedAt);
                    if(eventGeneration!=scanGeneration||!gtActive()||!java.util.Objects.equals(saved.device,latestAddress))return;latestAlarms=saved;
                    for(BleWatchSession.Listener listener:listeners)listener.onAlarmFinished(saved);
                });
            });
        }
    });}
    private void saveHealthEvidence(TsdbReadProtocol.Result result,boolean heart){saveHealthEvidence(result,heart,null);}
    private void saveHealthEvidence(TsdbReadProtocol.Result result,boolean heart,java.util.function.Consumer<TsdbReadProtocol.Result> acknowledged){
        if(!gtActive()){if(acknowledged!=null)acknowledged.accept(null);return;}
        final long evidenceGeneration=scanGeneration;
        final long receivedElapsed=android.os.SystemClock.elapsedRealtime();
        final HealthEvidenceImporter.FreshRequest fresh=freshHealthRequest;
        if(!"SLEEP_PAGE".equals(result.profile))freshHealthRequest=null;
        synchronized(historyLifecycle){
            if(historyStopping){if(acknowledged!=null)ui.post(()->acknowledged.accept(null));return;}
            historyExecutor.execute(()->{
                TsdbReadProtocol.Result delivered=result;
                try{
                    if(result.receivedAt<=ExpansionStore.get(this).healthDeletionCutoff())throw new IllegalStateException("DELETED_HEALTH_RECEIPT");
                    byte[] raw=result.rawResponse(),request=result.requestBytes(),receivedMcf=result.receivedMcfBytes();
                    JSONObject evidence=new JSONObject().put("deviceAddress",result.deviceAddress).put("profile",result.profile).put("path",result.path)
                            .put("from",result.fromUnix).put("to",result.toUnix).put("index",result.index).put("count",result.requestedCount)
                            .put("_eventId",result.eventId).put("_module","tsdb_query").put("receivedAt",result.receivedAt)
                            .put("zoneIdAtReceipt",ZoneId.systemDefault().getId())
                            .put("state",result.state).put("detail",result.detail).put("rawResponseBase64",Base64.encodeToString(raw,Base64.NO_WRAP))
                            .put("rawResponseSha256",historySha(raw)).put("requestUbjsonBase64",Base64.encodeToString(request,Base64.NO_WRAP))
                            .put("requestSha256",historySha(request)).put("receivedMcfBase64",Base64.encodeToString(receivedMcf,Base64.NO_WRAP))
                            .put("receivedMcfSha256",historySha(receivedMcf));
                    File destination=new File(getFilesDir(),("SPO2_PAGE".equals(result.profile)?"spo2-page-":"SPORTS_PAGE".equals(result.profile)?"sports-page-":heart?"heart-last-":"sleep-history-")+result.eventId+".json");
                    byte[] serialized=evidence.toString().getBytes(StandardCharsets.UTF_8);
                    if(serialized.length>128*1024)throw new IllegalStateException("Health evidence size limit");
                    AtomicFile atomic=new AtomicFile(destination);FileOutputStream stream=null;
                    try{stream=atomic.startWrite();stream.write(serialized);atomic.finishWrite(stream);}
                    catch(Exception e){if(stream!=null)atomic.failWrite(stream);throw e;}
                    // AtomicFile may log a sync/rename failure without throwing. Verify the final file.
                    try(java.io.FileInputStream in=atomic.openRead();java.io.ByteArrayOutputStream verified=new java.io.ByteArrayOutputStream()){
                        byte[] chunk=new byte[4096];for(int n;(n=in.read(chunk))!=-1;){if(verified.size()+n>serialized.length)throw new IllegalStateException("Health evidence readback size");verified.write(chunk,0,n);}
                        if(!java.util.Arrays.equals(serialized,verified.toByteArray()))throw new IllegalStateException("Health evidence readback mismatch");
                    }
                    delivered=result.saved(destination);
                    final TsdbReadProtocol.Result persisted=delivered;
                    ExpansionStore local=ExpansionStore.get(this);local.submit(()->{
                        boolean imported=new HealthEvidenceImporter(this,local).importFile(destination,fresh);
                        if(heart&&imported&&!"FAILED".equals(result.state)){
                            try{WorkoutRecorder recorder=new WorkoutRecorder(this,local);for(ExpansionModels.HealthRecord record:local.healthForEvidence(result.deviceAddress,"heart",result.eventId))recorder.observeHeart(record,receivedElapsed);}
                            catch(RuntimeException e){OperationJournal.get(this).stage(result.eventId,"workout_observation","heart","FAILED","FAILED","LOCAL_OBSERVATION",0,0,0);}
                        }
                        return imported||local.imported(HealthEvidenceImporter.sha(serialized));
                    },(imported,error)->{
                        if(evidenceGeneration!=scanGeneration||!gtActive()){if(acknowledged!=null)acknowledged.accept(null);return;}
                        boolean ok=error.isEmpty()&&Boolean.TRUE.equals(imported);
                        TsdbReadProtocol.Result saved=ok?persisted:result.saveFailed("Local evidence import failed; no retry");
                        if(ok&&!"FAILED".equals(result.state)){
                            new AppPreferences(this).lastSourceAt("SPO2_PAGE".equals(result.profile)?"spo2":"SPORTS_PAGE".equals(result.profile)?"sports":heart?"heart":"sleep",result.receivedAt);
                        }
                        if(acknowledged!=null){
                            acknowledged.accept(ok?persisted:null);
                        }else{
                            deliverHealth(saved,heart);
                        }
                        if(!error.isEmpty())OperationJournal.get(this).stage(result.eventId,"health_import","service_import","FAILED","FAILED",error,0,0,0);
                    });
                    onLog("HEALTH_EVIDENCE saved profile="+result.profile+" records="+result.records.size()+" rawBytes="+raw.length);
                }catch(Exception e){
                    onLog(result.profile+" evidence save failed: "+e.getClass().getSimpleName()+": "+e.getMessage());
                    onState("SPO2_PAGE".equals(result.profile)?"Не удалось сохранить измерения SpO₂":heart?"Не удалось сохранить исходный ответ пульса":"Не удалось сохранить исходный ответ истории сна");
                    delivered=result.saveFailed("Local evidence save failed; no retry");if(acknowledged!=null)ui.post(()->acknowledged.accept(null));
                }
                if("FAILED".equals(delivered.state)&&delivered.evidenceFile==null&&acknowledged==null){final TsdbReadProtocol.Result failed=delivered;onGtEvent(evidenceGeneration,()->deliverHealth(failed,heart));}
            });
        }
    }
    private void deliverHealth(TsdbReadProtocol.Result saved,boolean heart){
        if(!gtActive())return;
        if(!java.util.Objects.equals(saved.deviceAddress,latestAddress))return;
        if("SPORTS_PAGE".equals(saved.profile)){latestSports=saved;for(BleWatchSession.Listener l:listeners)l.onSportsPageFinished(saved);}
        else if(heart){latestHeartRate=saved;for(BleWatchSession.Listener l:listeners)l.onLatestHeartRateFinished(saved);}
        else{latestSleepHistory=saved;for(BleWatchSession.Listener l:listeners)l.onSleepHistoryFinished(saved);}
    }
    private static String historySha(byte[] bytes)throws Exception{
        StringBuilder out=new StringBuilder(64);for(byte value:MessageDigest.getInstance("SHA-256").digest(bytes))out.append(String.format(java.util.Locale.US,"%02x",value&255));return out.toString();
    }
    @Override public void onWeatherReadFinished(boolean ok,WeatherReadProtocol.Result result){onGtEvent(scanGeneration,()->{latestWeatherResult=ok;latestWeather=result;each(l->l.onWeatherReadFinished(ok,result));});}
    @Override public void onWeatherSendFinished(boolean ok,String detail){onGtEvent(scanGeneration,()->{
        if(ok)getSharedPreferences("gt_dial_preferences",MODE_PRIVATE).edit().putLong("weather.watch-verified-at",System.currentTimeMillis()).putString("weather.watch-verified-device",latestAddress==null?"":latestAddress).apply();
        if(!ok&&(detail==null||!detail.startsWith("SAFE_PREWRITE:"))&&weatherDelivery!=null)weatherDelivery.failed();latestWeatherSendResult=ok;latestWeatherSendDetail=detail;each(l->l.onWeatherSendFinished(ok,detail));
    });}
    @Override public void onDialInstallProgress(DialInstallProgress progress){onGtEvent(scanGeneration,()->{latestDialProgress=progress;if(!progress.terminal())latestDynamicResult=null;each(l->l.onDialInstallProgress(progress));});}
    @Override public void onDynamicDialFinished(boolean ok){onGtEvent(scanGeneration,()->{latestDynamicResult=ok;each(l->l.onDynamicDialFinished(ok));});}
    @Override public void onLocalDialPrepared(DynamicDialAuthorization.PreparedLocal prepared){onGtEvent(scanGeneration,()->{latestDynamicResult=null;each(l->l.onLocalDialPrepared(prepared));});}
    @Override public void onDynamicDialRecoveryFinished(boolean ok){onGtEvent(scanGeneration,()->{latestRecoveryResult=ok;each(l->l.onDynamicDialRecoveryFinished(ok));});}
    @Override public void onStagingAcquisitionReady(File binary,File metadata){onGtEvent(scanGeneration,()->{latestStagingBinary=binary;latestStagingMetadata=metadata;each(l->l.onStagingAcquisitionReady(binary,metadata));});}
    @Override public void onStagingAcquisitionFinished(boolean ok){onGtEvent(scanGeneration,()->{latestAcquisitionResult=ok;each(l->l.onStagingAcquisitionFinished(ok));});}
    @Override public void onFragmentRecoveryFinished(boolean ok){onGtEvent(scanGeneration,()->{latestFragmentResult=ok;each(l->l.onFragmentRecoveryFinished(ok));});}
    @Override public void onCurrentDialSnapshot(CurrentDialSnapshot snapshot){onGtEvent(scanGeneration,()->{latestCurrentDial=snapshot;each(l->l.onCurrentDialSnapshot(snapshot));});}
    @Override public void onConnectionSnapshot(ConnectionSnapshot snapshot){onGtEvent(scanGeneration,()->{
        // ConnectionSnapshot preserves transport readiness while an exclusive operation is busy.
        boolean lost=latestConnection!=null&&latestConnection.isConnected()&&!snapshot.isConnected();latestConnection=snapshot;
        ui.post(this::updateWeatherUsage);
        if(lost){ExpansionStore local=ExpansionStore.get(this);local.submit(()->{new WorkoutRecorder(this,local).observationGap("BLE_DISCONNECTED");return true;},(saved,error)->{if(!error.isEmpty())onLog("WORKOUT_OBSERVATION gap save failed: "+error);});}each(l->l.onConnectionSnapshot(snapshot));
    });}
    @Override public void onConnectionReset(){onGtEvent(scanGeneration,()->{each(BleWatchSession.Listener::onConnectionReset);});}
}
