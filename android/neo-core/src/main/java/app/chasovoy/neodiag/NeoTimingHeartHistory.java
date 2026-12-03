package app.chasovoy.neodiag;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.Instant;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The official B6/02 TODAY query, four pages; no legacy heart-rate commands. */
final class NeoTimingHeartHistory {
    private final ZoneId zone;
    private final LocalDate date;
    private final long requestedAt;
    private final long midnight;
    private final MessageDigest transcript;
    private final JSONArray records=new JSONArray();
    private final JSONArray samples=new JSONArray();
    private final JSONArray pages=new JSONArray();
    private int page;
    private int count;
    private int received;
    private byte[] frame;
    private byte[] request;
    private boolean pageDecoded;
    private boolean failed;
    private boolean completed;
    private long lastReceivedAt;

    NeoTimingHeartHistory(long now,ZoneId phoneZone){
        zone=java.util.Objects.requireNonNull(phoneZone);requestedAt=now;
        date=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        midnight=date.atStartOfDay(zone).toInstant().toEpochMilli();
        try{transcript=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    byte[] request(int flag,long now,ZoneId currentZone){
        ensureToday(now,currentZone);
        if(page>=4||pageDecoded||request!=null||(flag!=0x10&&flag!=0x20))throw invalid("unexpected_heart_history_request");
        request=new byte[]{(byte)0xfe,(byte)0xea,(byte)flag,8,(byte)0xb6,2,0,(byte)page};
        return request.clone();
    }

    JSONObject accept(byte[] fragment,long receivedAt,String phoneZoneId){
        ensureToday(receivedAt,ZoneId.of(phoneZoneId));
        if(request==null||pageDecoded||fragment==null||fragment.length==0)throw invalid("unexpected_heart_history_notification");
        if(frame==null){
            if(fragment.length<5||fragment[0]!=(byte)0xfe||fragment[1]!=(byte)0xea||fragment[4]!=(byte)0xb6)
                throw invalid("unexpected_heart_history_header");
            int flag=fragment[2]&255,length=fragment[3]&255;
            if(flag==0x21)length+=256;
            else if(flag!=0x20&&!(flag==0x10&&length<=127))throw invalid("unsupported_heart_history_frame_format");
            if(length<8||length>511)throw invalid("invalid_heart_history_length");
            frame=new byte[length];
        }else if(fragment.length>=5&&fragment[0]==(byte)0xfe&&fragment[1]==(byte)0xea
                &&(fragment[2]==0x10||fragment[2]==0x20||fragment[2]==0x21)){
            throw invalid("interleaved_heart_history_frame");
        }
        if(fragment.length>frame.length-received)throw invalid("heart_history_length_overrun");
        System.arraycopy(fragment,0,frame,received,fragment.length);received+=fragment.length;
        if((received>5&&frame[5]!=2)||(received>6&&frame[6]!=0)||(received>7&&(frame[7]&255)!=page))
            throw invalid("heart_history_page_mismatch");
        if(received<frame.length)return null;
        if(count+frame.length-8>288)throw invalid("heart_history_daily_bound");
        try{
            for(int offset=8;offset<frame.length;offset++){
                int value=frame[offset]&255,slot=count++;
                long epoch=midnight+slot*300_000L;
                boolean valid=value>=40&&value<=200&&epoch<=requestedAt;
                JSONObject sample=new JSONObject().put("slot_index",slot).put("wire_value",value)
                        .put("status",valid?"measurement":epoch>requestedAt?"future_slot":"unusable_value");
                samples.put(sample);
                if(valid)records.put(new JSONObject().put("bpm",value).put("epoch_ms",epoch).put("slot_index",slot));
            }
            transcript.update(frame);lastReceivedAt=receivedAt;
            pages.put(new JSONObject().put("page",page).put("request_hex",DialReadback.hex(request))
                    .put("frame_bytes",frame.length).put("frame_sha256",hash(frame)).put("frame_hex",DialReadback.hex(frame)).put("received_at_ms",receivedAt));
            pageDecoded=true;
            return new JSONObject().put("status","ok").put("page",page);
        }catch(JSONException e){throw new IllegalStateException(e);}
    }

    boolean next(long now,ZoneId currentZone){
        ensureToday(now,currentZone);
        if(!pageDecoded)throw invalid("heart_history_page_incomplete");
        page++;frame=null;request=null;received=0;pageDecoded=false;
        return page<4;
    }

    JSONObject result(long now,ZoneId currentZone){
        ensureToday(now,currentZone);
        if(page!=4||completed)throw invalid("heart_history_incomplete");
        completed=true;
        try{
            return new JSONObject().put("status","ok").put("records",records).put("count",records.length())
                    .put("samples",samples).put("sample_count",count).put("pages",pages)
                    .put("phone_zone_id",zone.getId()).put("local_date",date.toString())
                    .put("local_midnight_ms",midnight)
                    .put("requested_at_ms",requestedAt).put("received_at_ms",lastReceivedAt)
                    .put("frame_sha256",hex(transcript.digest()));
        }catch(JSONException e){throw new IllegalStateException(e);}
    }

    void validateContext(long now,ZoneId currentZone){ensureToday(now,currentZone);}
    private void ensureToday(long now,ZoneId currentZone){
        if(failed||!zone.equals(currentZone)||!date.equals(Instant.ofEpochMilli(now).atZone(zone).toLocalDate()))throw invalid("heart_history_context_changed");
    }
    private IllegalArgumentException invalid(String reason){failed=true;return new IllegalArgumentException(reason);}
    private static String hash(byte[] bytes){
        try{return hex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static String hex(byte[] bytes){
        StringBuilder out=new StringBuilder(bytes.length*2);
        for(byte value:bytes){out.append(Character.forDigit((value>>>4)&15,16));out.append(Character.forDigit(value&15,16));}
        return out.toString();
    }
}
