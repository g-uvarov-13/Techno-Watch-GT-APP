package app.chasovoy.neodiag;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import java.io.IOException;
import java.util.List;
import org.json.JSONObject;

/** Service-owned ordinary Neo link, using only the physically observed read path. */
public final class NeoSession implements AutoCloseable {
    public static final class WeatherDay {
        public final int code,lowC,highC;
        public WeatherDay(int code,int lowC,int highC){this.code=code;this.lowC=lowC;this.highC=highC;}
    }
    public static final class WeatherRequest {
        public final String city;
        public final int code,currentC;
        public final List<WeatherDay> days;
        public WeatherRequest(String city,int code,int currentC,List<WeatherDay> days){
            this.city=city;this.code=code;this.currentC=currentC;
            this.days=days==null?null:java.util.Collections.unmodifiableList(new java.util.ArrayList<>(days));
            NeoWeatherProtocol.frames(city,code,currentC,0,20,protocolDays());
        }
        List<NeoWeatherProtocol.Day> protocolDays(){
            if(days==null)return null;
            java.util.ArrayList<NeoWeatherProtocol.Day> result=new java.util.ArrayList<>();
            for(WeatherDay day:days){if(day==null)throw new IllegalArgumentException("Missing weather day");result.add(new NeoWeatherProtocol.Day(day.code,day.lowC,day.highC));}
            return result;
        }
    }
    static final class WeatherBatch {
        private enum State { READY,WRITING,PACING,COMPLETE,FAILED }
        private State state=State.READY;
        private final List<byte[]> frames;
        private int index;private long readyAt,deadline;
        WeatherBatch(WeatherRequest request,int unit,int packetLimit){
            List<byte[]> encoded=NeoWeatherProtocol.frames(request.city,request.code,request.currentC,unit,packetLimit,request.protocolDays());
            java.util.ArrayList<byte[]> copy=new java.util.ArrayList<>();for(byte[] frame:encoded)copy.add(frame.clone());frames=java.util.Collections.unmodifiableList(copy);
        }
        byte[] next(long now){
            if(state==State.COMPLETE||state==State.FAILED)return null;
            if(state==State.WRITING){fail();return null;}
            if(state==State.PACING){if(now<readyAt)return null;if(now>=deadline){fail();return null;}}
            if(index==frames.size()){state=State.COMPLETE;return null;}
            state=State.WRITING;return frames.get(index).clone();
        }
        void transmitted(long now){if(state!=State.WRITING){fail();return;}index++;state=State.PACING;readyAt=now+160;deadline=now+5000;}
        long readyAt(){return readyAt;}
        boolean complete(){return state==State.COMPLETE;}
        boolean failed(){return state==State.FAILED;}
        void fail(){if(state!=State.COMPLETE)state=State.FAILED;}
    }
    public enum Mode { SERVICE_PROVEN_READS }
    public interface Listener {
        void onStatus(String message);
        void onReady(Snapshot snapshot);
        default void onActivity(Snapshot snapshot) {}
        void onStopped(String reason, String phase, Integer androidStatus, boolean transportClosedCleanly);
    }
    public static final class Snapshot {
        public final int batteryPercent,steps,currentSlot,calorieRaw,distanceRaw;
        public final long currentId,receivedAt;
        public final String deviceAddress,phoneZoneId;
        private Snapshot(DiagnosticReport report,String address){
            deviceAddress=address;
            JSONObject data=report.data();
            batteryPercent=report.read(DiagnosticReport.Field.BATTERY).optInt("value",-1);
            JSONObject activity=data.optJSONObject("activity_snapshot");
            JSONObject slot=data.optJSONObject("current_dial_slot");
            JSONObject current=data.optJSONObject("current_dial_inventory");
            receivedAt=activity==null?0:activity.optLong("received_at_ms",0);
            phoneZoneId=activity==null?"":activity.optString("phone_zone_id","");
            steps=activity==null?-1:activity.optInt("steps",-1);
            calorieRaw=activity==null?-1:activity.optInt("calories_raw",-1);
            distanceRaw=activity==null?-1:activity.optInt("distance_raw",-1);
            currentSlot=slot==null?-1:slot.optInt("value",-1);
            currentId=current==null?-1:current.optLong("current_id",-1);
        }
    }
    private final NeoGattSession session;
    private final long token;
    private String deviceAddress="";
    private boolean stopped, transportClosedCleanly;
    public NeoSession(Context context,long grant,Mode mode,Listener listener){
        token=BleTransportLease.consumeNeo(grant);
        if(token==0)throw new IllegalStateException("Neo transport grant expired");
        session=new NeoGattSession(context,token,new NeoGattSession.Listener(){
            public void onStatus(int message,Object...args){if(!stopped)listener.onStatus(context.getString(message,args));}
            public void onCandidates(List<NeoGattSession.Candidate> candidates){}
            public void onReady(DiagnosticReport report){if(!stopped)listener.onReady(new Snapshot(report,deviceAddress));}
            public void onActivity(DiagnosticReport report){if(!stopped)listener.onActivity(new Snapshot(report,deviceAddress));}
            public void onFinished(NeoGattSession source,DiagnosticReport report,int message){
                if(stopped)return;
                transportClosedCleanly=!report.data().optBoolean("gatt_close_error")&&!report.data().optBoolean("scan_stop_error");
                stopped=true;BleTransportLease.release(token);
                JSONObject data=report.data();
                listener.onStopped(data.optString("status","stopped"),data.optString("terminal_phase",""),
                    data.isNull("android_status")?null:data.optInt("android_status"),transportClosedCleanly);
            }
        },null,true);
        session.report().setCheckpoint(()->{
            try{session.report().save(context);return true;}catch(IOException|RuntimeException e){return false;}
        });
    }
    @android.annotation.SuppressLint("MissingPermission")
    public void connect(BluetoothDevice device,String advertisedName,int rssi){
        if(stopped)return;
        deviceAddress=device.getAddress();
        session.connectSelected(device,advertisedName,rssi);
    }
    public boolean transportClosedCleanly(){return stopped&&transportClosedCleanly;}
    public boolean refreshActivity(){return !stopped&&session.refreshActivity(deviceAddress);}

