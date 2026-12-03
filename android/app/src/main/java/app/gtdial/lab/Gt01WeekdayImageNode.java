package app.gtdial.lab;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Finite image node adapted from the confirmed QC64 WEEK node. */
final class Gt01WeekdayImageNode {
    private Gt01WeekdayImageNode() {}
    static byte[] build(int x,int y,int width,int height)throws IOException{
        Gt01DialContainerCodec.require(width>=1&&width<=466&&height>=1&&height<=466
            &&x>=0&&y>=0&&x<=466-width&&y<=466-height,"GT01 weekday image bounds");
        ByteBuffer node=ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        node.putShort((short)10).putShort((short)6).put("TIME_W".getBytes(StandardCharsets.US_ASCII));
        node.putShort((short)0).putShort((short)2);
        node.putShort((short)0).putInt(13947080);
        node.putShort((short)6).putShort((short)x).putShort((short)y).putShort((short)width).putShort((short)height);
        node.putShort((short)0);
        return node.array();
    }
    static void validate(byte[] node,int x,int y,int width,int height)throws IOException{
        Gt01DialContainerCodec.require(node!=null&&Arrays.equals(node,build(x,y,width,height)),"Unsupported GT01 weekday image node");
    }
}
