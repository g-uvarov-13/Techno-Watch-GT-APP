package app.gtdial.lab;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

final class NeoHealthImport {
    private NeoHealthImport() {}

    static int save(ExpansionStore store, String device, JSONObject response,long requestedAt,String requestedProfile) throws Exception {
        boolean oxygen="SPO2_PAGE".equals(requestedProfile),sleep="SLEEP_PAGE".equals(requestedProfile);
        String profile = oxygen ? "NEO_OXYGEN_HISTORY" : sleep?"NEO_SLEEP_B601":"NEO_HEART_B602";
        String dataset = oxygen ? "spo2" : sleep?"sleep_neo_relative":"heart";
        String valueKey = oxygen ? "percent" : "bpm";
        if (device.isEmpty() || !device.equals(response.getString("device_address"))
                || !"ok".equals(response.getString("status"))
                || !"verified".equals(response.getString("ccc_restore_status"))) {
            throw new IllegalArgumentException("Invalid Neo health response");
        }
        String zone = ZoneId.of(response.getString("phone_zone_id")).getId();
        long receivedAt = response.getLong("received_at_ms");
        String frameHash = response.getString("frame_sha256");
        String request = response.optString("request_hex");
        if (receivedAt < requestedAt || !frameHash.matches("[0-9a-f]{64}")
                || oxygen&&!request.matches("FEEA(?:10|20)06AB02")
                || sleep&&!request.matches("FEEA(?:10|20)07B60101")) {
            throw new IllegalArgumentException("Invalid Neo health receipt");
        }
        JSONArray wire = response.getJSONArray("records");
        String day=oxygen?"":sleep?response.getString("local_sleep_date"):Long.toString(response.getLong("local_midnight_ms"));
        String receipt = hash(profile + "|" + device + "|" + zone + "|" + frameHash + "|" + day + "|" + requestedAt);
        ArrayList<ExpansionModels.HealthRecord> records = new ArrayList<>();
        for (int index = 0; index < wire.length(); index++) {
            JSONObject row = wire.getJSONObject(index);
            if(sleep){
                if(wire.length()!=1||!day.equals(row.getString("night_date")))throw new IllegalArgumentException("Invalid Neo sleep day");
                validateSleepSegments(row);
                long dayIndex=java.time.LocalDate.parse(day).atStartOfDay(ZoneId.of(zone)).toEpochSecond();
                String id=hash(device+"|"+day+"|"+frameHash);
                JSONObject raw=new JSONObject().put("requestHex",request).put("frameSha256",frameHash)
                    .put("transitions",response.getJSONArray("transitions"));
                records.add(new ExpansionModels.HealthRecord(id,device,dataset,receipt,frameHash,dayIndex,receivedAt,zone,
                    "PARTIAL","VALID","OBSERVED",null,raw.toString(),row));
                continue;
            }
            if (!row.has(valueKey)) continue;
            int value = row.getInt(valueKey);
            long epochMillis = row.getLong("epoch_ms");
            if ((oxygen ? value<1||value>100 : value<40||value>200)
                    || epochMillis<=0||epochMillis>receivedAt) {
                throw new IllegalArgumentException("Invalid Neo health measurement");
            }
            if(!oxygen){
                int slot=row.getInt("slot_index");
                if(slot<0||slot>=288||epochMillis!=response.getLong("local_midnight_ms")+slot*300_000L)
                    throw new IllegalArgumentException("Invalid Neo heart sample slot");
            }
            long seconds = epochMillis / 1000;
            String digest = hash(profile + "|" + (oxygen?row.getLong("watch_seconds"):row.getInt("slot_index")) + "|" + value);
            String id = hash(device + "|" + seconds + "|" + digest);
            JSONObject data = new JSONObject().put("unit", oxygen?"%":"bpm").put("method",profile)
                .put("frameSha256", frameHash);
            if(oxygen)data.put("requestHex", request).put("frameBytes", response.getInt("frame_bytes"))
                .put("prefixByte", response.getInt("prefix_byte"));
            records.add(new ExpansionModels.HealthRecord(id, device, dataset, receipt, digest, seconds,
                receivedAt, zone, "PARTIAL", "VALID", "OBSERVED", (double) value, row.toString(), data));
        }
        int observationCount=records.size();
        JSONObject receiptData=new JSONObject().put("profile",profile).put("frameSha256",frameHash);
        if(oxygen||sleep)receiptData.put("requestHex",request).put("frameHex",response.getString("frame_hex"));
        else receiptData.put("pages",response.getJSONArray("pages"));
        records.add(new ExpansionModels.HealthRecord(hash(receipt+"|receipt"),device,"neo_health_receipt",receipt,
            frameHash,receivedAt/1000,receivedAt,zone,"PARTIAL","EVIDENCE","OBSERVED",null,receiptData.toString(),receiptData));
        synchronized (store) {
            if (requestedAt <= store.healthDeletionCutoff()) throw new IllegalStateException("Neo health import superseded");
            if (!store.imported(receipt)) {
                store.importPage(receipt, receipt, device, profile, receivedAt, "PARTIAL", "", "", records);
            }
        }
        return observationCount;
    }

    private static void validateSleepSegments(JSONObject row) throws org.json.JSONException {
        JSONArray segments=row.getJSONArray("segments");
        int total=0,asleep=0,previousEnd=-1;
        for(int index=0;index<segments.length();index++){
            JSONObject segment=segments.getJSONObject(index);
            int stage=segment.getInt("stage"),start=segment.getInt("start_minute"),end=segment.getInt("end_minute");
            int duration=segment.getInt("duration_minutes");
            if(stage<0||stage>3||start<0||start>=1440||end<0||end>=1440||duration<=0
                    ||duration!=Math.floorMod(end-start,1440)||previousEnd>=0&&previousEnd!=start
                    ||(total+=duration)>1440)throw new IllegalArgumentException("Invalid Neo sleep segment");
            previousEnd=end;
            if(stage!=0)asleep+=duration;
        }
        if(total==0||row.getLong("asleep_seconds")!=asleep*60L)
            throw new IllegalArgumentException("Invalid Neo sleep duration");
    }

    private static String hash(String value) throws Exception {
        return HealthEvidenceImporter.sha(value.getBytes(StandardCharsets.UTF_8));
    }
}
