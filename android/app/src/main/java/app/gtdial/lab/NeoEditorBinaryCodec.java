package app.gtdial.lab;

import java.util.List;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Comparator;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Offline relocation of the pinned SpeedPulse donor and exact known field records. */
final class NeoEditorBinaryCodec {
    private static final int DONOR_LENGTH=364716,MAXIMUM=720896;
    static final int ELEMENT_END=0x415,RESOURCE_BODY=0x418;
    private static final String DONOR_SHA="3a5f283ea8189524303cb78da48cef12abd31c6f9006e60495903cca21ec4c5d";
    private static final int[] RECORD_OFFSETS={0x257,0x261,0x26F,0x2AE,0x2BA,0x2DC,0x2E6,0x300,0x311,0x33B,0x39B,0x3B5};
    private static final String[] RECORD_HEX={
        "012340cf040001000100",
        "01000000000028040000d201d201",
        "0104015f00350060b300001b01200084d000001b01200048ed00001b0120004c0a01001b012000402701001b012000ac4401001b0120009c6101001b012000",
        "0118010045017a0078017a00",
        "01020302030225007a0059007800b5007a00e8007800000000000000000000000000",
        "0123a88e030010002300",
        "0106040263016601000000000000000000000000000000000000",
        "0109040277006601000000000000000000",
        "01080502e800660100000000000000000000000000000000000000000000000080c70300080023000000",
        "0112060bad00a50100c803008e00080018c903008e00080078ca03008e000800d4cb03008e00080034cd03008e0008008cce03008e000800f0cf03008e00080050d103008e000800a8d203008e00080004d403008e00080060d503008e000800",
        "010706028e01ed00000000000000000000000000000000000000",
        "0112000b4e00f30030f20300fc001a00a4060400fc001a001c1b0400fc001a00942f0400fc001a000c440400fc001a0084580400fc001a00fc6c0400fc001a0074810400fc001a00ec950400fc001a0064aa0400fc001a00dcbe0400fc001a00"
    };
    enum KnownRecord {
        DAY("010d00002f008d0053008d00"),MONTH("010f000094008d00b8008d00"),NUMERIC_BATTERY("011501028a002801");
        private final byte[] bytes;
        KnownRecord(String hex){bytes=hex(hex);}
    }
    private NeoEditorBinaryCodec() {}
    static final class Prepared {
        final byte[] bytes;final int monthAt,dayAt,batteryAt,hourAt,minuteAt,secondAt,capAt;
        Prepared(byte[] bytes,int monthAt,int dayAt,int batteryAt){this(bytes,monthAt,dayAt,batteryAt,-1,-1,-1,-1);}
        Prepared(byte[] bytes,int monthAt,int dayAt,int batteryAt,int hourAt,int minuteAt,int secondAt,int capAt){this.bytes=bytes;this.monthAt=monthAt;this.dayAt=dayAt;this.batteryAt=batteryAt;this.hourAt=hourAt;this.minuteAt=minuteAt;this.secondAt=secondAt;this.capAt=capAt;}
    }
    static final class Style {
        final int fontPixels,argb,rasterHeight;
        Style(int fontPixels,int argb,int rasterHeight){
            require(fontPixels>=12&&fontPixels<=64&&(argb>>>24)==255&&rasterHeight>0&&rasterHeight<=466,"Invalid Neo glyph style");
            this.fontPixels=fontPixels;this.argb=argb;this.rasterHeight=rasterHeight;
        }
        @Override public boolean equals(Object other){
            if(!(other instanceof Style))return false;Style style=(Style)other;
            return fontPixels==style.fontPixels&&argb==style.argb&&rasterHeight==style.rasterHeight;
        }
        @Override public int hashCode(){return (fontPixels*31+argb)*31+rasterHeight;}
    }
    static Map<Style,Integer> allocateGroups(List<Style> styles){
        require(styles!=null,"Missing Neo glyph styles");
        Map<Style,Integer> groups=new LinkedHashMap<>();int[] available={0,1,2,4,5,6};
        for(Style style:styles){
            require(style!=null,"Missing Neo glyph style");
            if(groups.containsKey(style))continue;
            require(groups.size()<available.length,"Для проекта Watch Neo требуется больше шести разных наборов цифр. Выберите общий шрифт и цвет для части показателей");
            groups.put(style,available[groups.size()]);
        }
        return Collections.unmodifiableMap(groups);
    }
    static Prepared prepareEditor(byte[] donor,boolean date,boolean battery){return prepareEditor(donor,date,battery,false);}
    static Prepared prepareEditor(byte[] donor,boolean date,boolean battery,boolean analog){
        List<byte[]> records=new ArrayList<>();int at=ELEMENT_END,monthAt=-1,dayAt=-1,batteryAt=-1,hourAt=-1,minuteAt=-1,secondAt=-1,capAt=-1;
        if(date){monthAt=at;records.add(KnownRecord.MONTH.bytes);at+=12;dayAt=at;records.add(KnownRecord.DAY.bytes);at+=12;}
        if(battery){batteryAt=at;records.add(KnownRecord.NUMERIC_BATTERY.bytes);at+=8;}
        if(analog){
            hourAt=at;records.add(hex("010a00dd0067002cc4010019008400e900e900"));at+=19;
            minuteAt=at;records.add(hex("010a01dd004400e4d001001900a700e900e900"));at+=19;
            secondAt=at;records.add(hex("010a02e4000400f0e001000b000801e900e900"));at+=19;
            capAt=at;records.add(hex("0100db00db0030eb01001d001d00"));
        }
        return new Prepared(relocate(donor,records),monthAt,dayAt,batteryAt,hourAt,minuteAt,secondAt,capAt);
    }
    static byte[] appendKnownRecords(byte[] donor,List<KnownRecord> records){
        require(records!=null,"Missing Neo records");EnumSet<KnownRecord> seen=EnumSet.noneOf(KnownRecord.class);List<byte[]> bytes=new ArrayList<>();
        for(KnownRecord record:new ArrayList<>(records)){require(record!=null&&seen.add(record),"Duplicate or missing Neo field");bytes.add(record.bytes);}
        return relocate(donor,bytes);
    }
    private static byte[] relocate(byte[] donor,List<byte[]> records){
        donor=donor==null?null:donor.clone();validateDonor(donor);int added=0;for(byte[] record:records)added+=record.length;
        int newBody=(ELEMENT_END+added+2+3)&~3,delta=newBody-RESOURCE_BODY;
        require(delta>=0&&donor.length<=MAXIMUM-delta,"Neo package capacity exceeded");
        byte[] result=new byte[donor.length+delta];System.arraycopy(donor,0,result,0,ELEMENT_END);int at=ELEMENT_END;
        for(byte[] record:records){System.arraycopy(record,0,result,at,record.length);at+=record.length;}
        System.arraycopy(donor,RESOURCE_BODY,result,newBody,donor.length-RESOURCE_BODY);
        for(int pointer:pointerOffsets()){
            long rebased=u32(donor,pointer)+delta;
            require(rebased>=newBody&&rebased<result.length&&rebased<=0xFFFFFFFFL,"Neo pointer relocation overflow");put32(result,pointer,rebased);
        }
        return result;
    }
    private static void validateDonor(byte[] donor){
        require(donor!=null&&donor.length==DONOR_LENGTH,"Unsupported Neo donor size");
        require(Arrays.equals(Arrays.copyOfRange(donor,0,4),hex("2301ffff"))&&u16(donor,12)==16&&u16(donor,14)==0x257,"Unsupported Neo header");
        require(donor[16]==1&&donor[17]==1,"Unsupported Neo digit intro");
        for(int group=0;group<7;group++){
            int entry=18+83*group;
            require((donor[entry]&255)==group,"Unsupported Neo digit group");
            int tail=entry+81;
            require(donor[tail]==(group==6?0:1)&&donor[tail+1]==(group==6?0:1),"Unsupported Neo digit tail");
        }
        int end=0x257;
        for(int i=0;i<RECORD_OFFSETS.length;i++){
            byte[] expected=hex(RECORD_HEX[i]);
            require(RECORD_OFFSETS[i]==end&&Arrays.equals(expected,Arrays.copyOfRange(donor,end,end+expected.length)),"Unsupported Neo element record");
            end+=expected.length;
        }
        require(end==ELEMENT_END&&donor[end]==0&&donor[end+1]==0&&donor[end+2]==0,"Invalid Neo element terminator");
        List<int[]> extents=new ArrayList<>();
        for(int at:pointerOffsets()){
            long pointer=u32(donor,at);
            int width=u16(donor,at+4),height=u16(donor,at+6);
            require(pointer>=RESOURCE_BODY&&pointer<=donor.length-8&&width>0&&width<=466&&height>0&&height<=466,"Invalid Neo resource tuple");
            // The exact first 0x23 record points inside the pinned final bar resource.
            if(at==0x259){require(pointer==0x4CF40&&width==1&&height==1,"Invalid pinned opaque Neo pointer");continue;}
            int start=(int)pointer;
            require(donor[start]==1&&donor[start+1]==2&&donor[start+2]==0&&donor[start+3]==0,"Invalid Neo RGB565 header");
            long size=u32(donor,start+4);
            int directory=((width+7)/8)*((height+7)/8)*4;
            require(size>=directory&&size<=donor.length-start-8,"Invalid Neo RGB565 extent");
            extents.add(new int[]{start,start+8+(int)size,width,height});
        }
        extents.sort(Comparator.comparingInt(value->value[0]));
        for(int i=1;i<extents.size();i++){
            int[] prior=extents.get(i-1),next=extents.get(i);
            require(prior[1]<=next[0]||Arrays.equals(prior,next),"Overlapping or inconsistent Neo resources");
        }
        require(DONOR_SHA.equals(sha256(donor)),"Neo donor hash mismatch");
    }
    private static int[] pointerOffsets(){
        int[] offsets=new int[104];int count=0;offsets[count++]=4;
        for(int group=0;group<7;group++)for(int digit=0;digit<10;digit++)offsets[count++]=19+83*group+digit*8;
        for(int at:new int[]{0x259,0x267,0x2DE,0x331})offsets[count++]=at;
        for(int i=0;i<7;i++)offsets[count++]=0x276+i*8;
        for(int at:new int[]{0x33B,0x3B5})for(int i=0;i<11;i++)offsets[count++]=at+8+i*8;
        require(count==offsets.length,"Invalid Neo pointer table");return offsets;
    }
    private static int u16(byte[] bytes,int at){return (bytes[at]&255)|((bytes[at+1]&255)<<8);}
    private static long u32(byte[] bytes,int at){return (bytes[at]&255L)|((bytes[at+1]&255L)<<8)|((bytes[at+2]&255L)<<16)|((bytes[at+3]&255L)<<24);}
    private static void put32(byte[] bytes,int at,long value){for(int i=0;i<4;i++)bytes[at+i]=(byte)(value>>>(i*8));}
    private static byte[] hex(String value){byte[] bytes=new byte[value.length()/2];for(int i=0;i<bytes.length;i++)bytes[i]=(byte)Integer.parseInt(value.substring(i*2,i*2+2),16);return bytes;}
    private static String sha256(byte[] bytes){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result=new StringBuilder(64);
            for(byte value:digest){result.append(Character.forDigit((value>>>4)&15,16));result.append(Character.forDigit(value&15,16));}
            return result.toString();
        }catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable",e);}
    }
    private static void require(boolean condition,String message){if(!condition)throw new IllegalArgumentException(message);}
}