    /** One manual AB02 history read; null means terminal failure, false means no operation started. */
    public boolean refreshOxygen(java.util.function.Consumer<JSONObject> completion){return !stopped&&session.refreshOxygen(deviceAddress,completion);}

    /** Four official B6/02 TODAY pages; null means terminal failure, false means busy/unavailable. */
    public boolean refreshHeartHistory(java.util.function.Consumer<JSONObject> completion){return !stopped&&session.refreshHeartHistory(deviceAddress,completion);}

    /** One official B6/01 YESTERDAY read with relative sleep transitions only. */
    public boolean refreshSleepHistory(java.util.function.Consumer<JSONObject> completion){return !stopped&&session.refreshSleepHistory(deviceAddress,completion);}
    /** Returns false while busy; a started read completes with 0/1 after cleanup or -1 on failure. */
    public boolean readWeatherUnit(java.util.function.Consumer<Integer> completion){return !stopped&&session.readWeatherUnit(deviceAddress,completion);}
    public boolean sendWeather(WeatherRequest request,java.util.function.BooleanSupplier stillAuthorized,java.util.function.Consumer<Boolean> completion){
        return !stopped&&session.sendWeather(request,deviceAddress,stillAuthorized,completion);
    }
    public void sendNotification(String title,String text,java.util.function.Consumer<Boolean> completion){
        if(stopped){completion.accept(false);return;}
        session.sendNotification(title,text,deviceAddress,completion);
    }
    public void sendTime(long phoneTimeMillis,java.time.ZoneId zone,java.util.function.Consumer<Boolean> completion){
        if(stopped){completion.accept(false);return;}
        session.sendTime(phoneTimeMillis,zone,deviceAddress,completion);
    }
    @Override public void close(){if(!stopped)session.cancel();}
}
