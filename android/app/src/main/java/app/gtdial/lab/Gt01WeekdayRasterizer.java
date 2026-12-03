package app.gtdial.lab;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Captures the seven Russian weekday glyph images once for the immutable snapshot. */
final class Gt01WeekdayRasterizer {
    private Gt01WeekdayRasterizer() {}
    static Gt01WeekdaySnapshotData capture(DialProject project,Gt01DialContainerCodec.Container donor)throws IOException{
        DialProject.Element field=null;for(DialProject.Element element:project.elements)if("TIME_W".equals(element.id))field=element;
        if(field==null)return null;
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);paint.setTypeface(Typeface.DEFAULT);paint.setTextSize(field.fontPixels);paint.setColor(field.argb);paint.setTextAlign(Paint.Align.CENTER);
        String[] labels={"ВС","ПН","ВТ","СР","ЧТ","ПТ","СБ"};int width=1;Paint.FontMetrics metrics=paint.getFontMetrics();
        for(String label:labels)width=Math.max(width,(int)Math.ceil(paint.measureText(label)));
        int height=Math.max(1,(int)Math.ceil(metrics.descent-metrics.ascent));
        Gt01DialContainerCodec.require(width<=field.width&&height<=field.height,"День недели не помещается в область GT01");
        int x=field.x,y=field.y+(field.height-height)/2;int[] indices={11,16,22,29,36,42,46};List<byte[]> images=new ArrayList<>();
        for(int day=0;day<7;day++){
            Bitmap bitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
            try{
                new Canvas(bitmap).drawText(labels[day],width/2f,height/2f-(metrics.ascent+metrics.descent)/2,paint);
                int[] pixels=new int[width*height];bitmap.getPixels(pixels,0,width,0,0,width,height);byte[] bgra=new byte[pixels.length*4];
                for(int i=0;i<pixels.length;i++){
                    int pixel=pixels[i],alpha=pixel>>>24;bgra[i*4]=(byte)(((pixel&255)*alpha+127)/255);
                    bgra[i*4+1]=(byte)((((pixel>>>8)&255)*alpha+127)/255);bgra[i*4+2]=(byte)((((pixel>>>16)&255)*alpha+127)/255);bgra[i*4+3]=(byte)alpha;
                }
                images.add(Gt01WeekdayPgfCodec.encode(donor.resource(indices[day]),width,height,bgra));
            }finally{bitmap.recycle();}
        }
        return Gt01WeekdaySnapshotData.create(x,y,width,height,images);
    }
}
