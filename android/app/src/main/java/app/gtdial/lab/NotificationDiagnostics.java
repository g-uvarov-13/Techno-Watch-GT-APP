package app.gtdial.lab;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.core.app.NotificationManagerCompat;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounded metadata-only notification trail, included in user-exported diagnostics. */
final class NotificationDiagnostics {
    private static final int MAX_EVENTS=80;
    private static final long MAX_AGE_MS=7L*24*60*60*1000;
    private NotificationDiagnostics() {}

    private static SharedPreferences store(Context context){
        return context.getSharedPreferences("notification_diagnostics",Context.MODE_PRIVATE);
    }

    static synchronized void event(Context context,String family,String source,String state){
        if(source==null||source.length()>200||!source.matches("[A-Za-z0-9_.]*"))return;
        long now=System.currentTimeMillis();
        try{
            JSONArray events=recent(context,now,MAX_EVENTS-1);
            events.put(new JSONObject().put("atMs",now).put("watchFamily",family)
                .put("package",source).put("state",state));
            store(context).edit().putString("events",events.toString()).apply();
        }catch(JSONException malformed){
            store(context).edit().remove("events").apply();
        }
    }

    static synchronized JSONObject snapshot(Context context)throws JSONException{
        SharedPreferences settings=context.getSharedPreferences("gt_dial_preferences",Context.MODE_PRIVATE);
        return new JSONObject().put("schemaVersion",1)
            .put("watchFamily",settings.getString("device.active-family","GT"))
            .put("listenerAccessGranted",NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.getPackageName()))
            .put("gtForwardingEnabled",settings.getBoolean("notification.forwarding.enabled",false))
            .put("neoForwardingEnabled",settings.getBoolean("notification.neo.forwarding.enabled",false))
            .put("selectedPackages",new JSONArray(new TreeSet<>(new AppPreferences(context).notificationPackages())))
            .put("events",recent(context,System.currentTimeMillis(),MAX_EVENTS));
    }

    private static JSONArray recent(Context context,long now,int limit)throws JSONException{
        JSONArray saved;
        try{saved=new JSONArray(store(context).getString("events","[]"));}
        catch(JSONException malformed){return new JSONArray();}
        JSONArray result=new JSONArray();
        for(int index=Math.max(0,saved.length()-limit);index<saved.length();index++){
            JSONObject event=saved.optJSONObject(index);
            if(event!=null&&event.optLong("atMs")>=now-MAX_AGE_MS)result.put(event);
        }
        return result;
    }
}
