package app.gtdial.lab;

import android.content.Context;
import android.content.SharedPreferences;

final class NeoWeatherSettings {
    private static final String DEVICE="weather.neo.device";
    private static final String PHASE="weather.neo.phase";
    private static final String LAST_ATTEMPT="weather.neo.last-attempt";
    private static final String FAILED_REVISION="weather.neo.prewrite-failed-revision.";
    private static final String FAILED_FETCHED_AT="weather.neo.failed-fetched-at";
    private static final String LAST_TRANSMISSION="weather.neo.last-transmitted-at";
    private static final String TRANSMISSION_DEVICE="weather.neo.last-transmitted-device";

    private final SharedPreferences preferences;

    NeoWeatherSettings(Context context) {
        preferences=context.getSharedPreferences("gt_dial_preferences",Context.MODE_PRIVATE);
    }

    boolean enabled(String address) {
        return !address.isEmpty() && address.equals(preferences.getString(DEVICE,""));
    }

    boolean enabled(String address, boolean enabled) {
        if (address.isEmpty()) return false;
        if (enabled(address)==enabled) return true;
        return preferences.edit().putString(DEVICE,enabled ? address : "")
            .putString(PHASE,NeoWeatherDeliveryState.Phase.READY.name()).commit();
    }

    NeoWeatherDeliveryState load() {
        NeoWeatherDeliveryState.Phase phase;
        try {
            phase=NeoWeatherDeliveryState.Phase.valueOf(preferences.getString(PHASE,"READY"));
        } catch (IllegalArgumentException invalid) {
            phase=NeoWeatherDeliveryState.Phase.PAUSED;
        }
        return new NeoWeatherDeliveryState(phase,preferences.getString(LAST_ATTEMPT,""));
    }

    boolean save(NeoWeatherDeliveryState state) {
        return preferences.edit().putString(PHASE,state.phase.name())
            .putString(LAST_ATTEMPT,state.lastAttempt).commit();
    }

    boolean freshAfterReadFailure(NeoWeatherDeliveryState state,long fetchedAt,String revision){
        if(preferences.getBoolean(FAILED_REVISION+revision,false))return false;
        return state.phase!=NeoWeatherDeliveryState.Phase.WAITING_FOR_FRESH
            ||fetchedAt>preferences.getLong(FAILED_FETCHED_AT,Long.MAX_VALUE);
    }

    boolean complete(NeoWeatherDeliveryState state, String address, boolean transmitted,long failedPrewriteFetchedAt,String revision) {
        NeoWeatherDeliveryState finished=failedPrewriteFetchedAt>0
            ?new NeoWeatherDeliveryState(NeoWeatherDeliveryState.Phase.WAITING_FOR_FRESH,state.lastAttempt)
            :state.finish(transmitted);
        SharedPreferences.Editor editor=preferences.edit().putString(PHASE,finished.phase.name())
            .putString(LAST_ATTEMPT,finished.lastAttempt);
        if(failedPrewriteFetchedAt>0)editor.putLong(FAILED_FETCHED_AT,failedPrewriteFetchedAt).putBoolean(FAILED_REVISION+revision,true);
        if (transmitted) editor.putLong(LAST_TRANSMISSION,System.currentTimeMillis()).putString(TRANSMISSION_DEVICE,address);
        return editor.commit();
    }

    long lastTransmission(String address) {
        return address.equals(preferences.getString(TRANSMISSION_DEVICE,""))
            ? preferences.getLong(LAST_TRANSMISSION,0) : 0;
    }
}
