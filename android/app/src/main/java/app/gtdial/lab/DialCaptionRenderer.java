package app.gtdial.lab;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import java.io.IOException;

/** Bakes immutable one-line metric captions into the phone-prepared dial background. */
final class DialCaptionRenderer {
    static final class Bounds {
        final int x,y,width,height;
        Bounds(int x,int y,int width,int height){this.x=x;this.y=y;this.width=width;this.height=height;}
    }
    private DialCaptionRenderer() {}
    static Bounds bounds(DialProject.Element element,int width,int height)throws IOException{
        int x=element.x+(element.width-width)/2,y=element.y+element.height+3;
        if(width<1||height<1||width>466||height>466||!corner(x,y)||!corner(x+width,y)||!corner(x,y+height)||!corner(x+width,y+height))
            throw new IOException("Подпись «"+element.caption+"» выходит за круг. Переместите показатель или сократите подпись");
        return new Bounds(x,y,width,height);
    }
    static void validate(DialProject project)throws IOException{
        Paint paint=paint();for(DialProject.Element element:project.elements)if(!element.caption.isEmpty())measure(element,paint);
    }
    static Bitmap decorate(Bitmap background,DialProject project)throws IOException{
        return decorate(background,project,false);
    }
    static Bitmap decorate(Bitmap background,DialProject project,boolean neo)throws IOException{
        boolean present=project.timeColon&&DialEditorGeometry.joinedTime(project);
        for(DialProject.Element element:project.elements)if(!element.caption.isEmpty())present=true;
        present|=project.analogClock&&(project.analogStyle.color(DialAnalogStyle.Part.NUMERALS)!=0
            ||project.analogStyle.color(DialAnalogStyle.Part.TICKS)!=0);
        if(!present)return background;
        validate(project);Bitmap result=background.copy(Bitmap.Config.ARGB_8888,true);
        if(result==null)throw new IOException("Не удалось подготовить фон с подписями");
        try{render(new Canvas(result),project,neo);return result;}catch(IOException|RuntimeException|OutOfMemoryError e){result.recycle();throw e;}
    }
    static void draw(Canvas canvas,DialProject project,boolean neo)throws IOException{validate(project);render(canvas,project,neo);}
    private static void render(Canvas canvas,DialProject project,boolean neo)throws IOException{
        Paint paint=paint();
        if(project.analogClock)drawDialMarks(canvas,project.analogStyle,neo);
        if(project.timeColon&&DialEditorGeometry.joinedTime(project)){
            DialProject.Element hour=DialEditorGeometry.find(project,"HOUR");
            float x=hour.x+hour.width+DialEditorGeometry.TIME_GAP/2f,y=hour.y+hour.height/2f;
            float radius=Math.max(1f,Math.min(3f,hour.fontPixels/16f));
            float separation=Math.max(2f,hour.fontPixels/9f);
            paint.setColor(hour.argb);canvas.drawCircle(x,y-separation,radius,paint);canvas.drawCircle(x,y+separation,radius,paint);
        }
        for(DialProject.Element element:project.elements)if(!element.caption.isEmpty()){
            Bounds box=measure(element,paint);Paint.FontMetrics metrics=paint.getFontMetrics();paint.setColor(element.argb);
            canvas.drawText(element.caption,box.x+box.width/2f,box.y+box.height/2f-(metrics.ascent+metrics.descent)/2,paint);
        }
    }
    // Neo has a centered dial with a three-pixel margin. GT uses an offset dial.
    static int minuteMarkRadius(boolean neo){return neo?230:150;}
    private static void drawDialMarks(Canvas canvas,DialAnalogStyle style,boolean neo){
        float x=neo?233:302,y=233,radius=minuteMarkRadius(neo);
        Paint paint=paint();
        int ticks=style.color(DialAnalogStyle.Part.TICKS),numerals=style.color(DialAnalogStyle.Part.NUMERALS);
        if(ticks!=0){
            paint.setColor(ticks);
            for(int minute=0;minute<60;minute++){
                float length=minute%5==0?12:6;
                paint.setStrokeWidth(minute%5==0?3:1.5f);
                canvas.save();canvas.rotate(minute*6f,x,y);
                canvas.drawLine(x,y-radius,x,y-radius+length,paint);canvas.restore();
            }
        }
        if(numerals!=0){
            float inset=neo?188:120;paint.setColor(numerals);paint.setTextSize(24);
            Paint.FontMetrics metrics=paint.getFontMetrics();float baseline=y-(metrics.ascent+metrics.descent)/2f;
            canvas.drawText("12",x,baseline-inset,paint);canvas.drawText("3",x+inset,baseline,paint);
            canvas.drawText("6",x,baseline+inset,paint);canvas.drawText("9",x-inset,baseline,paint);
        }
    }
    private static Bounds measure(DialProject.Element element,Paint paint)throws IOException{
        paint.setTextSize(element.captionPixels);
        Paint.FontMetrics metrics=paint.getFontMetrics();return bounds(element,Math.max(1,(int)Math.ceil(paint.measureText(element.caption))),Math.max(1,(int)Math.ceil(metrics.descent-metrics.ascent)));
    }
    private static Paint paint(){Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);paint.setTypeface(Typeface.DEFAULT);paint.setTextSize(12);paint.setTextAlign(Paint.Align.CENTER);return paint;}
    private static boolean corner(int x,int y){long dx=(long)x-233,dy=(long)y-233;return dx*dx+dy*dy<=233L*233;}
}
