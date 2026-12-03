package app.gtdial.lab;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import app.chasovoy.neodiag.NeoOrdinaryDialPackage;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;

/** Compiles supported authoring nodes into the pinned Neo donor's existing live widgets. */
final class NeoProjectCompiler {
    private static final int SIZE = 466, MAX_BYTES = 720896;
    private static final int TIME = 0x2BA, SECONDS = 0x2AE;
    private static final int HEART = 0x2E6, CALORIES = 0x300, DISTANCE = 0x311, STEPS = 0x39B;
    private static final int BLANK_GROUP = 3;

    static final class Result {
        final byte[] bytes, previewPng;
        final int photoBlockSize;
        Result(byte[] bytes, byte[] previewPng, int photoBlockSize) {
            this.bytes = bytes; this.previewPng = previewPng; this.photoBlockSize = photoBlockSize;
        }
    }

    private static final class CapacityException extends IOException {
        CapacityException() { super("Проект превышает допустимый размер циферблата Watch Neo"); }
    }

    static String incompatibility(DialProject project) {
        if (project == null) return "Проект не найден";
        try { project.validate(false); }
        catch (IllegalArgumentException e) { return e.getMessage(); }

        if(project.elements.isEmpty()&&!project.analogClock)return "Добавьте часы или другой поддерживаемый показатель";
        for (DialProject.Element element : project.elements) {
            switch (element.id) {
                case "HOUR": case "MIN": case "TIME_S": case "STEPS":
                case "KCAL": case "HEART": case "DISTAN":
                case "TIME_M_D": case "TIME_W": case "BATTERY": break;
                case "AM_PM": return "Для подготовки Watch Neo удалите AM/PM. Проект можно сохранить с ним";
                default: return "Показатель не поддерживается в проектах Watch Neo";
            }
        }
        DialProject.Element hour = find(project, "HOUR"), minute = find(project, "MIN");
        if (hour != null && minute != null && (hour.argb != minute.argb||hour.fontPixels!=minute.fontPixels))
            return "Для подготовки Watch Neo выберите общий цвет и размер часов и минут";
        DialProject.Element calories = find(project, "KCAL"), heart = find(project, "HEART");
        // Existing saved projects used the donor-compatible 21/19 pair and remain installable.
        boolean legacySharedSizes=calories!=null&&heart!=null
                &&calories.fontPixels==DialRuntimeProfile.field("KCAL").fontPixels&&heart.fontPixels==DialRuntimeProfile.field("HEART").fontPixels;
        if (calories != null && heart != null && (calories.argb != heart.argb||(calories.fontPixels!=heart.fontPixels&&!legacySharedSizes)))
            return "Для подготовки Watch Neo выберите общий цвет и размер калорий и пульса";
        return null;
    }

    static Result compile(Context context, DialProjectRepository.Revision revision) throws IOException {
        if (revision == null) throw new IOException("Проект не найден");
        DialProject project = revision.project;
        String reason = incompatibility(project);
        if (reason != null) throw new IOException(reason);
        try{project.validate(true);}catch(IllegalArgumentException e){throw new IOException(e.getMessage(),e);}
        byte[] source;
        try (InputStream input = new FileInputStream(revision.source)) {
            source = DialImageNormalizer.read(input, DialImageNormalizer.MAX_BYTES);
        }
        require(project.background.sha256.equals(DialImageNormalizer.hash(source)), "Хеш фотографии не совпадает");
        BitmapFactory.Options dimensions = new BitmapFactory.Options();
        dimensions.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(source, 0, source.length, dimensions);
        DialImageNormalizer.checkDimensions(dimensions.outWidth, dimensions.outHeight);
        require(dimensions.outWidth == project.background.width && dimensions.outHeight == project.background.height
                && "image/png".equals(dimensions.outMimeType), "Размеры фотографии не совпадают");
        byte[] donor;
        try (InputStream input = context.getAssets().open("neo_dials/speedpulse-original.bin")) {
            donor = DialImageNormalizer.read(input, MAX_BYTES);
        }
        require(donor.length == 364716 && NeoOrdinaryDialPackage.ORIGINAL_SHA256.equals(DialImageNormalizer.hash(donor)),
                "Исходный пакет Watch Neo не прошёл проверку");
        NeoAnalogClockDonor analog=null;
        if(project.analogClock)try(InputStream input=context.getAssets().open(NeoAnalogClockDonor.ASSET)){analog=NeoAnalogClockDonor.decode(DialImageNormalizer.read(input,10772)).tinted(project.analogStyle);}
        Bitmap photo = null, background = null;
        try {
            photo = BitmapFactory.decodeByteArray(source, 0, source.length);
            require(photo != null, "Не удалось открыть фотографию");
            background = DialImageNormalizer.renderBackground(photo, project.background);
            photo.recycle(); photo = null;
            for (int blockSize : new int[]{1, 2, 4, 8}) {
                Bitmap reduced = blockSize == 1 ? background : blockPhoto(background, blockSize);
                Bitmap captioned=null;
                try { captioned=DialCaptionRenderer.decorate(reduced,project,true);return compilePackage(donor, project, captioned, blockSize,analog); }
                catch (CapacityException e) {
                    // Only a capacity failure permits another local encoding attempt.
                    if (blockSize == 8) throw new IOException("Фото не помещается в пакет Watch Neo даже после уменьшения детализации; выберите более простое изображение", e);
                } finally { if(captioned!=null&&captioned!=reduced)captioned.recycle();if (reduced != background) reduced.recycle(); }
            }
            throw new IOException("Не удалось подготовить пакет Watch Neo");
        } catch (OutOfMemoryError e) {
            throw new IOException("Недостаточно памяти для преобразования проекта Watch Neo", e);
        } finally {
            if (background != null) background.recycle();
            if (photo != null) photo.recycle();
        }
    }

