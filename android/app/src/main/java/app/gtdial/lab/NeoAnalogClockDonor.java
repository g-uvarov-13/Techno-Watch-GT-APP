package app.gtdial.lab;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.security.MessageDigest;

/** Sealed unchanged analog resources extracted from the pinned official Neo donor. */
final class NeoAnalogClockDonor {
    static final String ASSET="neo_dials/analog-clock-v1.bin";
    static final int[] WIDTHS={25,25,11,29},HEIGHTS={132,167,264,29};
    private final byte[][] images;private final int[][] pixels;
    private NeoAnalogClockDonor(byte[][] images,int[][] pixels){this.images=images;this.pixels=pixels;}
    static NeoAnalogClockDonor decode(byte[] asset)throws IOException{
        require(asset!=null&&asset.length==10772,"Neo analog asset size");asset=asset.clone();
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(asset);StringBuilder hash=new StringBuilder();
            for(byte b:digest){hash.append(Character.forDigit((b>>>4)&15,16));hash.append(Character.forDigit(b&15,16));}
            require("d1958e00c4eb0413d02dd2e6906926d26339f2595f82a83e0db867b0b3599782".equals(hash.toString()),"Neo analog asset hash");
        }catch(java.security.NoSuchAlgorithmException e){throw new IOException(e);}
        ByteBuffer input=ByteBuffer.wrap(asset);require(input.getInt()==0x4E41434C,"Neo analog asset magic");
        byte[][] images=new byte[4][];int[][] pixels=new int[4][];int[] lengths={3254,4108,2624,766};
        for(int i=0;i<4;i++){
            require(input.remaining()>=4&&input.getInt()==lengths[i]&&input.remaining()>=lengths[i],"Neo analog blob bounds");
            images[i]=new byte[lengths[i]];input.get(images[i]);pixels[i]=decodePixels(images[i],WIDTHS[i],HEIGHTS[i]);
        }
        require(!input.hasRemaining(),"Neo analog asset EOF");return new NeoAnalogClockDonor(images,pixels);
    }
    byte[] image(int index){return images[index].clone();}
    int[] pixels(int index){return pixels[index].clone();}
    NeoAnalogClockDonor tinted(DialAnalogStyle style)throws IOException{
        DialAnalogStyle.Part[] parts={DialAnalogStyle.Part.HOUR,DialAnalogStyle.Part.MINUTE,DialAnalogStyle.Part.SECOND};
        byte[][] derived=new byte[4][];int[][] rendered=new int[4][];boolean changed=false;
        for(int i=0;i<4;i++){
            int tint=i<3?style.color(parts[i]):0;
            if(tint==0||tint==0xFFFFFFFF){derived[i]=images[i];rendered[i]=pixels[i];}
            else{derived[i]=NeoHandRgb565Tint.apply(images[i],WIDTHS[i],HEIGHTS[i],tint);rendered[i]=decodePixels(derived[i],WIDTHS[i],HEIGHTS[i]);changed=true;}
        }
        return changed?new NeoAnalogClockDonor(derived,rendered):this;
    }
    void validate(byte[] compiled,NeoEditorBinaryCodec.Prepared fields)throws IOException{
        require(compiled!=null&&compiled.length<=720896,"Neo analog package bounds");
        int[] records={fields.hourAt,fields.minuteAt,fields.secondAt,fields.capAt};
        String[] literals={"010a00dd0067002cc4010019008400e900e900","010a01dd004400e4d001001900a700e900e900","010a02e4000400f0e001000b000801e900e900","0100db00db0030eb01001d001d00"};
        long previousEnd=fields.bytes.length;
        for(int i=0;i<4;i++){
            int at=records[i],pointerAt=at+(i==3?6:7);String literal=literals[i];byte[] expected=new byte[literal.length()/2];
            for(int j=0;j<expected.length;j++)expected[j]=(byte)Integer.parseInt(literal.substring(j*2,j*2+2),16);
            require(at>=0&&at+expected.length<=compiled.length,"Neo analog record extent");
            byte[] actual=Arrays.copyOfRange(compiled,at,at+expected.length);
            System.arraycopy(expected,i==3?6:7,actual,i==3?6:7,4);require(Arrays.equals(expected,actual),"Neo analog record literals");
            long pointer=u32(compiled,pointerAt);require(pointer%4==0&&pointer>=previousEnd&&pointer<=compiled.length-images[i].length,"Neo analog resource pointer");
            require(Arrays.equals(images[i],Arrays.copyOfRange(compiled,(int)pointer,(int)pointer+images[i].length)),"Neo analog resource changed");previousEnd=pointer+images[i].length;
        }
    }
    private static int[] decodePixels(byte[] data,int width,int height)throws IOException{
        require(data[0]==1&&data[1]==2&&data[2]==0&&data[3]==0&&u32(data,4)==data.length-8,"Neo analog RGB565 extent");
        int columns=(width+7)/8,rows=(height+7)/8,directory=columns*rows*4,base=8;int[] output=new int[width*height];
        require(directory<=data.length-base,"Neo analog tile directory");
        for(int tile=0;tile<columns*rows;tile++){
            long entry=u32(data,base+tile*4);int start=(int)(entry&0x3FFFFF),length=(int)((entry>>>22)&0x1FF);
            require(start>=directory&&length>0&&start+length<=data.length-base,"Neo analog tile extent");
            int at=base+start,end=at+length,count=0;int[] pixels=new int[64];
            if((entry&0x80000000L)!=0){require(length==192,"Neo analog raw tile");while(at<end){pixels[count++]=pixel(data,at);at+=3;}}
            else while(at<end){
                int instruction=data[at++]&255,run=instruction&127;require(run>0&&run<=64-count,"Neo analog pixel run");
                if((instruction&128)!=0){require(at+3<=end,"Neo analog RLE pixel");Arrays.fill(pixels,count,count+run,pixel(data,at));at+=3;count+=run;}
                else{require(at+run*3<=end,"Neo analog literal pixels");for(int i=0;i<run;i++){pixels[count++]=pixel(data,at);at+=3;}}
            }
            require(count==64&&at==end,"Neo analog tile coverage");
            for(int i=0;i<64;i++){int row=i/8,column=i%8,x=tile%columns*8+(row%2==0?column:7-column),y=tile/columns*8+row;if(x<width&&y<height)output[y*width+x]=pixels[i];}
        }
        return output;
    }
    private static int pixel(byte[] data,int at){int rgb=(data[at]&255)|((data[at+1]&255)<<8),alpha=data[at+2]&255;return alpha==0?0:(alpha<<24)|(((rgb>>>11)&31)*255/31<<16)|(((rgb>>>5)&63)*255/63<<8)|((rgb&31)*255/31);}
    private static long u32(byte[] data,int at){return (data[at]&255L)|((data[at+1]&255L)<<8)|((data[at+2]&255L)<<16)|((data[at+3]&255L)<<24);}
    private static void require(boolean valid,String message)throws IOException{if(!valid)throw new IOException(message);}
}
