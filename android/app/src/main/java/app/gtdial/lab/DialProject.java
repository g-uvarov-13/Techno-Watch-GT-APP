package app.gtdial.lab;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** Immutable authoring data; never grants permission to install a watch package. */
final class DialProject {
    static final class Element {
        final String id,caption;
        final int x,y,width,height,argb,fontPixels,captionPixels;
        Element(String id,int x,int y,int w,int h,int argb) {
            this(id,x,y,w,h,argb,DialRuntimeProfile.field(id).fontPixels);
        }
        Element(String id,int x,int y,int w,int h,int argb,int fontPixels) {
            this(id,x,y,w,h,argb,fontPixels,"");
        }
        Element(String id,int x,int y,int w,int h,int argb,int fontPixels,String caption){
            this(id,x,y,w,h,argb,fontPixels,caption,12);
        }
        Element(String id,int x,int y,int w,int h,int argb,int fontPixels,String caption,int captionPixels){
            validateCaption(caption);this.caption=caption;
            if(captionPixels<12||captionPixels>40)throw new IllegalArgumentException("Размер подписи: от 12 до 40 пикселей");
            this.captionPixels=caption.isEmpty()?12:captionPixels;
            this.id=id;this.x=x;this.y=y;width=w;height=h;this.argb=argb;this.fontPixels=fontPixels;
        }
        Element at(int x,int y) { return new Element(id,x,y,width,height,argb,fontPixels,caption,captionPixels); }
        Element color(int color) { return new Element(id,x,y,width,height,color,fontPixels,caption,captionPixels); }
        Element withCaption(String text){return withCaption(text,captionPixels);}
        Element withCaption(String text,int pixels){return new Element(id,x,y,width,height,argb,fontPixels,text,pixels);}
        Element sized(int font) {
            DialRuntimeProfile.Field f=DialRuntimeProfile.field(id);
            return new Element(id,x,y,scaled(f.width,font,f.fontPixels),scaled(f.height,font,f.fontPixels),argb,font,caption,captionPixels);
        }
        private static void validateCaption(String text){
            if(text==null||text.codePointCount(0,text.length())>32)throw new IllegalArgumentException("Подпись: до 32 символов");
            for(int at=0;at<text.length();){int code=text.codePointAt(at);
                if(Character.isISOControl(code)||code==0x2028||code==0x2029||code>=0xD800&&code<=0xDFFF)
                    throw new IllegalArgumentException("Подпись должна быть одной строкой без управляющих символов");
                at+=Character.charCount(code);
            }
        }
        private static int scaled(int value,int font,int base){return Math.max(1,Math.round(value*font/(float)base));}
        boolean inCircle() {
            return corner(x,y)&&corner(x+width,y)&&corner(x,y+height)&&corner(x+width,y+height);
        }
        private boolean corner(int x,int y) {
            long dx=(long)x-233,dy=(long)y-233;
            return dx*dx+dy*dy<=233L*233;
        }
        boolean overlaps(Element other) {
            return x<other.x+other.width&&x+width>other.x&&y<other.y+other.height&&y+height>other.y;
        }
    }
    static final class Background {
        final String sha256;
        final int width,height,x,y,size;
        Background(String hash,int width,int height,int x,int y,int size) {
            sha256=hash;this.width=width;this.height=height;this.x=x;this.y=y;this.size=size;
        }
        Background crop(int x,int y,int size) { return new Background(sha256,width,height,x,y,size); }
    }
    final String id,name;
    final int revision;
    final Background background;
    final List<Element> elements;
    final boolean analogClock,timeColon;
    final DialAnalogStyle analogStyle;
    DialProject(String id,int revision,String name,Background background,List<Element> elements) {
        this(id,revision,name,background,elements,false);
    }
    DialProject(String id,int revision,String name,Background background,List<Element> elements,boolean analogClock) {
        this(id,revision,name,background,elements,analogClock,false);
    }
    DialProject(String id,int revision,String name,Background background,List<Element> elements,boolean analogClock,boolean timeColon) {
        this(id,revision,name,background,elements,analogClock,timeColon,DialAnalogStyle.DEFAULT);
    }
    DialProject(String id,int revision,String name,Background background,List<Element> elements,boolean analogClock,boolean timeColon,DialAnalogStyle analogStyle) {
        this.id=id;this.revision=revision;this.name=name;this.background=background;
        this.analogClock=analogClock;
        this.timeColon=timeColon;
        this.analogStyle=java.util.Objects.requireNonNull(analogStyle);
        ArrayList<Element> ordered=new ArrayList<>(elements);
        ordered.sort((a,b)->Integer.compare(DialRuntimeProfile.FIELDS.indexOf(DialRuntimeProfile.field(a.id)),
            DialRuntimeProfile.FIELDS.indexOf(DialRuntimeProfile.field(b.id))));
        this.elements=Collections.unmodifiableList(ordered);
    }
    static DialProject blank() {
        return new DialProject(UUID.randomUUID().toString(),0,"Мой циферблат",null,Collections.emptyList());
    }
    DialProject with(String name,Background bg,List<Element> nodes) {
        return new DialProject(id,revision,name,bg,nodes,analogClock,timeColon,analogStyle);
    }
    DialProject revised(int revision) { return new DialProject(id,revision,name,background,elements,analogClock,timeColon,analogStyle); }
    DialProject withAnalogClock(boolean enabled){return new DialProject(id,revision,name,background,elements,enabled,timeColon,analogStyle);}
    DialProject withTimeColon(boolean enabled){return new DialProject(id,revision,name,background,elements,analogClock,enabled,analogStyle);}
    DialProject withAnalogStyle(DialAnalogStyle style){return new DialProject(id,revision,name,background,elements,analogClock,timeColon,style);}
    void validate(boolean requireBackground) {
        UUID.fromString(id);
        if(revision<0||name==null||(requireBackground&&name.trim().isEmpty())||name.length()>80||name.indexOf('\0')>=0)
            throw new IllegalArgumentException("Название: от 1 до 80 символов");
        if(background==null) {
            if(requireBackground) throw new IllegalArgumentException("Сначала выберите фотографию");
        } else {
            Background b=background;
            if(b.sha256==null||!b.sha256.matches("[0-9a-f]{64}")||b.width<=0||b.height<=0
                ||(long)b.width*b.height>DialImageNormalizer.MAX_PIXELS||b.size<1
                ||b.x<0||b.y<0||(long)b.x+b.size>b.width||(long)b.y+b.size>b.height)
                throw new IllegalArgumentException("Недопустимая область фотографии");
        }
        HashSet<String> ids=new HashSet<>();
        if(elements.size()>11) throw new IllegalArgumentException("Слишком много показателей");
        if(requireBackground&&elements.isEmpty()&&!analogClock)throw new IllegalArgumentException("Добавьте хотя бы один показатель");
        for(Element e:elements) {
            DialRuntimeProfile.Field f=DialRuntimeProfile.field(e.id);
            if(!ids.add(e.id)||e.fontPixels<12||e.fontPixels>64
                ||e.width!=Element.scaled(f.width,e.fontPixels,f.fontPixels)||e.height!=Element.scaled(f.height,e.fontPixels,f.fontPixels)||(e.argb>>>24)!=255
                ||e.x<0||e.y<0||e.x>466-e.width||e.y>466-e.height||!e.inCircle())
                throw new IllegalArgumentException("Показатель выходит за круг или имеет неверные параметры");
        }
    }
    JSONObject toJson() throws JSONException {
        JSONObject j=new JSONObject().put("format","gtdial-project").put("schemaVersion",1)
            .put("id",id).put("revision",revision).put("name",name)
            .put("deviceProfile",DialRuntimeProfile.DEVICE).put("runtimeProfile",DialRuntimeProfile.ID);
        if(analogClock)j.put("analogClock",true);
        if(timeColon)j.put("timeColon",true);
        if(!analogStyle.isDefault()){
            JSONArray colors=new JSONArray();
            for(DialAnalogStyle.Part part:DialAnalogStyle.Part.values())colors.put(analogStyle.color(part));
            j.put("analogStyle",colors);
        }
        if(background!=null) {
            Background b=background;
            j.put("background",new JSONObject().put("source","source.png").put("sha256",b.sha256)
                .put("width",b.width).put("height",b.height)
                .put("crop",new JSONArray().put(b.x).put(b.y).put(b.size).put(b.size)));
        }
        JSONArray nodes=new JSONArray();
        for(Element e:elements) {
            JSONObject node=new JSONObject().put("id",e.id)
                .put("rect",new JSONArray().put(e.x).put(e.y).put(e.width).put(e.height)).put("argb",e.argb);
            if(e.fontPixels!=DialRuntimeProfile.field(e.id).fontPixels)node.put("fontPixels",e.fontPixels);
            if(!e.caption.isEmpty())node.put("caption",e.caption);
            if(e.captionPixels!=12)node.put("captionPixels",e.captionPixels);
            nodes.put(node);
        }
        return j.put("elements",nodes);
    }
    static DialProject fromJson(JSONObject j,boolean requireBackground) throws JSONException {
        if(!"gtdial-project".equals(j.getString("format"))||integer(j,"schemaVersion")!=1
            ||!DialRuntimeProfile.DEVICE.equals(j.getString("deviceProfile"))
            ||!DialRuntimeProfile.ID.equals(j.getString("runtimeProfile")))
            throw new IllegalArgumentException("Неподдерживаемый формат проекта");
        Background b=null;
        if(j.has("background")) {
            JSONObject bg=j.getJSONObject("background");JSONArray c=bg.getJSONArray("crop");
            if(!"source.png".equals(bg.getString("source"))||c.length()!=4||integer(c,2)!=integer(c,3))
                throw new IllegalArgumentException("Недопустимая область фотографии");
            b=new Background(bg.getString("sha256"),integer(bg,"width"),integer(bg,"height"),integer(c,0),integer(c,1),integer(c,2));
        }
        JSONArray nodes=j.getJSONArray("elements");
        if(nodes.length()>11) throw new IllegalArgumentException("Слишком много показателей");
        List<Element> elements=new ArrayList<>();
        for(int i=0;i<nodes.length();i++) {
            JSONObject n=nodes.getJSONObject(i);JSONArray r=n.getJSONArray("rect");
            if(r.length()!=4) throw new IllegalArgumentException("Недопустимые координаты");
            String id=n.getString("id");
            if(n.has("caption")&&!(n.get("caption") instanceof String))throw new IllegalArgumentException("Ожидалась текстовая подпись");
            elements.add(new Element(id,integer(r,0),integer(r,1),integer(r,2),integer(r,3),integer(n,"argb"),
                n.has("fontPixels")?integer(n,"fontPixels"):DialRuntimeProfile.field(id).fontPixels,n.optString("caption",""),
                n.has("captionPixels")?integer(n,"captionPixels"):12));
        }
        if(j.has("analogClock")&&!(j.get("analogClock") instanceof Boolean))throw new IllegalArgumentException("Ожидался логический признак аналоговых часов");
        if(j.has("timeColon")&&!(j.get("timeColon") instanceof Boolean))throw new IllegalArgumentException("Ожидался логический признак разделителя");
        DialAnalogStyle style=DialAnalogStyle.DEFAULT;
        if(j.has("analogStyle")){
            JSONArray values=j.getJSONArray("analogStyle");int[] colors=new int[DialAnalogStyle.Part.values().length];
            if(values.length()!=colors.length)throw new IllegalArgumentException("Цвета аналогового циферблата");
            for(int i=0;i<colors.length;i++)colors[i]=integer(values,i);
            style=new DialAnalogStyle(colors);
        }
        DialProject p=new DialProject(j.getString("id"),integer(j,"revision"),j.getString("name"),b,elements,j.optBoolean("analogClock",false),j.optBoolean("timeColon",false),style);
        p.validate(requireBackground);return p;
    }
    private static int integer(JSONObject j,String key) throws JSONException { return exactInteger(j.get(key)); }
    private static int integer(JSONArray j,int index) throws JSONException { return exactInteger(j.get(index)); }
    private static int exactInteger(Object value) {
        if(!(value instanceof Integer)&&!(value instanceof Long)) throw new IllegalArgumentException("Ожидалось целое число");
        long n=((Number)value).longValue();
        if(n<Integer.MIN_VALUE||n>Integer.MAX_VALUE) throw new IllegalArgumentException("Число вне диапазона");
        return (int)n;
    }
}
