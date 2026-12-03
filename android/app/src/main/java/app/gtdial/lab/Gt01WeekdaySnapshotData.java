package app.gtdial.lab;

import java.io.IOException;
import java.util.List;
import java.util.ArrayList;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Frozen weekday PGFs and their common image rectangle, without Android rendering. */
final class Gt01WeekdaySnapshotData {
    static final int MAX_BYTES=2*1024*1024;
    final int x,y,width,height;
    private final List<byte[]> images;
    private Gt01WeekdaySnapshotData(int x,int y,int width,int height,List<byte[]> images){this.x=x;this.y=y;this.width=width;this.height=height;this.images=images;}
    static Gt01WeekdaySnapshotData create(int x,int y,int width,int height,List<byte[]> images)throws IOException{
        Gt01WeekdayImageNode.build(x,y,width,height);
        Gt01DialContainerCodec.require(images!=null&&images.size()==7,"Weekday snapshot requires seven PGFs");
        List<byte[]> frozen=new ArrayList<>();int total=44;
        for(byte[] image:images){
            Gt01DialContainerCodec.require(image!=null&&image.length>0&&image.length<=226000,"Weekday snapshot PGF size");
            byte[] copy=image.clone();Gt01WeekdayPgfCodec.Raster raster=Gt01WeekdayPgfCodec.decode(copy);
            Gt01DialContainerCodec.require(raster.width==width&&raster.height==height,"Weekday snapshot PGF dimensions");
            total+=copy.length;Gt01DialContainerCodec.require(total<=MAX_BYTES,"Weekday snapshot sidecar size");frozen.add(copy);
        }
        return new Gt01WeekdaySnapshotData(x,y,width,height,frozen);
    }
    static Gt01WeekdaySnapshotData decode(byte[] bytes)throws IOException{
        Gt01DialContainerCodec.require(bytes!=null&&bytes.length>=44&&bytes.length<=MAX_BYTES,"Weekday snapshot sidecar size");
        ByteBuffer input=ByteBuffer.wrap(bytes.clone()).order(ByteOrder.BIG_ENDIAN);
        Gt01DialContainerCodec.require(input.getInt()==0x4754574B&&input.getShort()==1&&input.getShort()==7,"Weekday snapshot header");
        int x=Short.toUnsignedInt(input.getShort()),y=Short.toUnsignedInt(input.getShort()),width=Short.toUnsignedInt(input.getShort()),height=Short.toUnsignedInt(input.getShort());
        List<byte[]> images=new ArrayList<>();
        for(int i=0;i<7;i++){
            Gt01DialContainerCodec.require(input.remaining()>=4,"Truncated weekday PGF length");int length=input.getInt();
            Gt01DialContainerCodec.require(length>0&&length<=226000&&length<=input.remaining(),"Weekday snapshot PGF length");
            byte[] image=new byte[length];input.get(image);images.add(image);
        }
        Gt01DialContainerCodec.require(!input.hasRemaining(),"Weekday snapshot trailing bytes");
        return create(x,y,width,height,images);
    }
    byte[] bytes(){
        int length=44;for(byte[] image:images)length+=image.length;
        ByteBuffer output=ByteBuffer.allocate(length).order(ByteOrder.BIG_ENDIAN);
        output.putInt(0x4754574B).putShort((short)1).putShort((short)7);
        output.putShort((short)x).putShort((short)y).putShort((short)width).putShort((short)height);
        for(byte[] image:images)output.putInt(image.length).put(image);
        return output.array();
    }
    byte[] image(int index){return images.get(index).clone();}
}
