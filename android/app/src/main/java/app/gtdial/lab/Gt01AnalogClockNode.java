package app.gtdial.lab;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Offline finite QCCLOCK node matching the official QC64 PLB donor. */
final class Gt01AnalogClockNode {
    private Gt01AnalogClockNode() {}
    static byte[] build(){
        ByteBuffer node=ByteBuffer.allocate(124).order(ByteOrder.LITTLE_ENDIAN);
        node.putShort((short)8);
        string(node,"QCCLOCK");string(node,"");
        node.putShort((short)9);
        node.putShort((short)0).putInt(13947080);
        node.putShort((short)6);
        for(int value:new int[]{138,69,328,328})node.putShort((short)value);
        node.putShort((short)7);string(node,"images/hour.png");
        node.putShort((short)8);string(node,"images/min.png");
        node.putShort((short)9);string(node,"images/sec.png");
        node.putShort((short)11).putInt(0);
        node.putShort((short)12).putInt(20).putInt(113);
        node.putShort((short)13).putInt(19).putInt(143);
        node.putShort((short)14).putInt(16).putInt(162);
        node.putShort((short)0);
        if(node.hasRemaining())throw new IllegalStateException("Incomplete GT01 analog node");
        return node.array();
    }
    static void validate(byte[] node)throws IOException{
        Gt01DialContainerCodec.require(node!=null&&Arrays.equals(node,build()),"Unsupported GT01 analog node");
    }
    private static void string(ByteBuffer node,String text){
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        node.putShort((short)bytes.length).put(bytes);
    }
}
