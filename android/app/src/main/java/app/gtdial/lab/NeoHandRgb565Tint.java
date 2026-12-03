package app.gtdial.lab;

import java.io.IOException;

/** Multiplies stored RGB565 channels without changing tile encoding or straight alpha. */
final class NeoHandRgb565Tint {
    private NeoHandRgb565Tint() {}
    static byte[] apply(byte[] original,int width,int height,int tint)throws IOException{
        Gt01DialContainerCodec.require(original!=null&&original.length>=8&&width>0&&width<=466&&height>0&&height<=466,"Neo hand tint bounds");
        Gt01DialContainerCodec.require(tint==0||(tint>>>24)==255,"Neo hand tint alpha");
        byte[] source=original.clone(),result=source.clone();
        Gt01DialContainerCodec.require(source[0]==1&&source[1]==2&&source[2]==0&&source[3]==0&&u32(source,4)==source.length-8,"Neo hand tint format");
        int columns=(width+7)/8,tiles=columns*((height+7)/8),directory=tiles*4;
        Gt01DialContainerCodec.require(directory<=source.length-8,"Neo hand tint directory");
        for(int tile=0;tile<tiles;tile++){
            long entry=u32(source,8+tile*4);int start=(int)(entry&0x3FFFFF),length=(int)((entry>>>22)&511);
            Gt01DialContainerCodec.require(start>=directory&&length>0&&start+length<=source.length-8,"Neo hand tint tile extent");
            int at=8+start,end=at+length,count=0;
            if((entry&0x80000000L)!=0){
                Gt01DialContainerCodec.require(length==192,"Neo hand tint raw tile");
                while(at<end){pixel(source,result,at,tint);at+=3;count++;}
            }else while(at<end){
                int command=source[at++]&255,run=command&127;
                Gt01DialContainerCodec.require(run>0&&run<=64-count,"Neo hand tint RLE count");
                int encodedPixels=(command&128)!=0?1:run;
                Gt01DialContainerCodec.require(encodedPixels*3<=end-at,"Neo hand tint pixel extent");
                for(int i=0;i<encodedPixels;i++){pixel(source,result,at,tint);at+=3;}
                count+=run;
            }
            Gt01DialContainerCodec.require(count==64&&at==end,"Neo hand tint tile coverage");
        }
        return result;
    }
    private static void pixel(byte[] source,byte[] result,int at,int tint){
        if(tint==0||tint==0xFFFFFFFF)return;
        int rgb=(source[at]&255)|((source[at+1]&255)<<8);
        int r=(((rgb>>>11)&31)*((tint>>>16)&255)+127)/255,g=(((rgb>>>5)&63)*((tint>>>8)&255)+127)/255,b=((rgb&31)*(tint&255)+127)/255;
        int derived=(r<<11)|(g<<5)|b;result[at]=(byte)derived;result[at+1]=(byte)(derived>>>8);
    }
    private static long u32(byte[] data,int at){return (data[at]&255L)|((data[at+1]&255L)<<8)|((data[at+2]&255L)<<16)|((data[at+3]&255L)<<24);}
}
