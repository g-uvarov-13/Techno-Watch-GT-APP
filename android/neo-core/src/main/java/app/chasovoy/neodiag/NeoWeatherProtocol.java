package app.chasovoy.neodiag;

import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/** Encodes the official WN01 current weather and seven-day forecast frames. */
final class NeoWeatherProtocol {
    static final class Day {
        final int weatherId,lowC,highC;
        Day(int weatherId,int lowC,int highC){this.weatherId=weatherId;this.lowC=lowC;this.highC=highC;}
    }
    private NeoWeatherProtocol() {}
    static List<byte[]> frames(String city,int weatherId,int temperatureC,int unit,int packetLimit,List<Day> days){
        validateCity(city);
        if(unit!=0&&unit!=1)throw new IllegalArgumentException("Invalid weather unit");
        if(packetLimit<20||packetLimit>244||packetLimit%4!=0)throw new IllegalArgumentException("Invalid weather packet limit");
        validateCode(weatherId);
        int temperature=temperature(temperatureC,unit);
        byte[] forecast=null;
        if(days!=null){
            if(days.size()!=7)throw new IllegalArgumentException("Weather forecast requires today and six days");
            forecast=new byte[21];
            for(int i=0;i<7;i++){
                Day day=days.get(i);
                if(day==null||day.lowC>day.highC)throw new IllegalArgumentException("Invalid weather forecast day");
                validateCode(day.weatherId);
                forecast[i*3]=(byte)day.weatherId;
                forecast[i*3+1]=(byte)temperature(day.lowC,unit);
                forecast[i*3+2]=(byte)temperature(day.highC,unit);
            }
        }
        String stripped=city.endsWith("市")?city.substring(0,city.length()-1):city;
        byte[] legacyCity=bounded(stripped,8,StandardCharsets.UTF_16BE);
        byte[] extendedCity=bounded(stripped,25,StandardCharsets.UTF_8);
        byte[] name=bounded(city,23,StandardCharsets.UTF_8);
        byte[] legacy=new byte[11+legacyCity.length];
        legacy[1]=(byte)weatherId;legacy[2]=(byte)temperature;
        for(int i=0;i<4;i++)legacy[4+i*2]=0x20;
        System.arraycopy(legacyCity,0,legacy,11,legacyCity.length);
        byte[] extended=new byte[9+extendedCity.length];
        extended[1]=(byte)weatherId;extended[2]=(byte)temperature;
        System.arraycopy(extendedCity,0,extended,9,extendedCity.length);
        List<byte[]> frames=new ArrayList<>();
        frames.add(frame(0x43,legacy,packetLimit));
        frames.add(frame(0xB5,extended,packetLimit));
        frames.add(frame(0x45,name,packetLimit));
        if(forecast!=null)frames.add(frame(0x42,forecast,packetLimit));
        return Collections.unmodifiableList(frames);
    }
    private static int temperature(int celsius,int unit){
        if(celsius<-128||celsius>127)throw new IllegalArgumentException("Weather temperature outside signed byte range");
        int value=unit==0?celsius:(celsius*9)/5+32;
        if(value<-128||value>127)throw new IllegalArgumentException("Converted weather temperature outside signed byte range");
        return value;
    }
    private static void validateCode(int code){if(code<0||code>7)throw new IllegalArgumentException("Invalid Neo weather code");}
    private static void validateCity(String city){
        if(city==null||city.isBlank())throw new IllegalArgumentException("Weather city missing");
        for(int i=0;i<city.length();){
            int codePoint=city.codePointAt(i);
            if(Character.isISOControl(codePoint)||codePoint>=0xD800&&codePoint<=0xDFFF)
                throw new IllegalArgumentException("Invalid weather city encoding");
            i+=Character.charCount(codePoint);
        }
    }
    private static byte[] bounded(String value,int limit,Charset charset){
        int end=0,bytes=0;
        while(end<value.length()){
            int next=end+Character.charCount(value.codePointAt(end));
            int size=value.substring(end,next).getBytes(charset).length;
            if(bytes+size>limit)break;
            bytes+=size;end=next;
        }
        return value.substring(0,end).getBytes(charset);
    }
    private static byte[] frame(int opcode,byte[] payload,int packetLimit){
        byte[] frame=new byte[payload.length+5];
        frame[0]=(byte)0xFE;frame[1]=(byte)0xEA;frame[2]=(byte)(packetLimit==20?0x10:0x20);
        frame[3]=(byte)frame.length;frame[4]=(byte)opcode;
        System.arraycopy(payload,0,frame,5,payload.length);
        return frame;
    }
}
