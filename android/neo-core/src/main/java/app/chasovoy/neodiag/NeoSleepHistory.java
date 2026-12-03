package app.chasovoy.neodiag;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Official B6/01 YESTERDAY transitions; the final open stage has no inferred tail. */
final class NeoSleepHistory {
    private final ZoneId zone;
    private final LocalDate date;
    private final boolean after20;
    private final String sleepDate;
    private final long requestedAt;
    private byte[] request;
    private byte[] frame;
    private int received;
    private boolean failed;
    private JSONObject decoded;

    NeoSleepHistory(long now,ZoneId phoneZone){
        zone=java.util.Objects.requireNonNull(phoneZone);requestedAt=now;
        ZonedDateTime local=Instant.ofEpochMilli(now).atZone(zone);date=local.toLocalDate();after20=local.getHour()>=20;
        sleepDate=date.minusDays(after20?0:1).toString();
    }

    byte[] request(int flag,long now,ZoneId currentZone){
        checkContext(now,currentZone);
        if(request!=null||decoded!=null||(flag!=0x10&&flag!=0x20))throw invalid("unexpected_sleep_history_request");
        request=new byte[]{(byte)0xfe,(byte)0xea,(byte)flag,7,(byte)0xb6,1,1};return request.clone();
    }

    JSONObject accept(byte[] fragment,long receivedAt,String zoneId){
        checkContext(receivedAt,ZoneId.of(zoneId));
        if(request==null||decoded!=null||fragment==null||fragment.length==0)throw invalid("unexpected_sleep_history_notification");
        if(frame==null){
            if(fragment.length<5||fragment[0]!=(byte)0xfe||fragment[1]!=(byte)0xea||fragment[4]!=(byte)0xb6)
                throw invalid("unexpected_sleep_history_header");
            int flag=fragment[2]&255,length=fragment[3]&255;
            if(flag==0x21)length+=256;
            else if(flag!=0x20&&!(flag==0x10&&length<=127))throw invalid("unsupported_sleep_history_frame_format");
            if(length<7||length>511||(length-7)%2!=0)throw invalid("invalid_sleep_history_length");
            frame=new byte[length];
        }else if(fragment.length>=5&&fragment[0]==(byte)0xfe&&fragment[1]==(byte)0xea
                &&(fragment[2]==0x10||fragment[2]==0x20||fragment[2]==0x21)){
            throw invalid("interleaved_sleep_history_frame");
        }
        if(fragment.length>frame.length-received)throw invalid("sleep_history_length_overrun");
        System.arraycopy(fragment,0,frame,received,fragment.length);received+=fragment.length;
        if((received>5&&frame[5]!=1)||(received>6&&frame[6]!=1))throw invalid("sleep_history_query_mismatch");
        if(received<frame.length)return null;
        try{decoded=decode(receivedAt);return decoded;}
        catch(JSONException e){throw new IllegalStateException(e);}
    }

    JSONObject result(long now,ZoneId currentZone){checkContext(now,currentZone);return decoded;}

    private JSONObject decode(long receivedAt)throws JSONException{
        JSONArray transitions=new JSONArray(),segments=new JSONArray(),records=new JSONArray();
        int previousMinute=-1,previousStage=-1,wraps=0,total=0,asleep=0;
        for(int offset=7;offset<frame.length;offset+=2){
            int raw=(frame[offset]&255)|((frame[offset+1]&255)<<8);
            int stage=raw&15,hour=(raw&1008)>>>4,minute=(raw&64512)>>>10;
            if(stage>3||hour>=24||minute>=60)throw invalid("invalid_sleep_history_transition");
            int clock=hour*60+minute;
            transitions.put(new JSONObject().put("stage",stage).put("minute",clock).put("wire_value",raw));
            if(previousMinute>=0){
                if(clock==previousMinute)throw invalid("duplicate_sleep_clock_transition");
                int duration=clock-previousMinute;
                if(hour<previousMinute/60){if(++wraps>1)throw invalid("multiple_sleep_midnight_wraps");duration+=1440;}
                if(duration<=0||total+duration>1440)throw invalid("invalid_sleep_history_duration");
                total+=duration;if(previousStage>0)asleep+=duration;
                segments.put(new JSONObject().put("stage",previousStage).put("start_minute",previousMinute)
                        .put("end_minute",clock).put("duration_minutes",duration));
            }
            previousMinute=clock;previousStage=stage;
        }
        if(segments.length()>0)records.put(new JSONObject().put("night_date",sleepDate).put("segments",segments)
                .put("asleep_seconds",asleep*60L).put("summary_status",previousStage>0?"partial":"closed"));
        return new JSONObject().put("status","ok").put("local_sleep_date",sleepDate).put("records",records)
                .put("count",records.length()).put("transitions",transitions).put("open_tail_omitted",previousStage>0)
                .put("phone_zone_id",zone.getId()).put("requested_at_ms",requestedAt).put("received_at_ms",receivedAt)
                .put("request_hex",DialReadback.hex(request)).put("frame_bytes",frame.length).put("frame_sha256",hash(frame))
                .put("frame_hex",DialReadback.hex(frame));
    }

    private void checkContext(long now,ZoneId currentZone){
        ZonedDateTime local=Instant.ofEpochMilli(now).atZone(zone);
        if(failed||!zone.equals(currentZone)||!date.equals(local.toLocalDate())||after20!=(local.getHour()>=20))
            throw invalid("sleep_history_context_changed");
    }
    private IllegalArgumentException invalid(String reason){failed=true;return new IllegalArgumentException(reason);}
    private static String hash(byte[] bytes){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes);StringBuilder out=new StringBuilder(64);
            for(byte value:digest){out.append(Character.forDigit((value>>>4)&15,16));out.append(Character.forDigit(value&15,16));}
            return out.toString();
        }catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}
