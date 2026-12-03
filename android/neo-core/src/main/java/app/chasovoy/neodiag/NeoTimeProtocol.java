package app.chasovoy.neodiag;

import java.time.Instant;
import java.time.ZoneId;

/** Official WN01 syncTime(Date) timestamp-only command. */
final class NeoTimeProtocol {
    private NeoTimeProtocol() {}

    static byte[] frame(long phoneTimeMillis,ZoneId zone,int packetLimit){
        if(zone==null||phoneTimeMillis<0)throw new IllegalArgumentException("Invalid phone time");
        long seconds=Math.floorDiv(phoneTimeMillis,1000L);
        int offset=zone.getRules().getOffset(Instant.ofEpochMilli(phoneTimeMillis)).getTotalSeconds();
        long watchSeconds=seconds+offset-28800L;
        if(watchSeconds<0||watchSeconds>0xFFFFFFFFL)throw new IllegalArgumentException("Phone time outside Neo range");
        return new byte[]{(byte)0xFE,(byte)0xEA,(byte)(packetLimit==20?0x10:0x20),0x0A,0x31,
            (byte)(watchSeconds>>>24),(byte)(watchSeconds>>>16),(byte)(watchSeconds>>>8),(byte)watchSeconds,0x08};
    }
}