    private static Bitmap blockPhoto(Bitmap original, int blockSize) {
        int[] pixels = new int[SIZE * SIZE];
        original.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE);
        for (int top = 0; top < SIZE; top += blockSize) {
            for (int left = 0; left < SIZE; left += blockSize) {
                int right = Math.min(SIZE, left + blockSize), bottom = Math.min(SIZE, top + blockSize);
                int sample = pixels[(top + (bottom - top) / 2) * SIZE + left + (right - left) / 2];
                for (int y = top; y < bottom; y++) Arrays.fill(pixels, y * SIZE + left, y * SIZE + right, sample);
            }
        }
        return Bitmap.createBitmap(pixels, SIZE, SIZE, Bitmap.Config.ARGB_8888);
    }

    private static Result compilePackage(byte[] donor, DialProject project, Bitmap background, int photoBlockSize,NeoAnalogClockDonor analog) throws IOException {
        if(project.analogClock||find(project,"TIME_M_D")!=null||find(project,"TIME_W")!=null||find(project,"BATTERY")!=null)
            return compileExtendedPackage(donor,project,background,photoBlockSize,analog);
        Bitmap preview = null, thumbnail = null;
        try {
            PackageBuilder builder = new PackageBuilder(donor);
            int[] blank = builder.transparentBlank();
            builder.tuple(0x261 + 6, builder.resource(background));
            builder.coordinates(0x26F + 3, 0, 0);
            for (int i = 0; i < 7; i++) builder.tuple(0x26F + 7 + i * 8, blank);
            for (int i = 0; i < 11; i++) {
                builder.tuple(0x33B + 8 + i * 8, blank);
                builder.tuple(0x3B5 + 8 + i * 8, blank);
            }
            builder.coordinates(0x33B + 4, 0, 0);
            builder.coordinates(0x3B5 + 4, 0, 0);
            builder.tuple(0x2DC + 2, blank);
            builder.tuple(DISTANCE + 32, blank);
            for (int group = 0; group < 7; group++)
                for (int digit = 0; digit < 10; digit++) builder.tuple(groupTuple(group, digit), blank);

            DialProject.Element hour = find(project, "HOUR"), minute = find(project, "MIN");
            DialProject.Element timeStyle = hour == null ? minute : hour;
            Glyphs timeGlyphs = timeStyle == null ? null : new Glyphs(timeStyle, null);
            if (timeGlyphs != null) builder.digits(2, timeGlyphs);
            placeTime(builder, 0, hour, timeGlyphs);
            placeTime(builder, 2, minute, timeGlyphs);

            DialProject.Element seconds = find(project, "TIME_S");
            if (seconds == null) {
                builder.coordinates(SECONDS + 4, 0, 0);
                builder.coordinates(SECONDS + 8, 0, 0);
            } else {
                Glyphs glyphs = new Glyphs(seconds, null);
                builder.digits(0, glyphs);
                builder.digits(1, glyphs);
                int left = textLeft(seconds, 2 * glyphs.width);
                int top = seconds.y + (seconds.height - glyphs.height) / 2;
                builder.coordinates(SECONDS + 4, left, top);
                builder.coordinates(SECONDS + 8, left + glyphs.width, top);
            }

            DialProject.Element heart = find(project, "HEART"), calories = find(project, "KCAL");
            DialProject.Element shared = heart == null ? calories : heart;
            Glyphs sharedGlyphs = shared == null ? null : new Glyphs(shared, heart != null && calories != null ? calories : null);
            if (sharedGlyphs != null) builder.digits(4, sharedGlyphs);
            placeMetric(builder, HEART, heart, sharedGlyphs, 4);
            placeMetric(builder, CALORIES, calories, sharedGlyphs, 4);
            DialProject.Element steps = find(project, "STEPS"), distance = find(project, "DISTAN");
            Glyphs stepsGlyphs = steps == null ? null : new Glyphs(steps, null);
            if (stepsGlyphs != null) builder.digits(6, stepsGlyphs);
            placeMetric(builder, STEPS, steps, stepsGlyphs, 6);
            Glyphs distanceGlyphs = distance == null ? null : new Glyphs(distance, null);
            if (distanceGlyphs != null) {
                builder.digits(5, distanceGlyphs);
                Bitmap decimal = distanceGlyphs.bitmap(".");
                try { builder.tuple(DISTANCE + 32, builder.resource(decimal)); }
                finally { decimal.recycle(); }
            }
            placeMetric(builder, DISTANCE, distance, distanceGlyphs, 5);

            preview = builder.preview();
            thumbnail = Bitmap.createScaledBitmap(preview, 280, 280, false);
            builder.tuple(4, builder.resource(thumbnail));
            byte[] bytes = builder.finish();
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            require(preview.compress(Bitmap.CompressFormat.PNG, 100, png), "Не удалось сохранить предпросмотр Neo");
            return new Result(bytes, png.toByteArray(), photoBlockSize);
        } finally {
            if (thumbnail != null) thumbnail.recycle();
            if (preview != null) preview.recycle();
        }
    }

    private static Result compileExtendedPackage(byte[] donor,DialProject project,Bitmap background,int photoBlockSize,NeoAnalogClockDonor analog)throws IOException{
        DialProject.Element date=find(project,"TIME_M_D"),battery=find(project,"BATTERY"),weekday=find(project,"TIME_W");
        NeoEditorBinaryCodec.Prepared prepared;
        Map<String,Glyphs> glyphs=new LinkedHashMap<>();List<NeoEditorBinaryCodec.Style> styles=new ArrayList<>();
        Map<NeoEditorBinaryCodec.Style,Integer> groups;
        try{
            prepared=NeoEditorBinaryCodec.prepareEditor(donor,date!=null,battery!=null,project.analogClock);
            for(DialProject.Element element:project.elements){
                if("TIME_W".equals(element.id))continue;
                DialProject.Element also="HEART".equals(element.id)?find(project,"KCAL"):
                    "KCAL".equals(element.id)?find(project,"HEART"):null;
                Glyphs value=new Glyphs(element,also,true);glyphs.put(element.id,value);styles.add(value.style());
            }
            groups=NeoEditorBinaryCodec.allocateGroups(styles);
        }catch(IllegalArgumentException e){throw new IOException(e.getMessage(),e);}
        Bitmap decorated=background.copy(Bitmap.Config.ARGB_8888,true),preview=null,thumbnail=null;
        require(decorated!=null,"Не удалось подготовить фон Watch Neo");
        try{
            PackageBuilder builder=new PackageBuilder(prepared.bytes,prepared,analog);
            if(project.analogClock){
                require(analog!=null,"Не найдены ресурсы аналоговых стрелок Neo");
                int[] records={prepared.hourAt,prepared.minuteAt,prepared.secondAt,prepared.capAt};
                for(int i=0;i<4;i++){int pointer=builder.nativeResource(analog.image(i));builder.mark(records[i]+(i==3?6:7),4);put32(builder.data,records[i]+(i==3?6:7),pointer);}
            }
            int[] blank=builder.transparentBlank();
            for(int group=0;group<7;group++)for(int digit=0;digit<10;digit++)builder.tuple(groupTuple(group,digit),blank);
            for(int i=0;i<7;i++)builder.tuple(0x26F+7+i*8,blank);
            builder.coordinates(0x26F+3,0,0);
            for(int at:new int[]{0x33B,0x3B5}){
                for(int i=0;i<11;i++)builder.tuple(at+8+i*8,blank);
                builder.coordinates(at+4,0,0);
            }
            builder.tuple(0x2DC+2,blank);builder.tuple(DISTANCE+32,blank);
            HashSet<Integer> written=new HashSet<>();
            for(Glyphs value:glyphs.values()){
                int group=groups.get(value.style());if(written.add(group))builder.digits(group,value);
            }
            for(int half=0;half<2;half++){
                String id=half==0?"HOUR":"MIN";DialProject.Element element=find(project,id);Glyphs value=glyphs.get(id);
                if(element!=null)fit(element,2*value.width,value.height);
                placeTime(builder,half*2,element,value,group(groups,value));
            }
            DialProject.Element seconds=find(project,"TIME_S");Glyphs secondsGlyphs=glyphs.get("TIME_S");
            if(seconds!=null)fit(seconds,2*secondsGlyphs.width,secondsGlyphs.height);
            placePair(builder,SECONDS,secondsGlyphs,group(groups,secondsGlyphs),seconds==null?0:textLeft(seconds,2*secondsGlyphs.width),
                seconds==null?0:seconds.y+(seconds.height-secondsGlyphs.height)/2);
            String[] metricIds={"HEART","KCAL","DISTAN","STEPS"};int[] metricRecords={HEART,CALORIES,DISTANCE,STEPS},digits={3,4,5,6};
            for(int i=0;i<metricIds.length;i++){
                DialProject.Element element=find(project,metricIds[i]);Glyphs value=glyphs.get(metricIds[i]);
                if(element!=null)fit(element,digits[i]*value.width,value.height);
                placeMetric(builder,metricRecords[i],element,value,group(groups,value));
            }
            Glyphs distance=glyphs.get("DISTAN");
            if(distance!=null){Bitmap point=distance.bitmap(".");try{builder.tuple(DISTANCE+32,builder.resource(point));}finally{point.recycle();}}
            Canvas staticArt=new Canvas(decorated);
            if(date!=null){
                Glyphs value=glyphs.get("TIME_M_D");Bitmap slash=value.symbol("/");
                try{
                    int width=4*value.width+slash.getWidth();fit(date,width,value.height);
                    int left=textLeft(date,width),top=date.y+(date.height-value.height)/2;
                    placePair(builder,prepared.monthAt,value,group(groups,value),left,top);
                    staticArt.drawBitmap(slash,left+2*value.width,top,null);
                    placePair(builder,prepared.dayAt,value,group(groups,value),left+2*value.width+slash.getWidth(),top);
                }finally{slash.recycle();}
            }
            if(battery!=null){
                Glyphs value=glyphs.get("BATTERY");Bitmap percent=value.symbol("%");
                try{
                    int width=3*value.width+percent.getWidth();fit(battery,width,value.height);
                    int left=textLeft(battery,width),top=battery.y+(battery.height-value.height)/2;
                    builder.selector(prepared.batteryAt+2,group(groups,value));
                    builder.coordinates(prepared.batteryAt+4,left+3*value.width/2,top);
                    staticArt.drawBitmap(percent,left+3*value.width,top,null);
                }finally{percent.recycle();}
            }
            if(weekday!=null){
                Glyphs value=new Glyphs(weekday,null,true);String[] labels={"ВС","ПН","ВТ","СР","ЧТ","ПТ","СБ"};int width=1;
                for(String label:labels)width=Math.max(width,(int)Math.ceil(value.paint.measureText(label)));
                fit(weekday,width,value.height);builder.coordinates(0x26F+3,textLeft(weekday,width),weekday.y+(weekday.height-value.height)/2);
                for(int i=0;i<labels.length;i++){
                    Bitmap label=value.bitmap(labels[i],width);
                    try{builder.tuple(0x26F+7+i*8,builder.resource(label));}finally{label.recycle();}
                }
            }
            builder.tuple(0x261+6,builder.resource(decorated));
            preview=builder.preview();thumbnail=Bitmap.createScaledBitmap(preview,280,280,false);
            builder.tuple(4,builder.resource(thumbnail));byte[] bytes=builder.finish();
            if(analog!=null)analog.validate(bytes,prepared);
            ByteArrayOutputStream png=new ByteArrayOutputStream();require(preview.compress(Bitmap.CompressFormat.PNG,100,png),"Не удалось сохранить предпросмотр Neo");
            return new Result(bytes,png.toByteArray(),photoBlockSize);
        }finally{if(thumbnail!=null)thumbnail.recycle();if(preview!=null)preview.recycle();decorated.recycle();}
    }
    private static int group(Map<NeoEditorBinaryCodec.Style,Integer> groups,Glyphs glyphs){return glyphs==null?BLANK_GROUP:groups.get(glyphs.style());}
    private static void fit(DialProject.Element element,int width,int height)throws IOException{
        require(width<=element.width&&height<=element.height,"Показатель «"+DialRuntimeProfile.field(element.id).label+"» не помещается в выбранную область Watch Neo");
    }
    private static void placePair(PackageBuilder builder,int record,Glyphs glyphs,int group,int left,int top)throws IOException{
        builder.selector(record+2,group);builder.selector(record+3,group);
        builder.coordinates(record+4,left,top);builder.coordinates(record+8,left+(glyphs==null?0:glyphs.width),top);
    }
    private static void placeTime(PackageBuilder builder, int first, DialProject.Element element, Glyphs glyphs) throws IOException {
        placeTime(builder,first,element,glyphs,2);
    }
    private static void placeTime(PackageBuilder builder,int first,DialProject.Element element,Glyphs glyphs,int group)throws IOException{
        for (int i = first; i < first + 2; i++) builder.selector(TIME + 2 + i, element == null ? BLANK_GROUP : group);
        if (element == null) {
            builder.coordinates(TIME + 6 + first * 4, 0, 0);
            builder.coordinates(TIME + 10 + first * 4, 0, 0);
            return;
        }
        int left = textLeft(element, 2 * glyphs.width), top = element.y + (element.height - glyphs.height) / 2;
        builder.coordinates(TIME + 6 + first * 4, left, top);
        builder.coordinates(TIME + 10 + first * 4, left + glyphs.width, top);
    }

    private static void placeMetric(PackageBuilder builder, int record, DialProject.Element element, Glyphs glyphs, int group) throws IOException {
        builder.selector(record + 2, element == null ? BLANK_GROUP : group);
        if (element == null) { builder.coordinates(record + 4, 0, 0); return; }
        // The donor numeric widget uses centre alignment. Keep its live text inside the authored node.
        builder.coordinates(record + 4, element.x + element.width / 2, element.y + (element.height - glyphs.height) / 2);
    }

    private static int textLeft(DialProject.Element element, int width) {
        int alignment = DialRuntimeProfile.field(element.id).align & 7;
        return alignment == 2 ? element.x + element.width - width
                : alignment == 4 ? element.x + (element.width - width) / 2 : element.x;
    }

    private static DialProject.Element find(DialProject project, String id) {
        for (DialProject.Element element : project.elements) if (id.equals(element.id)) return element;
        return null;
    }

    private static int groupTuple(int group, int digit) { return 19 + group * 83 + digit * 8; }

    private static final class Glyphs {
        final int width, height,fontPixels;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Glyphs(DialProject.Element element, DialProject.Element also) {
            this(element,also,false);
        }
        Glyphs(DialProject.Element element,DialProject.Element also,boolean normalized){
            int font = element.fontPixels;
            if (also != null) font = Math.min(font, also.fontPixels);
            fontPixels=font;
            paint.setTypeface(Typeface.DEFAULT);
            paint.setColor(element.argb);
            paint.setTextSize(font);
            paint.setTextAlign(Paint.Align.CENTER);
            int digitWidth=Math.max(1,(int)Math.ceil(paint.measureText("0")));
            if(normalized)for(int digit=1;digit<10;digit++)digitWidth=Math.max(digitWidth,(int)Math.ceil(paint.measureText(Integer.toString(digit))));
            width=digitWidth;
            if(normalized){Paint.FontMetrics metrics=paint.getFontMetrics();height=Math.max(1,(int)Math.ceil(metrics.descent-metrics.ascent));}
            else height=also==null?element.height:Math.min(element.height,also.height);
        }
        NeoEditorBinaryCodec.Style style(){return new NeoEditorBinaryCodec.Style(fontPixels,paint.getColor(),height);}
        Bitmap symbol(String text){return bitmap(text,Math.max(1,(int)Math.ceil(paint.measureText(text))));}
        Bitmap bitmap(String text) {
            return bitmap(text,width);
        }
        Bitmap bitmap(String text,int rasterWidth){
            Bitmap image = Bitmap.createBitmap(rasterWidth, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(image);
            Paint.FontMetrics metrics = paint.getFontMetrics();
            canvas.drawText(text, rasterWidth / 2f, height / 2f - (metrics.ascent + metrics.descent) / 2, paint);
            return image;
        }
    }

    private static final class PackageBuilder {
        final byte[] donor, data = new byte[MAX_BYTES];
        final boolean[] patched;
        final Map<String, int[]> resources = new HashMap<>();
        int length;
        final NeoEditorBinaryCodec.Prepared fields;
        final NeoAnalogClockDonor analog;
        PackageBuilder(byte[] donor) {
            this(donor,null);
        }
        PackageBuilder(byte[] donor,NeoEditorBinaryCodec.Prepared fields){this(donor,fields,null);}
        PackageBuilder(byte[] donor,NeoEditorBinaryCodec.Prepared fields,NeoAnalogClockDonor analog){
            this.analog=analog;
            this.donor = donor;
            this.fields=fields;
            patched = new boolean[donor.length];
            length = donor.length;
            System.arraycopy(donor, 0, data, 0, length);
        }
        int nativeResource(byte[] encoded)throws IOException{
            int start=(length+3)&~3;if(encoded.length>MAX_BYTES-start)throw new CapacityException();
            System.arraycopy(encoded,0,data,start,encoded.length);length=start+encoded.length;
            require(Arrays.equals(encoded,Arrays.copyOfRange(data,start,length)),"Изменены исходные ресурсы стрелок Neo");return start;
        }
        int[] transparentBlank() throws IOException {
            Bitmap blank = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            try { return resource(blank); } finally { blank.recycle(); }
        }
        void digits(int group, Glyphs glyphs) throws IOException {
            for (int digit = 0; digit < 10; digit++) {
                Bitmap image = glyphs.bitmap(Integer.toString(digit));
                try { tuple(groupTuple(group, digit), resource(image)); } finally { image.recycle(); }
            }
        }
        int[] resource(Bitmap image) throws IOException {
            byte[] encoded = encode(image);
            String key = image.getWidth() + "/" + image.getHeight() + "/" + DialImageNormalizer.hash(encoded);
            int[] existing = resources.get(key);
            if (existing != null) return existing;
            int start = (length + 3) & ~3;
            if (encoded.length > MAX_BYTES - start) throw new CapacityException();
            System.arraycopy(encoded, 0, data, start, encoded.length);
            length = start + encoded.length;
            int[] tuple = {start, image.getWidth(), image.getHeight()};
            verifyPixels(image, decode(data, start, tuple[1], tuple[2]));
            resources.put(key, tuple);
            return tuple;
        }
        void tuple(int at, int[] tuple) throws IOException {
            require(tuple.length == 3 && tuple[0] >= 0 && tuple[1] > 0 && tuple[1] <= SIZE && tuple[2] > 0 && tuple[2] <= SIZE,
                    "Неверный ресурс Watch Neo");
            mark(at, 8);
            put32(data, at, tuple[0]); put16(data, at + 4, tuple[1]); put16(data, at + 6, tuple[2]);
        }
        void coordinates(int at, int x, int y) throws IOException {
            require(x >= 0 && x < SIZE && y >= 0 && y < SIZE, "Положение поля выходит за экран Watch Neo");
            mark(at, 4); put16(data, at, x); put16(data, at + 2, y);
        }
        void selector(int at, int group) throws IOException {
            require(group >= 0 && group < 7 && (donor[at] & 255) < 7, "Неверная группа цифр Watch Neo");
            mark(at, 1); data[at] = (byte) group;
        }
        void mark(int at, int count) throws IOException {
            require(at >= 0 && count <= donor.length - at, "Поле вне исходного пакета Watch Neo");
            Arrays.fill(patched, at, at + count, true);
        }
        Bitmap picture(int at) throws IOException {
            long offset = u32(data, at);
            require(offset <= Integer.MAX_VALUE, "Смещение ресурса Watch Neo");
            return decode(data, (int) offset, u16(data, at + 4), u16(data, at + 6));
        }
        void paste(Canvas canvas, int tupleAt, int x, int y) throws IOException {
            Bitmap image = picture(tupleAt);
            try {
                require(x >= 0 && y >= 0 && image.getWidth() <= SIZE - x && image.getHeight() <= SIZE - y,
                        "Ресурс выходит за экран Watch Neo");
                canvas.drawBitmap(image, x, y, null);
            } finally { image.recycle(); }
        }
        Bitmap preview() throws IOException {
            Bitmap decodedBackground = picture(0x261 + 6);
            Bitmap result;
            try { result = decodedBackground.copy(Bitmap.Config.ARGB_8888, true); }
            finally { decodedBackground.recycle(); }
            require(result != null, "Не удалось создать предпросмотр Watch Neo");
            try {
                Canvas canvas = new Canvas(result);
                if(fields!=null){
                    paste(canvas,0x26F+7+8,u16(data,0x26F+3),u16(data,0x26F+5));
                    previewPair(canvas,SECONDS,"56");
                }
                for (int i = 0; i < 4; i++) {
                    int digit = new int[]{1, 2, 3, 4}[i], group = data[TIME + 2 + i] & 255;
                    paste(canvas, groupTuple(group, digit), u16(data, TIME + 6 + i * 4), u16(data, TIME + 8 + i * 4));
                }
                if(fields==null)for (int i = 0; i < 2; i++) {
                    int group = data[SECONDS + 2 + i] & 255;
                    paste(canvas, groupTuple(group, i == 0 ? 5 : 6), u16(data, SECONDS + 4 + i * 4), u16(data, SECONDS + 6 + i * 4));
                }
                previewMetrics(canvas,new int[]{HEART,CALORIES,DISTANCE,STEPS});
                if(fields!=null){
                    if(fields.monthAt>=0){previewPair(canvas,fields.monthAt,"09");previewPair(canvas,fields.dayAt,"28");}
                    if(fields.batteryAt>=0)previewMetrics(canvas,new int[]{fields.batteryAt});
                }
                if(analog!=null){
                    int[] records={fields.hourAt,fields.minuteAt,fields.secondAt,fields.capAt};float[] angles={17.466667f,209.6f,336f,0f};
                    for(int i=0;i<4;i++){
                        Bitmap image=Bitmap.createBitmap(analog.pixels(i),NeoAnalogClockDonor.WIDTHS[i],NeoAnalogClockDonor.HEIGHTS[i],Bitmap.Config.ARGB_8888);
                        try{canvas.save();if(i<3)canvas.rotate(angles[i],233,233);canvas.drawBitmap(image,u16(data,records[i]+(i==3?2:3)),u16(data,records[i]+(i==3?4:5)),null);canvas.restore();}finally{image.recycle();}
                    }
                }
                return result;
            } catch (IOException | RuntimeException | OutOfMemoryError e) { result.recycle(); throw e; }
        }
        private void previewMetrics(Canvas canvas,int[] metricRecords)throws IOException{
            for (int record : metricRecords) {
                int group = data[record + 2] & 255;
                if (group == BLANK_GROUP) continue;
                String text = record == HEART ? "72" : record == CALORIES ? "123" : record == DISTANCE ? "2.80" : record==STEPS?"1234":"85";
                int total = 0;
                for (int i = 0; i < text.length(); i++) {
                    Bitmap image = picture(text.charAt(i) == '.' ? DISTANCE + 32 : groupTuple(group, text.charAt(i) - '0'));
                    total += image.getWidth(); image.recycle();
                }
                int x = u16(data, record + 4) - total / 2, y = u16(data, record + 6);
                for (int i = 0; i < text.length(); i++) {
                    int tupleAt = text.charAt(i) == '.' ? DISTANCE + 32 : groupTuple(group, text.charAt(i) - '0');
                    paste(canvas, tupleAt, x, y);
                    x += u16(data, tupleAt + 4);
                }
            }
        }
        void previewPair(Canvas canvas,int record,String sample)throws IOException{
            for(int i=0;i<2;i++){
                int group=data[record+2+i]&255;
                paste(canvas,groupTuple(group,sample.charAt(i)-'0'),u16(data,record+4+i*4),u16(data,record+6+i*4));
            }
        }
        byte[] finish() throws IOException {
            for (int i = 0; i < donor.length; i++) require(patched[i] || donor[i] == data[i], "Изменена структура исходного пакета Neo");
            require(length <= MAX_BYTES, "Превышен размер пакета Neo");
            return Arrays.copyOf(data, length);
        }
    }

    private static byte[] encode(Bitmap image) throws IOException {
        int width = image.getWidth(), height = image.getHeight();
        require(width > 0 && width <= SIZE && height > 0 && height <= SIZE, "Размер ресурса Neo");
        int columns = (width + 7) / 8, rows = (height + 7) / 8, directoryBytes = columns * rows * 4;
        byte[] directory = new byte[directoryBytes];
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        for (int tile = 0; tile < columns * rows; tile++) {
            int[] pixels = new int[64];
            ByteArrayOutputStream raw = new ByteArrayOutputStream(192);
            for (int index = 0; index < 64; index++) {
                int row = index / 8, column = index % 8;
                int x = tile % columns * 8 + (row % 2 == 0 ? column : 7 - column), y = tile / columns * 8 + row;
                int argb = x < width && y < height ? image.getPixel(x, y) : Color.TRANSPARENT;
                int value = packedPixel(argb);
                pixels[index] = value;
                raw.write(value & 255); raw.write((value >> 8) & 255); raw.write(value >> 16);
            }
            ByteArrayOutputStream runs = new ByteArrayOutputStream();
            for (int at = 0; at < 64;) {
                int end = at + 1;
                while (end < 64 && pixels[end] == pixels[at]) end++;
                int value = pixels[at];
                runs.write(0x80 | end - at); runs.write(value & 255); runs.write((value >> 8) & 255); runs.write(value >> 16);
                at = end;
            }
            boolean uncompressed = runs.size() >= raw.size();
            byte[] block = (uncompressed ? raw : runs).toByteArray();
            int offset = directoryBytes + payload.size();
            require(offset < (1 << 22) && block.length > 0 && block.length <= 511, "Предел блока RGB565 Neo");
            put32(directory, tile * 4, offset | (long) block.length << 22 | (uncompressed ? 0x80000000L : 0));
            payload.write(block, 0, block.length);
        }
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        encoded.write(new byte[]{1, 2, 0, 0}, 0, 4);
        byte[] size = new byte[4]; put32(size, 0, directory.length + payload.size());
        encoded.write(size, 0, 4); encoded.write(directory, 0, directory.length);
        byte[] body = payload.toByteArray(); encoded.write(body, 0, body.length);
        byte[] result = encoded.toByteArray();
        verifyPixels(image, decode(result, 0, width, height));
        return result;
    }

    private static Bitmap decode(byte[] data, int offset, int width, int height) throws IOException {
        require(width > 0 && width <= SIZE && height > 0 && height <= SIZE && offset >= 0 && offset <= data.length - 8,
                "Границы ресурса RGB565 Neo");
        require(data[offset] == 1 && data[offset + 1] == 2 && data[offset + 2] == 0 && data[offset + 3] == 0,
                "Заголовок ресурса RGB565 Neo");
        long bodyLength = u32(data, offset + 4);
        int base = offset + 8, columns = (width + 7) / 8, rows = (height + 7) / 8, directoryBytes = columns * rows * 4;
        require(bodyLength >= directoryBytes && bodyLength <= data.length - base, "Длина ресурса RGB565 Neo");
        int[] output = new int[width * height];
        for (int tile = 0; tile < columns * rows; tile++) {
            long entry = u32(data, base + tile * 4);
            int start = (int) (entry & 0x3fffff), length = (int) ((entry >> 22) & 0x1ff);
            require(start >= directoryBytes && length > 0 && start + (long) length <= bodyLength, "Блок вне ресурса RGB565 Neo");
            int at = base + start, end = at + length, count = 0;
            int[] pixels = new int[64];
            if ((entry & 0x80000000L) != 0) {
                require(length == 192, "Длина несжатого блока RGB565 Neo");
                while (at < end) { pixels[count++] = pixel(data, at); at += 3; }
            } else {
                while (at < end) {
                    int instruction = data[at++] & 255, run = instruction & 0x7f;
                    require(run > 0 && run <= 64 - count, "Серия RGB565 Neo");
                    if ((instruction & 0x80) != 0) {
                        require(at <= end - 3, "Усечённая серия RGB565 Neo");
                        int color = pixel(data, at); at += 3;
                        Arrays.fill(pixels, count, count + run, color); count += run;
                    } else {
                        require(run * 3 <= end - at, "Усечённые пиксели RGB565 Neo");
                        for (int i = 0; i < run; i++) { pixels[count++] = pixel(data, at); at += 3; }
                    }
                }
            }
            require(count == 64 && at == end, "Размер плитки RGB565 Neo");
            for (int index = 0; index < 64; index++) {
                int row = index / 8, column = index % 8;
                int x = tile % columns * 8 + (row % 2 == 0 ? column : 7 - column), y = tile / columns * 8 + row;
                if (x < width && y < height) output[y * width + x] = pixels[index];
            }
        }
        return Bitmap.createBitmap(output, width, height, Bitmap.Config.ARGB_8888);
    }

    private static int packedPixel(int argb) {
        // The donor stores RGB565 with a third alpha byte. Opaque and fully
        // transparent samples avoid premultiplied color drift in the preview.
        if (Color.alpha(argb) < 128) return 0;
        return 0xff0000 | (Color.red(argb) >> 3) << 11 | (Color.green(argb) >> 2) << 5 | Color.blue(argb) >> 3;
    }
    private static int pixel(byte[] data, int at) {
        return unpackedPixel(u16(data, at) | (data[at + 2] & 255) << 16);
    }
    private static int unpackedPixel(int value) {
        return (value >> 16) == 0 ? Color.TRANSPARENT
                : Color.rgb(((value >> 11) & 31) * 255 / 31, ((value >> 5) & 63) * 255 / 63, (value & 31) * 255 / 31);
    }
    private static void verifyPixels(Bitmap source, Bitmap decoded) throws IOException {
        try {
            require(source.getWidth() == decoded.getWidth() && source.getHeight() == decoded.getHeight(), "Размер после декодирования Neo");
            for (int y = 0; y < source.getHeight(); y++) for (int x = 0; x < source.getWidth(); x++) {
                int expected = unpackedPixel(packedPixel(source.getPixel(x,y)));
                require(expected == decoded.getPixel(x, y), "Пиксели после кодирования Neo отличаются");
            }
        } finally { decoded.recycle(); }
    }
    private static int u16(byte[] data, int at) { return (data[at] & 255) | (data[at + 1] & 255) << 8; }
    private static long u32(byte[] data, int at) { return u16(data, at) | (long) u16(data, at + 2) << 16; }
    private static void put16(byte[] data, int at, int value) { data[at] = (byte) value; data[at + 1] = (byte) (value >> 8); }
    private static void put32(byte[] data, int at, long value) { put16(data, at, (int) value); put16(data, at + 2, (int) (value >> 16)); }
    private static void require(boolean condition, String message) throws IOException { if (!condition) throw new IOException(message); }
    private NeoProjectCompiler() {}
}
