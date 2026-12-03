package app.gtdial.lab;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Captures new selected notifications in memory and signals the active watch session. */
public final class NotificationForwardingService extends NotificationListenerService {
    private static final NotificationForwardingPolicy QUEUE=new NotificationForwardingPolicy();
    private static long queueGeneration;

    public static NotificationRequest drainPending(){return QUEUE.poll(System.currentTimeMillis());}
    public static void clearPending(){synchronized(QUEUE){queueGeneration++;QUEUE.clear();}}

    @Override public void onNotificationPosted(StatusBarNotification status){
        if(status==null||status.getNotification()==null)return;
        long capturedGeneration;
        synchronized(QUEUE){capturedGeneration=queueGeneration;}
        Notification notification=status.getNotification();
        android.content.SharedPreferences preferences=getSharedPreferences("gt_dial_preferences",MODE_PRIVATE);
        Map<String,?> settings=preferences.getAll();
        String family="NEO".equals(settings.get("device.active-family"))?"NEO":"GT";
        Object identity=settings.get("NEO".equals(family)?"device.neo.identity":"device.identity");
        String address=identity instanceof String?(String)identity:"";
        boolean enabled=Boolean.TRUE.equals(settings.get("NEO".equals(family)?"notification.neo.forwarding.enabled":"notification.forwarding.enabled"));
        Object packages=settings.get("notification.forwarding.packages");
        Set<String> selected=new HashSet<>();
        if(packages instanceof Set<?>)for(Object item:(Set<?>)packages)if(item instanceof String)selected.add((String)item);
        Bundle extras=notification.extras;
        String title=extras==null?"":String.valueOf(extras.getCharSequence(Notification.EXTRA_TITLE,""));
        String text=extras==null?"":String.valueOf(extras.getCharSequence(Notification.EXTRA_TEXT,""));
        long now=System.currentTimeMillis();
        NotificationRequest request=new NotificationRequest(status.getPackageName(),NotificationForwardingPolicy.bounded(title,80),
            NotificationForwardingPolicy.bounded(text,180),now/1000,family,address);
        boolean ongoing=(notification.flags&Notification.FLAG_ONGOING_EVENT)!=0;
        boolean summary=(notification.flags&Notification.FLAG_GROUP_SUMMARY)!=0;
        if(!NotificationForwardingPolicy.accepts(enabled,selected,getPackageName(),ongoing,summary,request)){
            if(selected.contains(request.packageName)||"com.vkontakte.android".equals(request.packageName)||"com.vk.im".equals(request.packageName)){
                String reason=!enabled?"FORWARDING_DISABLED":!selected.contains(request.packageName)?"APP_NOT_SELECTED"
                    :ongoing?"ONGOING":summary?"GROUP_SUMMARY":"UNUSABLE_CONTENT";
                NotificationDiagnostics.event(this,family,request.packageName,reason);
            }
            return;
        }
        synchronized(QUEUE){
            if(capturedGeneration!=queueGeneration){NotificationDiagnostics.event(this,family,request.packageName,"SESSION_CHANGED");return;}
            if(!QUEUE.offer(request,now)){NotificationDiagnostics.event(this,family,request.packageName,"QUEUE_REJECTED");return;}
        }
        NotificationDiagnostics.event(this,family,request.packageName,"QUEUED");
        preferences.edit().putLong("notification.last-captured-at",now).putString("notification.last-captured-package",request.packageName).apply();
        NotificationSessionBridge.signal();
    }

    @Override public void onListenerConnected(){super.onListenerConnected();NotificationDiagnostics.event(this,"","", "ANDROID_LISTENER_CONNECTED");}
    @Override public void onListenerDisconnected(){clearPending();NotificationDiagnostics.event(this,"","", "ANDROID_LISTENER_DISCONNECTED");super.onListenerDisconnected();}
}
