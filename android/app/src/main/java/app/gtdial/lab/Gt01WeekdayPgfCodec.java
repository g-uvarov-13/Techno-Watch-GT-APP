package app.gtdial.lab;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Map;
import java.util.HashMap;
import java.util.TreeSet;

/** Bounded PGF format6 codec for the confirmed GT01 weekday resources. */
final class Gt01WeekdayPgfCodec {
    private static final byte[] PREFIX={0x50,0x47,0x46,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,1,0,0,0,0x1C,0,0,0};
    static final class Raster {
        final int width,height,stride;final byte[] bgra;
        Raster(int width,int height,int stride,byte[] bgra){this.width=width;this.height=height;this.stride=stride;this.bgra=bgra;}
    }
    private Gt01WeekdayPgfCodec() {}
    static Raster decode(byte[] encoded)throws IOException{
        require(encoded!=null&&encoded.length>=42&&encoded.length<=1024*1024,"PGF weekday size");
        encoded=encoded.clone();
        require(Arrays.equals(PREFIX,Arrays.copyOf(encoded,28)),"Unsupported PGF weekday header");
        int width=u16(encoded,28),height=u16(encoded,30),stride=u16(encoded,32);
        dimensions(width,height);require(stride==stride(width),"PGF weekday stride");
        require(encoded[34]==6&&(encoded[35]==0||encoded[35]==1),"PGF weekday format/compression");
        int colors=u16(encoded,36);require(colors>=1&&colors<=256,"PGF weekday palette size");
        int plane=stride*height,expected=plane+colors*4;
        require(u32(encoded,38)==expected,"PGF weekday decoded size");
        byte[] payload;
        if(encoded[35]==0){require(encoded.length==42+expected,"PGF weekday raw length");payload=Arrays.copyOfRange(encoded,42,encoded.length);}
        else{
            require(encoded.length>=47&&u32(encoded,42)==encoded.length-46,"PGF weekday packed length");
            payload=expandLz4(encoded,46,expected);
        }
        for(int i=0;i<colors;i++)premultiplied(payload,plane+i*4);
        byte[] bgra=new byte[width*height*4];
        for(int y=0;y<height;y++){
            for(int x=0;x<width;x++){
                int index=payload[y*stride+x]&255;require(index<colors,"PGF weekday palette index");
                System.arraycopy(payload,plane+index*4,bgra,(y*width+x)*4,4);
            }
            for(int x=width;x<stride;x++)require(payload[y*stride+x]==0,"PGF weekday row padding");
        }
        return new Raster(width,height,stride,bgra);
    }
    static byte[] encode(byte[] donor,int width,int height,byte[] premultipliedBgra)throws IOException{
        require(donor!=null,"Missing PGF weekday donor");donor=donor.clone();decode(donor);
        dimensions(width,height);
        require(premultipliedBgra!=null&&premultipliedBgra.length==width*height*4,"PGF weekday pixel length");
        byte[] bgra=premultipliedBgra.clone();
        TreeSet<Integer> palette=new TreeSet<>(Integer::compareUnsigned);
        for(int at=0;at<bgra.length;at+=4){premultiplied(bgra,at);palette.add(pixel(bgra,at));require(palette.size()<=256,"PGF weekday exceeds 256 colors");}
        int stride=stride(width),plane=stride*height;
        byte[] payload=new byte[plane+palette.size()*4];Map<Integer,Integer> indices=new HashMap<>();int index=0;
        for(int color:palette){indices.put(color,index);put32(payload,plane+index*4,color);index++;}
        for(int y=0;y<height;y++)for(int x=0;x<width;x++)payload[y*stride+x]=(byte)(int)indices.get(pixel(bgra,(y*width+x)*4));
        int headerSize=donor[35]==0?42:46;byte[] header=Arrays.copyOf(donor,headerSize);
        put16(header,28,width);put16(header,30,height);put16(header,32,stride);
        put16(header,36,palette.size());put32(header,38,payload.length);
        byte[] body=donor[35]==0?payload:literalLz4(payload);
        if(donor[35]==1)put32(header,42,body.length);
        byte[] result=new byte[header.length+body.length];System.arraycopy(header,0,result,0,header.length);System.arraycopy(body,0,result,header.length,body.length);
        require(Arrays.equals(bgra,decode(result).bgra),"PGF weekday roundtrip mismatch");
        return result;
    }
    static byte[] literalLz4(byte[] payload){
        ByteArrayOutputStream result=new ByteArrayOutputStream();result.write(Math.min(payload.length,15)<<4);
        if(payload.length>=15){int remaining=payload.length-15;while(remaining>=255){result.write(255);remaining-=255;}result.write(remaining);}
        result.write(payload,0,payload.length);return result.toByteArray();
    }
    static byte[] expandLz4(byte[] packed,int at,int expected)throws IOException{
        byte[] result=new byte[expected];int written=0;
        while(at<packed.length){
            int token=packed[at++]&255,literals=token>>>4;
            if(literals==15){
                int extension;
                do{require(at<packed.length,"PGF LZ4 literal extension");extension=packed[at++]&255;literals+=extension;require(literals<=expected,"PGF LZ4 literal bound");}while(extension==255);
            }
            require(literals<=expected-written&&literals<=packed.length-at,"PGF LZ4 literal length");
            System.arraycopy(packed,at,result,written,literals);at+=literals;written+=literals;
            if(at==packed.length)break;
            require(at<=packed.length-2,"PGF LZ4 match offset length");int offset=u16(packed,at);at+=2;
            require(offset>0&&offset<=written,"PGF LZ4 match offset");int count=(token&15)+4;
            if((token&15)==15){
                int extension;
                do{require(at<packed.length,"PGF LZ4 match extension");extension=packed[at++]&255;count+=extension;require(count<=expected,"PGF LZ4 match bound");}while(extension==255);
            }
            require(count<=expected-written,"PGF LZ4 match output");
            for(int i=0;i<count;i++){result[written]=result[written-offset];written++;}
        }
        require(at==packed.length&&written==expected,"PGF LZ4 EOF");return result;
    }
    private static void dimensions(int width,int height)throws IOException{require(width>=1&&width<=466&&height>=1&&height<=466,"PGF weekday dimensions");}
    private static int stride(int width){return (width+15)&~15;}
    private static void premultiplied(byte[] bytes,int at)throws IOException{
        int alpha=bytes[at+3]&255;
        require((bytes[at]&255)<=alpha&&(bytes[at+1]&255)<=alpha&&(bytes[at+2]&255)<=alpha,"PGF weekday premultiplied color");
    }
    private static int pixel(byte[] bytes,int at){return (bytes[at]&255)|((bytes[at+1]&255)<<8)|((bytes[at+2]&255)<<16)|(bytes[at+3]<<24);}
    private static int u16(byte[] bytes,int at){return (bytes[at]&255)|((bytes[at+1]&255)<<8);}
    private static long u32(byte[] bytes,int at){return pixel(bytes,at)&0xFFFFFFFFL;}
    private static void put16(byte[] bytes,int at,int value){bytes[at]=(byte)value;bytes[at+1]=(byte)(value>>>8);}
    private static void put32(byte[] bytes,int at,int value){for(int i=0;i<4;i++)bytes[at+i]=(byte)(value>>>(i*8));}
    private static void require(boolean valid,String message)throws IOException{if(!valid)throw new IOException(message);}
}
