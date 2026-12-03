package app.chasovoy.neodiag;

import java.nio.charset.StandardCharsets;

/** MoYoung V2 message command from the official WN01 client. */
final class NeoNotificationProtocol {
    private static final int MAX_MESSAGE_BYTES=230;

    private NeoNotificationProtocol() {}

    static byte[] frame(String title,String text,int packetLimit) {
        if(title==null||text==null||title.indexOf('\0')>=0||text.indexOf('\0')>=0)
            throw new IllegalArgumentException("Invalid notification");
        String message=title.isEmpty()?text:title+":"+text;
        int end=0,bytes=0;
        while(end<message.length()) {
            int codePoint=message.codePointAt(end);
            if(codePoint>=0xD800&&codePoint<=0xDFFF)
                throw new IllegalArgumentException("Invalid notification encoding");
            int size=codePoint<=0x7F?1:codePoint<=0x7FF?2:codePoint<=0xFFFF?3:4;
            if(bytes+size>MAX_MESSAGE_BYTES)break;
            bytes+=size;
            end+=Character.charCount(codePoint);
        }
        if(end==0)throw new IllegalArgumentException("Empty notification");
        byte[] body=message.substring(0,end).getBytes(StandardCharsets.UTF_8);
        byte[] frame=new byte[body.length+6];
        frame[0]=(byte)0xFE;frame[1]=(byte)0xEA;
        frame[2]=(byte)(packetLimit==20?0x10:0x20);
        frame[3]=(byte)frame.length;frame[4]=0x41;frame[5]=(byte)0x80;
        System.arraycopy(body,0,frame,6,body.length);
        return frame;
    }
}
