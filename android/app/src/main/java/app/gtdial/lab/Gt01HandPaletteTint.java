package app.gtdial.lab;

import java.io.IOException;
import java.util.Arrays;

/** Retains the PGF index plane, palette count and alpha while tinting hand colors. */
final class Gt01HandPaletteTint {
    private Gt01HandPaletteTint() {}
    static byte[] apply(byte[] original,int tint)throws IOException{
        Gt01DialContainerCodec.require(original!=null,"Missing GT hand image");byte[] source=original.clone();
        Gt01DialContainerCodec.require(tint==0||(tint>>>24)==255,"GT hand tint alpha");
        if(tint==0||tint==0xFFFFFFFF)return source;
        Gt01WeekdayPgfCodec.decode(source);
        int plane=Gt01DialContainerCodec.u16(source,32)*Gt01DialContainerCodec.u16(source,30),colors=Gt01DialContainerCodec.u16(source,36);
        int size=Gt01DialContainerCodec.positive32(source,38);
        byte[] payload=source[35]==0?Arrays.copyOfRange(source,42,source.length):Gt01WeekdayPgfCodec.expandLz4(source,46,size);
        for(int i=0;i<colors;i++){
            int at=plane+i*4;payload[at]=(byte)(((payload[at]&255)*(tint&255)+127)/255);
            payload[at+1]=(byte)(((payload[at+1]&255)*((tint>>>8)&255)+127)/255);
            payload[at+2]=(byte)(((payload[at+2]&255)*((tint>>>16)&255)+127)/255);
        }
        int headerSize=source[35]==0?42:46;byte[] header=Arrays.copyOf(source,headerSize),body=payload;
        if(source[35]==1){body=Gt01WeekdayPgfCodec.literalLz4(payload);Gt01DialContainerCodec.put32(header,42,body.length);}
        byte[] result=new byte[header.length+body.length];System.arraycopy(header,0,result,0,header.length);System.arraycopy(body,0,result,header.length,body.length);
        Gt01WeekdayPgfCodec.decode(result);return result;
    }
}
