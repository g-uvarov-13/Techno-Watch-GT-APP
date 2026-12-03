package app.gtdial.lab;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local authoring only. No BLE/session dependency and no installation authorization. */
final class DialEditorController implements DialEditorView.Listener {
    static final int IMAGE_REQUEST=103;
    private final Activity activity;
    private final DialProjectRepository repository;
    private final Runnable galleryChanged;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private DialProject project;
    private String selectedId,pendingUri="";
    private boolean cropMode,busy,neoMode;
    private float panX,panY;
    private Bitmap source,background;
    private Dialog dialog;
    private DialEditorView canvas;
    private LinearLayout form,selectionControls,backgroundControls,reviewControls,fieldList;
    private TextView feedback;
    private Button cropToggle,saveButton;
    private final Button[] tabs=new Button[3];
    private int activePanel=1;
    private boolean fieldHelpExpanded,layersExpanded=true;
    private SeekBar zoom;
    private UiKit ui;

    DialEditorController(Activity activity,DialProjectRepository repository,Runnable galleryChanged) {
        this.activity=activity;this.repository=repository;this.galleryChanged=galleryChanged;
    }
    void restore(Bundle state,String theme) {
        ui=new UiKit(activity,theme);
        try {
            DialProjectRepository.Draft draft=repository.loadDraft();
            if(draft==null)return;
            project=draft.project;selectedId=draft.selectedId;cropMode=draft.cropMode;pendingUri=draft.pendingUri;
            activePanel=state==null?(cropMode?0:1):state.getInt("dialEditor.panel",cropMode?0:1);
            if(activePanel<0||activePanel>2)activePanel=1;cropMode=activePanel==0;
            // A disk draft is available to resume, but never opens itself on a cold start.
            if(state==null||!state.getBoolean("dialEditor.open",false)){galleryChanged.run();return;}
            show();loadSource();galleryChanged.run();
        }catch(Exception e){message(tx("Не удалось восстановить черновик: ")+e.getMessage());}
    }
    boolean deletionReady(){return !busy&&(dialog==null||!dialog.isShowing());}
    void discardDeletedProject(String id){
        if(project==null||!project.id.equals(id))return;
        project=null;selectedId=null;pendingUri="";canvas=null;
        if(dialog!=null){dialog.setOnDismissListener(null);dialog.dismiss();dialog=null;}
        recycleImages();
    }
    boolean hasDraft(){return project!=null;}
    boolean isOpen(){return dialog!=null&&dialog.isShowing();}
    void resume(String theme) {
        if(project==null)return;ui=new UiKit(activity,theme);show();
        if(source==null)loadSource();
    }
    void create(String theme) {
        if(project!=null){resume(theme);return;}
        ui=new UiKit(activity,theme);project=DialProject.blank();selectedId=null;activePanel=0;cropMode=true;pendingUri="";
        neoMode=new AppPreferences(activity).activeFamily()==WatchDiscovery.Family.NEO;
        if(neoMode)joinTime();
        checkpoint();show();
    }
    void edit(DialProjectRepository.Revision revision,String theme) {
        if(busy){message(tx("Дождитесь подготовки фотографии"));return;}
        if(project!=null) {
            new UiKit(activity,theme).dialogBuilder().setTitle(tx("Открыть сохранённый проект?"))
                .setMessage(tx("Текущий черновик будет заменён выбранной ревизией."))
                .setNegativeButton(tx("Продолжить черновик"),(d,w)->resume(theme))
                .setPositiveButton(tx("Открыть"),(d,w)->openRevision(revision,theme)).show();
        }else openRevision(revision,theme);
    }
    private void openRevision(DialProjectRepository.Revision revision,String theme) {
        ui=new UiKit(activity,theme);project=revision.project;selectedId=null;activePanel=1;cropMode=false;pendingUri="";
        recycleImages();checkpoint();show();loadSource();
    }
    private void show() {
        if(dialog!=null&&dialog.isShowing())return;
        neoMode=new AppPreferences(activity).activeFamily()==WatchDiscovery.Family.NEO;
        form=new LinearLayout(activity);form.setOrientation(LinearLayout.VERTICAL);form.setBackgroundColor(ui.surface);
        form.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));form.setFitsSystemWindows(false);
        LinearLayout header=new LinearLayout(activity);header.setGravity(Gravity.CENTER_VERTICAL);
        Button back=button("");ui.navigationIcon(back,true);back.setBackgroundColor(Color.TRANSPARENT);back.setTextSize(24);back.setPadding(0,0,0,0);back.setContentDescription(tx("Сохранить черновик и вернуться"));back.setOnClickListener(v->{checkpoint();dialog.dismiss();});
        header.addView(back,new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        TextView title=ui.label(tx("Редактор циферблата"),16,ui.text);title.setMaxLines(1);title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLayout=ui.weighted(1);titleLayout.setMargins(ui.dp(8),0,ui.dp(8),0);header.addView(title,titleLayout);
        saveButton=button(tx("Сохранить"));saveButton.setBackgroundColor(Color.TRANSPARENT);ui.buttonText(saveButton,ui.accentInk);saveButton.setPadding(ui.dp(8),0,ui.dp(8),0);saveButton.setMinWidth(0);saveButton.setMinimumWidth(0);
        saveButton.setOnClickListener(v->save());header.addView(saveButton,new LinearLayout.LayoutParams(-2,-2));form.addView(header);
        EditText name=new EditText(activity);name.setSingleLine(true);name.setHint(tx("Название циферблата"));
        name.setTextColor(ui.text);name.setHintTextColor(ui.muted);name.setContentDescription(tx("Название циферблата"));
        name.setText(project.name);name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(80)});ui.input(name);name.setTextSize(16);name.setPadding(ui.dp(12),0,ui.dp(12),0);
        LinearLayout.LayoutParams nameLayout=ui.fillWrap(12,12);nameLayout.height=ui.dp(48);form.addView(name,nameLayout);
        name.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                if(!busy){project=project.with(s.toString(),project.background,project.elements);checkpoint();}}
            public void afterTextChanged(Editable e){}
        });
        canvas=new DialEditorView(activity);canvas.listener(this);canvas.neoMode(neoMode);form.addView(canvas,new LinearLayout.LayoutParams(-1,0,.48f));
        TextView caption=label(tx("Предпросмотр с примерными значениями"));caption.setGravity(Gravity.CENTER);form.addView(caption);
        feedback=label("");feedback.setMaxLines(neoMode?4:2);feedback.setEllipsize(android.text.TextUtils.TruncateAt.END);form.addView(feedback);
        LinearLayout tabBar=new LinearLayout(activity);String[] tabNames={tx("Фон"),tx("Слои"),tx("Просмотр")};
        for(int i=0;i<3;i++){final int panel=i;tabs[i]=button(tabNames[i]);tabs[i].setOnClickListener(v->switchPanel(panel));tabBar.addView(tabs[i],ui.weighted(1));}
        form.addView(tabBar,ui.fillWrap(0,6));
        LinearLayout panels=new LinearLayout(activity);panels.setOrientation(LinearLayout.VERTICAL);
        backgroundControls=new LinearLayout(activity);backgroundControls.setOrientation(LinearLayout.VERTICAL);panels.addView(backgroundControls);
        if(neoMode)backgroundControls.addView(label(tx("Фотография необязательна. Без неё фон будет чёрным.")));
        Button choose=button(tx(project.background==null?"Добавить фотографию":"Заменить фотографию"));choose.setOnClickListener(v->choosePhoto());backgroundControls.addView(choose);
        Button template=button(tx("Затмение · готовая композиция"));template.setOnClickListener(v->{if(busy)return;
            if(project.background==null&&project.elements.isEmpty())prepareEclipse();
            else ui.dialogBuilder().setTitle(tx("Применить «Затмение»?")).setMessage(tx("Фон и расположение показателей в текущем черновике будут заменены готовой композицией."))
                .setNegativeButton(tx("Отмена"),null).setPositiveButton(tx("Применить"),(d,w)->prepareEclipse()).show();});backgroundControls.addView(template);
        cropToggle=button(tx("Перейти к показателям"));cropToggle.setOnClickListener(v->switchPanel(1));backgroundControls.addView(cropToggle);
        zoom=new SeekBar(activity);zoom.setMax(300);ui.progress(zoom);zoom.setContentDescription(tx("Увеличение фотографии от одного до четырёх раз"));
        zoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){checkpoint();}
            public void onProgressChanged(SeekBar bar,int progress,boolean fromUser){
                if(fromUser&&!busy&&project.background!=null){DialProject.Background b=project.background;
                    int size=Math.max(1,Math.round(Math.min(b.width,b.height)/(1+progress/100f)));
                    changeCrop(b.x+b.size/2f-size/2f,b.y+b.size/2f-size/2f,size);}}
        });backgroundControls.addView(zoom);
        Button center=button(tx("Обрезать по центру"));center.setOnClickListener(v->{if(busy||project.background==null)return;
            DialProject.Background b=project.background;int size=Math.min(b.width,b.height);
            changeCrop((b.width-size)/2f,(b.height-size)/2f,size);checkpoint();refresh();});backgroundControls.addView(center);
        selectionControls=new LinearLayout(activity);selectionControls.setOrientation(LinearLayout.VERTICAL);panels.addView(selectionControls);
        fieldList=new LinearLayout(activity);fieldList.setOrientation(LinearLayout.VERTICAL);panels.addView(fieldList);
        reviewControls=new LinearLayout(activity);reviewControls.setOrientation(LinearLayout.VERTICAL);panels.addView(reviewControls);
        reviewControls.addView(label(tx("Цвета и шрифт на часах могут отличаться от предпросмотра.")));
        ScrollView scroll=new ScrollView(activity);scroll.setFillViewport(true);scroll.addView(panels);form.addView(scroll,new LinearLayout.LayoutParams(-1,0,.52f));
        dialog=new Dialog(ui.dialogContext());dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);dialog.setContentView(form);
        dialog.setOnDismissListener(d->{checkpoint();dialog=null;canvas=null;if(!destroyed)galleryChanged.run();});
        dialog.setOnShowListener(d->{Window window=dialog.getWindow();if(window!=null){window.setLayout(-1,-1);
            window.setBackgroundDrawableResource(android.R.color.transparent);window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setStatusBarColor(ui.surface);window.setNavigationBarColor(ui.surface);}
            form.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
            refresh();setBusy(busy);});dialog.show();
    }
    private void switchPanel(int panel){if(busy)return;activePanel=panel;cropMode=panel==0;checkpoint();refresh();}
    private void prepareEclipse(){
        if(busy)return;setBusy(true);status(tx("Подготовка композиции…"));
        worker.execute(()->{Bitmap decoded=null;
            try{byte[] png;try(java.io.InputStream input=activity.getAssets().open("dial_editor/backgrounds/eclipse-v1.png")){png=DialImageNormalizer.read(input,DialImageNormalizer.MAX_BYTES);}
                if(!"5fd108accd4f553c161f8e1e1d6f75851663e2806c2b18c36527b81523f14d73".equals(DialImageNormalizer.hash(png)))throw new java.io.IOException(tx("Фон композиции повреждён"));
                DialImageNormalizer.Result image=new DialImageNormalizer.Result(png,1254,1254);repository.storeSource(image);decoded=repository.loadSource(image.background);
                int[][] positions={{135,59},{235,59},{162,101},{225,101},{294,119},{328,120},{108,326},{246,326},{326,326},{145,384},{245,384}};
                List<DialProject.Element> nodes=new ArrayList<>();for(int i=0;i<positions.length;i++){DialRuntimeProfile.Field f=DialRuntimeProfile.FIELDS.get(i);
                    if(neoMode&&!neoSupported(f.id))continue;
                    DialProject.Element node=new DialProject.Element(f.id,positions[i][0],positions[i][1],f.width,f.height,Color.WHITE);
                    if(neoMode&&"KCAL".equals(f.id))node=node.sized(19);
                    nodes.add(node);}
                DialProject composition=project.with(project.name,image.background,nodes);composition.validate(false);Bitmap loaded=decoded;decoded=null;
                main.post(()->{if(destroyed){loaded.recycle();return;}recycleImages();source=loaded;project=composition;pendingUri="";selectedId=null;activePanel=2;cropMode=false;
                    setBusy(false);checkpoint();renderBackground();refresh();});
            }catch(Exception|OutOfMemoryError error){main.post(()->{if(!destroyed){setBusy(false);message(error instanceof OutOfMemoryError?tx("Недостаточно памяти для композиции"):error.getMessage());}});}
            finally{if(decoded!=null)decoded.recycle();}
        });
    }
    private void choosePhoto() {
        if(busy)return;checkpoint();
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try{activity.startActivityForResult(intent,IMAGE_REQUEST);}catch(RuntimeException e){message(tx("Выбор фотографии недоступен"));}
    }
    void imageResult(Intent data) {
        if(project==null||data==null||data.getData()==null)return;
        Uri uri=data.getData();
        try {activity.getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}
        catch(SecurityException e){message(tx("Поставщик не сохраняет доступ: не закрывайте приложение до подготовки фотографии"));}
        pendingUri=uri.toString();checkpoint();preparePhoto(uri);
    }
    private void preparePhoto(Uri uri) {
        if(busy)return;setBusy(true);status(tx("Подготовка фотографии…"));
        worker.execute(()->{
            Bitmap decoded=null;
            try {
                DialImageNormalizer.Result normalized=DialImageNormalizer.normalize(activity.getContentResolver(),uri);
                if(destroyed)return;repository.storeSource(normalized);decoded=repository.loadSource(normalized.background);
                Bitmap loaded=decoded;decoded=null;
                main.post(()->{
                    if(destroyed){loaded.recycle();return;}
                    recycleImages();source=loaded;project=project.with(project.name,normalized.background,project.elements);
                    pendingUri="";setBusy(false);checkpoint();renderBackground();refresh();
                });
            }catch(Exception e){String error=e.getMessage();main.post(()->{if(destroyed)return;pendingUri="";setBusy(false);checkpoint();status(error);message(error);});}
            finally {if(decoded!=null)decoded.recycle();}
        });
    }
    private void loadSource() {
        if(busy)return;
        if(!pendingUri.isEmpty()){preparePhoto(Uri.parse(pendingUri));return;}
        if(project.background==null){refresh();return;}
        setBusy(true);DialProject.Background bg=project.background;
        worker.execute(()->{
            try {Bitmap loaded=repository.loadSource(bg);main.post(()->{if(destroyed){loaded.recycle();return;}
                recycleImages();source=loaded;setBusy(false);
                if(!pendingUri.isEmpty()){preparePhoto(Uri.parse(pendingUri));return;}
                renderBackground();refresh();});}
            catch(Exception e){main.post(()->{if(!destroyed){setBusy(false);
                if(!pendingUri.isEmpty()){preparePhoto(Uri.parse(pendingUri));return;}
                status(e.getMessage());message(e.getMessage());}});}
        });
    }
    private void addField() {
        if(busy)return;List<DialRuntimeProfile.Field> available=new ArrayList<>();
        for(DialRuntimeProfile.Field field:DialRuntimeProfile.FIELDS)
            if(element(field.id)==null&&(!neoMode||neoSupported(field.id)))available.add(field);
        boolean offerTime=!DialEditorGeometry.joinedTime(project);
        if(available.isEmpty()&&!offerTime){message(tx("Все показатели уже добавлены"));return;}
        String[] names=new String[available.size()+(offerTime?1:0)];
        if(offerTime)names[0]=tx("Часы + минуты · общий блок");
        for(int i=0;i<available.size();i++)names[i+(offerTime?1:0)]=fieldLabel(available.get(i));
        ui.dialogBuilder().setTitle(tx("Добавить показатель")).setItems(names,(d,index)->{
            if(offerTime&&index==0){joinTime();return;}
            DialRuntimeProfile.Field f=available.get(index-(offerTime?1:0));List<DialProject.Element> nodes=new ArrayList<>(project.elements);
            DialProject.Element node=new DialProject.Element(f.id,f.x,f.y,f.width,f.height,Color.WHITE);
            if(neoMode){
                DialProject.Element mate=element(pairedField(f.id));
                node=node.sized(mate==null?defaultNeoSize(f.id):mate.fontPixels);
                if(mate!=null)node=node.color(mate.argb);
                if(!DialEditorGeometry.valid(node))node=node.at((466-node.width)/2,(466-node.height)/2);
            }
            nodes.add(node);
            selectedId=f.id;cropMode=false;activePanel=1;project=project.with(project.name,project.background,nodes);checkpoint();refresh();
        }).show();
    }
    private void joinTime(){
        DialProject.Element hour=element("HOUR"),minute=element("MIN");int x=hour==null?174:hour.x,y=hour==null?163:hour.y;
        int color=hour==null?Color.WHITE:hour.argb;
        int font=hour==null?(neoMode?48:30):hour.fontPixels;
        DialProject.Element nextHour=new DialProject.Element("HOUR",x,y,55,47,color).sized(font);
        int width=nextHour.width*2+DialEditorGeometry.TIME_GAP;
        DialProject.Element box=new DialProject.Element("HOUR",x,y,width,nextHour.height,color,font);
        if(!DialEditorGeometry.valid(box)){x=(466-width)/2;y=neoMode?(466-nextHour.height)/2:163;}
        List<DialProject.Element> nodes=new ArrayList<>(project.elements);
        nodes.removeIf(e->DialEditorGeometry.timeNode(e.id));
        nodes.add(nextHour.at(x,y).withCaption(hour==null?"":hour.caption,hour==null?12:hour.captionPixels));
        nodes.add(new DialProject.Element("MIN",x+nextHour.width+DialEditorGeometry.TIME_GAP,y,55,47,color)
            .sized(font).withCaption(minute==null?"":minute.caption,minute==null?12:minute.captionPixels));
        project=project.with(project.name,project.background,nodes).withTimeColon(true);selectedId="HOUR";activePanel=1;cropMode=false;checkpoint();refresh();
    }
    private void splitTime(){
        DialProject.Element minute=element("MIN"),hour=element("HOUR");
        DialProject.Element separate=minute.at(minute.x+12,minute.y);
        if(!DialEditorGeometry.valid(separate))separate=minute.at(hour.x,hour.y+hour.height+8);
        if(!DialEditorGeometry.valid(separate)){
            DialProject.Element nextHour=hour.at(neoMode?(466-hour.width)/2:313,neoMode?120:163);
            separate=minute.at(neoMode?(466-minute.width)/2:313,neoMode?250:276);
            if(!DialEditorGeometry.valid(nextHour)||!DialEditorGeometry.valid(separate)){
                status(tx("Недостаточно места для разделения. Сначала уменьшите размер текста."));return;
            }
            replace(nextHour);
        }
        replace(separate);checkpoint();refresh();
    }
    @Override public void select(String id){if(busy)return;selectedId=DialEditorGeometry.timeNode(id)&&DialEditorGeometry.joinedTime(project)?"HOUR":id;activePanel=1;cropMode=false;checkpoint();refresh();}
    private DialProject.Element element(String id){for(DialProject.Element e:project.elements)if(e.id.equals(id))return e;return null;}
    @Override public void move(String id,int x,int y) {
        if(busy||element(id)==null)return;
        int[] snapped=DialEditorGeometry.snap(project,id,x,y);moveExact(id,snapped[0],snapped[1]);
    }
    private void moveExact(String id,int x,int y) {
        if(busy)return;DialProject.Element old=element(id);if(old==null)return;
        DialProject.Element box=DialEditorGeometry.bounds(project,id);
        if(!DialEditorGeometry.valid(box.at(box.x+x-old.x,box.y+y-old.y))){
            status(tx("Все четыре угла рамки должны оставаться внутри круга"));return;}
        boolean joined=DialEditorGeometry.timeNode(id)&&DialEditorGeometry.joinedTime(project);
        if(joined){DialProject.Element mate=element("HOUR".equals(id)?"MIN":"HOUR");replace(mate.at(mate.x+x-old.x,mate.y+y-old.y));}
        replace(old.at(x,y));refreshCanvas();updateFeedback();
    }
    private void replace(DialProject.Element changed) {
        List<DialProject.Element> nodes=new ArrayList<>(project.elements);
        for(int i=0;i<nodes.size();i++)if(nodes.get(i).id.equals(changed.id)){nodes.set(i,changed);break;}
        project=project.with(project.name,project.background,nodes);
    }
    @Override public void pan(float dx,float dy) {
        if(busy||project.background==null)return;
        DialProject.Background b=project.background;panX-=dx*b.size/466f;panY-=dy*b.size/466f;
        changeCrop(panX,panY,b.size);refreshCanvas();
    }
    private void changeCrop(float x,float y,int size) {
        DialProject.Background b=project.background;
        panX=Math.max(0,Math.min(b.width-size,x));panY=Math.max(0,Math.min(b.height-size,y));
        project=project.with(project.name,b.crop(Math.round(panX),Math.round(panY),size),project.elements);
        renderBackground();refreshCanvas();
    }
    @Override public void gestureFinished(){checkpoint();refresh();}
    private void renderBackground() {
        Bitmap rendered=DialImageNormalizer.renderBackground(source,project.background);
        try{Bitmap quantized=Gt01PgfCodec.quantizedPreview(rendered);Bitmap old=background;background=quantized;
            if(old!=null)old.recycle();}
        catch(java.io.IOException e){status(e.getMessage());}
        finally{rendered.recycle();}
    }
    private void refreshCanvas(){if(canvas!=null){canvas.presentation(activePanel!=2,ui.surface);canvas.bind(project,background,selectedId,cropMode);}}
    private void refresh() {
        if(dialog==null||canvas==null)return;
        if("MIN".equals(selectedId)&&DialEditorGeometry.joinedTime(project))selectedId="HOUR";
        saveButton.setEnabled(canSave());
        backgroundControls.setVisibility(activePanel==0?View.VISIBLE:View.GONE);
        fieldList.setVisibility(activePanel==1?View.VISIBLE:View.GONE);
        selectionControls.setVisibility(activePanel==1?View.VISIBLE:View.GONE);
        reviewControls.setVisibility(activePanel==2?View.VISIBLE:View.GONE);
        for(int i=0;i<3;i++)styleTab(tabs[i],i==activePanel);
        zoom.setEnabled(project.background!=null&&!busy&&cropMode);
        if(project.background!=null){DialProject.Background b=project.background;
            zoom.setProgress(Math.max(0,Math.min(300,Math.round((Math.min(b.width,b.height)/(float)b.size-1)*100))));
            panX=b.x;panY=b.y;}
        fieldList.removeAllViews();
        Button layerToggle=button(tx(layersExpanded?"Свернуть список слоёв":"Показать список слоёв"));
        layerToggle.setOnClickListener(v->{layersExpanded=!layersExpanded;refresh();});
        fieldList.addView(layerToggle,ui.fillWrap(0,4));
        android.widget.CheckBox analog=new android.widget.CheckBox(ui.dialogContext());
        analog.setText(tx("Аналоговые стрелки"));analog.setTextColor(ui.text);
        analog.setMinHeight(ui.dp(48));analog.setChecked(project.analogClock);
        analog.setEnabled(!busy);
        analog.setOnCheckedChangeListener((view,checked)->{project=project.withAnalogClock(checked);checkpoint();refresh();});
        fieldList.addView(analog);
        if(project.analogClock){
            Button appearance=button(tx("Цвета аналогового циферблата"));
            appearance.setOnClickListener(v->chooseAnalogPart());
            fieldList.addView(appearance,ui.fillWrap(0,8));
        }
        if(layersExpanded){
            Button help=button(tx("Как перемещать показатели"));
            help.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);help.setBackgroundColor(Color.TRANSPARENT);
            ui.buttonText(help,ui.muted);help.setOnClickListener(v->{fieldHelpExpanded=!fieldHelpExpanded;refresh();});fieldList.addView(help);
            if(fieldHelpExpanded)fieldList.addView(label(tx("Выберите показатель на циферблате или в списке. При перемещении рамки выравниваются по соседним краям и центрам. Секунды добавляются отдельно.")));
            LinearLayout fieldRow=null;int index=0;
            for(DialProject.Element node:project.elements){
                if("MIN".equals(node.id)&&DialEditorGeometry.joinedTime(project))continue;
                if(index%2==0){
                    fieldRow=new LinearLayout(activity);
                    fieldRow.setBaselineAligned(false);
                    fieldList.addView(fieldRow,ui.fillWrap(0,8));
                }
                Button chip=button("HOUR".equals(node.id)&&DialEditorGeometry.joinedTime(project)?tx("Часы + минуты"):fieldLabel(DialRuntimeProfile.field(node.id)));styleField(chip,node.id,node.id.equals(selectedId));
                LinearLayout.LayoutParams tile=ui.weighted(1);tile.height=ui.dp(56);
                if(index%2==0)tile.rightMargin=ui.dp(4);else tile.leftMargin=ui.dp(4);
                chip.setOnClickListener(v->select(node.id));fieldRow.addView(chip,tile);index++;
            }
            if(index%2!=0)fieldRow.addView(new View(activity),ui.weighted(1));
        }
        Button add=button(tx("＋ Добавить показатель"));add.setOnClickListener(v->addField());fieldList.addView(add);
        selectionControls.removeAllViews();DialProject.Element selected=element(selectedId);
        if(selected!=null){
            DialRuntimeProfile.Field f=DialRuntimeProfile.field(selected.id);
            boolean joined=DialEditorGeometry.timeNode(selected.id)&&DialEditorGeometry.joinedTime(project);
            selectionControls.addView(ui.heading(tx("Свойства слоя")));
            selectionControls.addView(label(joined?tx("Часы + минуты"):fieldLabel(f)));
            if(joined){
                android.widget.CheckBox colon=new android.widget.CheckBox(ui.dialogContext());
                colon.setText(tx("Двоеточие между часами и минутами"));colon.setTextColor(ui.text);
                colon.setMinHeight(ui.dp(48));colon.setChecked(project.timeColon);
                colon.setOnCheckedChangeListener((view,checked)->{project=project.withTimeColon(checked);checkpoint();refreshCanvas();});
                selectionControls.addView(colon,ui.fillWrap(0,8));
            }
            if(joined){Button split=button(tx("Разделить часы и минуты"));split.setOnClickListener(v->splitTime());selectionControls.addView(split,ui.fillWrap(0,8));}
            else if(DialEditorGeometry.timeNode(selected.id)){Button join=button(tx("Объединить часы и минуты"));join.setOnClickListener(v->joinTime());selectionControls.addView(join,ui.fillWrap(0,8));}
            Button position=button(tx("Положение: X ")+selected.x+" · Y "+selected.y+"");position.setOnClickListener(v->choosePosition(selected.id));selectionControls.addView(position,ui.fillWrap(0,8));
            Button color=button(tx("Цвет текста"));color.setCompoundDrawables(colorSwatch(selected.argb),null,null,null);color.setCompoundDrawablePadding(ui.dp(10));
            color.setOnClickListener(v->chooseColor(selected.id));selectionControls.addView(color,ui.fillWrap(0,8));
            Button caption=button(tx("Подпись к показателю"));caption.setOnClickListener(v->chooseCaption(selected));
            selectionControls.addView(caption,ui.fillWrap(0,8));
            if(!neoMode||neoSupported(selected.id)){
                Button size=button(tx("Размер текста, px")+" · "+selected.fontPixels);
                size.setOnClickListener(v->chooseSize(selected.id));selectionControls.addView(size,ui.fillWrap(0,8));
                if(neoMode&&element(pairedField(selected.id))!=null)
                    selectionControls.addView(label(tx("Цвет и размер связаны с показателем ")+fieldLabel(DialRuntimeProfile.field(pairedField(selected.id)))));
            }
            if(neoMode&&!neoSupported(selected.id))selectionControls.addView(label(tx("Этот показатель сохранится в проекте. Для подготовки Watch Neo удалите его.")));
            Button remove=button(tx("Убрать показатель"));remove.setOnClickListener(v->{List<DialProject.Element> nodes=new ArrayList<>(project.elements);
                nodes.removeIf(e->e.id.equals(selected.id)||(joined&&DialEditorGeometry.timeNode(e.id)));project=project.with(project.name,project.background,nodes);selectedId=null;checkpoint();refresh();});selectionControls.addView(remove,ui.fillWrap(0,8));
        }else selectionControls.setVisibility(View.GONE);
        refreshCanvas();updateFeedback();
    }
    private void choosePosition(String id){
        DialProject.Element selected=element(id);if(selected==null)return;
        LinearLayout row=new LinearLayout(activity);row.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
        EditText x=coordinate("X",selected.x),y=coordinate("Y",selected.y);row.addView(x,ui.weighted(1));row.addView(y,ui.weighted(1));
        AlertDialog position=ui.dialogBuilder().setTitle(tx("Положение в пикселях часов")).setView(ui.scrollForm(row)).setNegativeButton(tx("Отмена"),null).setPositiveButton(tx("Применить"),null).create();
        position.setOnShowListener(d->{ui.dialog(position);position.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{int px=Integer.parseInt(x.getText().toString()),py=Integer.parseInt(y.getText().toString());
                DialProject.Element current=element(id);if(current==null)return;
                if(px<0||py<0||px>466-current.width||py>466-current.height||!current.at(px,py).inCircle()){x.setError(tx("Рамка должна оставаться внутри круга"));return;}
                DialProject.Element box=DialEditorGeometry.bounds(project,id);
                if(!DialEditorGeometry.valid(box.at(box.x+px-current.x,box.y+py-current.y))){x.setError(tx("Весь блок должен оставаться внутри круга"));return;}
                moveExact(id,px,py);checkpoint();refresh();position.dismiss();
            }catch(NumberFormatException e){x.setError(tx("Введите целые X и Y"));}
        });});position.show();
    }
    private void chooseCaption(DialProject.Element selected){
        LinearLayout fields=new LinearLayout(activity);fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
        fields.addView(label(tx("До 32 символов, например «шаги», «км» или «пульс». Пустое поле убирает подпись.")));
        EditText input=new EditText(ui.dialogContext());input.setSingleLine(true);input.setText(selected.caption);
        input.setContentDescription(tx("Подпись к показателю"));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});fields.addView(input);
        TextView sizeLabel=label(tx("Размер подписи, px")+" · "+selected.captionPixels);fields.addView(sizeLabel);
        SeekBar captionSize=new SeekBar(activity);captionSize.setMax(28);captionSize.setProgress(selected.captionPixels-12);
        captionSize.setContentDescription(tx("Размер подписи, px"));ui.progress(captionSize);
        captionSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){}
            public void onProgressChanged(SeekBar bar,int progress,boolean fromUser){sizeLabel.setText(tx("Размер подписи, px")+" · "+(progress+12));}
        });fields.addView(captionSize,new LinearLayout.LayoutParams(-1,ui.dp(48)));
        TextView error=label("");fields.addView(error);
        AlertDialog captionDialog=ui.dialogBuilder().setTitle(tx("Подпись к показателю")).setView(ui.scrollForm(fields))
            .setNegativeButton(tx("Отмена"),null).setPositiveButton(tx("Применить"),null).create();
        captionDialog.setOnShowListener(d->{ui.dialog(captionDialog);captionDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            DialProject previous=project;
            try{
                replace(selected.withCaption(input.getText().toString().strip(),captionSize.getProgress()+12));
                DialCaptionRenderer.validate(project);
                checkpoint();refresh();captionDialog.dismiss();
            }catch(java.io.IOException|IllegalArgumentException invalid){
                project=previous;error.setText(tx(invalid.getMessage()));
            }
        });});captionDialog.show();
    }
    private EditText coordinate(String label,int value){EditText e=new EditText(activity);e.setTextColor(ui.text);e.setHintTextColor(ui.muted);ui.input(e);e.setHint(label);e.setContentDescription(label+tx(" в пикселях циферблата"));
        e.setSingleLine(true);e.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_SIGNED);e.setText(Integer.toString(value));return e;}
    private void chooseColor(String id) {
        DialProject.Element selected=element(id);if(selected==null)return;
        int[] palette={Color.WHITE,0xff32ff9a,0xffffb02e,0xff46e8ff,0xffff4c47,0xffd97bff,0xffff8fc4,0xff528cff,0xffb4ee52,Color.BLACK};
        String[] names={"Белый","Зелёный","Янтарный","Циан","Красный","Фиолетовый","Розовый","Синий","Лайм","Чёрный"};
        LinearLayout choices=new LinearLayout(activity);choices.setOrientation(LinearLayout.VERTICAL);
        choices.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
        if(neoMode&&element(pairedField(id))!=null)
            choices.addView(label(tx("Цвет также изменится у показателя ")+fieldLabel(DialRuntimeProfile.field(pairedField(id)))));
        AlertDialog colors=ui.dialogBuilder().setTitle(tx("Цвет текста")).setView(ui.scrollForm(choices)).setNegativeButton(tx("Отмена"),null).create();
        boolean included=false;
        for(int i=0;i<palette.length;i++){
            addColorChoice(choices,colors,id,palette[i],tx(names[i]),selected.argb==palette[i]);
            included|=selected.argb==palette[i];
        }
        if(!included)addColorChoice(choices,colors,id,selected.argb,tx("Текущий цвет проекта"),true);
        Button custom=button(tx("Свой цвет"));custom.setOnClickListener(v->{colors.dismiss();chooseCustomColor(id);});choices.addView(custom,ui.fillWrap(4,0));
        colors.show();ui.dialog(colors);
    }
    private android.graphics.drawable.Drawable colorSwatch(int color){
        android.graphics.drawable.GradientDrawable swatch=new android.graphics.drawable.GradientDrawable();
        swatch.setShape(android.graphics.drawable.GradientDrawable.OVAL);swatch.setColor(color);swatch.setStroke(ui.dp(1),ui.muted);
        swatch.setBounds(0,0,ui.dp(26),ui.dp(26));return swatch;
    }
    private void addColorChoice(LinearLayout parent,AlertDialog dialog,String id,int color,String name,boolean selected){
        Button choice=button(name+(selected?tx(" · выбран"):""));
        choice.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);choice.setCompoundDrawables(colorSwatch(color),null,null,null);
        choice.setCompoundDrawablePadding(ui.dp(12));choice.setSelected(selected);choice.setContentDescription(name+(selected?tx(" · выбран"):""));
        android.graphics.drawable.GradientDrawable border=new android.graphics.drawable.GradientDrawable();border.setColor(ui.panel);
        border.setCornerRadius(ui.dp(8));border.setStroke(ui.dp(selected?2:1),selected?ui.accent:ui.border);choice.setBackground(border);
        LinearLayout.LayoutParams layout=ui.fillWrap(0,6);layout.height=ui.dp(48);parent.addView(choice,layout);
        choice.setOnClickListener(v->{
            applyColor(id,color);dialog.dismiss();
        });
    }
    private void applyColor(String id,int color){
        DialProject.Element current=element(id);if(current==null)return;
        String mateId=pairedField(id);
        if((neoMode||DialEditorGeometry.timeNode(id)&&DialEditorGeometry.joinedTime(project))&&element(mateId)!=null)replace(element(mateId).color(color));
        replace(current.color(color));checkpoint();refresh();
    }
    private void chooseCustomColor(String id){
        DialProject.Element selected=element(id);if(selected==null)return;
        String linked=neoMode&&element(pairedField(id))!=null
            ?tx("Цвет также изменится у показателя ")+fieldLabel(DialRuntimeProfile.field(pairedField(id))):null;
        chooseRgb(selected.argb,linked,color->applyColor(id,color));
    }
    private void chooseAnalogPart(){
        String[] names={tx("Часовая стрелка"),tx("Минутная стрелка"),tx("Секундная стрелка"),tx("Цифры 12, 3, 6, 9"),tx("Минутные деления")};
        ui.dialogBuilder().setTitle(tx("Цвета аналогового циферблата"))
            .setItems(names,(dialog,index)->{
                DialAnalogStyle.Part part=DialAnalogStyle.Part.values()[index];
                int color=project.analogStyle.color(part);
                ui.dialogBuilder().setTitle(names[index]).setItems(
                    new String[]{tx("Свой цвет"),tx(index<3?"Исходный цвет":"Скрыть")},(d,mode)->{
                        if(mode==0)chooseRgb(color==0?Color.WHITE:color,null,value->applyAnalogColor(part,value));
                        else applyAnalogColor(part,0);
                    }).setNegativeButton(tx("Отмена"),null).show();
            }).setNegativeButton(tx("Отмена"),null).show();
    }
    private void applyAnalogColor(DialAnalogStyle.Part part,int color){
        project=project.withAnalogStyle(project.analogStyle.withColor(part,color));checkpoint();refresh();
    }
    private void chooseRgb(int initial,String linked,java.util.function.IntConsumer apply){
        int[] channels={Color.red(initial),Color.green(initial),Color.blue(initial)};
        String[] names={tx("Красный"),tx("Зелёный"),tx("Синий")};
        LinearLayout form=new LinearLayout(activity);form.setOrientation(LinearLayout.VERTICAL);form.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
        TextView sample=ui.label(tx("Свой цвет"),16,ui.text);sample.setCompoundDrawablePadding(ui.dp(12));form.addView(sample);
        Runnable repaint=()->sample.setCompoundDrawables(colorSwatch(Color.rgb(channels[0],channels[1],channels[2])),null,null,null);repaint.run();
        if(linked!=null)form.addView(label(linked));
        for(int i=0;i<channels.length;i++){
            final int channel=i;TextView value=label(names[i]+" · "+channels[i]);form.addView(value);
            SeekBar slider=new SeekBar(activity);slider.setMax(255);slider.setProgress(channels[i]);ui.progress(slider);slider.setContentDescription(names[i]);
            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                public void onStartTrackingTouch(SeekBar bar){}public void onStopTrackingTouch(SeekBar bar){}
                public void onProgressChanged(SeekBar bar,int progress,boolean fromUser){channels[channel]=progress;value.setText(names[channel]+" · "+progress);repaint.run();}
            });
            form.addView(slider,new LinearLayout.LayoutParams(-1,ui.dp(48)));
        }
        AlertDialog colors=ui.dialogBuilder().setTitle(tx("Свой цвет")).setView(ui.scrollForm(form)).setNegativeButton(tx("Отмена"),null)
            .setPositiveButton(tx("Применить"),(d,w)->apply.accept(Color.rgb(channels[0],channels[1],channels[2]))).create();colors.show();ui.dialog(colors);
    }
    private static boolean neoSupported(String id){
        return "HOUR".equals(id)||"MIN".equals(id)||"TIME_S".equals(id)||"STEPS".equals(id)
            ||"KCAL".equals(id)||"HEART".equals(id)||"DISTAN".equals(id)
            ||"TIME_M_D".equals(id)||"TIME_W".equals(id)||"BATTERY".equals(id);
    }
    private static String pairedField(String id){
        if("HOUR".equals(id))return "MIN";if("MIN".equals(id))return "HOUR";
        if("HEART".equals(id))return "KCAL";if("KCAL".equals(id))return "HEART";return null;
    }
    private static int defaultNeoSize(String id){return DialEditorGeometry.timeNode(id)?48:"TIME_S".equals(id)?24:26;}
    private void chooseSize(String id){
        DialProject.Element selected=element(id);if(selected==null)return;
        LinearLayout form=new LinearLayout(activity);form.setOrientation(LinearLayout.VERTICAL);form.setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8));
        TextView value=label("");form.addView(value);
        SeekBar size=new SeekBar(activity);size.setMax(52);size.setProgress(selected.fontPixels-12);ui.progress(size);
        size.setContentDescription(tx("Размер текста от 12 до 64 пикселей"));form.addView(size,new LinearLayout.LayoutParams(-1,ui.dp(48)));
        value.setText(tx("Размер текста, px")+" · "+selected.fontPixels);
        if(neoMode&&element(pairedField(id))!=null)form.addView(label(tx("Размер также изменится у показателя ")+fieldLabel(DialRuntimeProfile.field(pairedField(id)))));
        size.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){}public void onStopTrackingTouch(SeekBar bar){}
            public void onProgressChanged(SeekBar bar,int progress,boolean fromUser){value.setText(tx("Размер текста, px")+" · "+(progress+12));}
        });
        TextView error=label("");form.addView(error);
        AlertDialog sizes=ui.dialogBuilder().setTitle(tx("Размер текста")).setView(form).setNegativeButton(tx("Отмена"),null).setPositiveButton(tx("Применить"),null).create();
        sizes.setOnShowListener(d->{ui.dialog(sizes);sizes.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if(!resizeField(id,size.getProgress()+12)){error.setText(tx("Рамка выходит за круг. Уменьшите размер или переместите показатель ближе к центру."));return;}
            checkpoint();refresh();sizes.dismiss();
        });});sizes.show();
    }
    private boolean resizeField(String id,int font){
        DialProject.Element selected=element(id);if(selected==null)return false;
        boolean joined=DialEditorGeometry.timeNode(id)&&DialEditorGeometry.joinedTime(project);
        List<DialProject.Element> nodes=new ArrayList<>(project.elements);
        if(joined){
            DialProject.Element old=DialEditorGeometry.bounds(project,id),hour=element("HOUR").sized(font),minute=element("MIN").sized(font);
            int total=hour.width+DialEditorGeometry.TIME_GAP+minute.width;
            int x=old.x+(old.width-total)/2,y=old.y+(old.height-hour.height)/2;
            hour=hour.at(x,y);minute=minute.at(x+hour.width+DialEditorGeometry.TIME_GAP,y);
            if(!DialEditorGeometry.valid(hour)||!DialEditorGeometry.valid(minute))return false;
            for(int i=0;i<nodes.size();i++){if("HOUR".equals(nodes.get(i).id))nodes.set(i,hour);else if("MIN".equals(nodes.get(i).id))nodes.set(i,minute);}
        }else{
            for(int i=0;i<nodes.size();i++){
                DialProject.Element old=nodes.get(i);
                if(!old.id.equals(id)&&!(neoMode&&old.id.equals(pairedField(id))))continue;
                DialProject.Element resized=old.sized(font);
                resized=resized.at(old.x+(old.width-resized.width)/2,old.y+(old.height-resized.height)/2);
                if(!DialEditorGeometry.valid(resized))return false;nodes.set(i,resized);
            }
        }
        project=project.with(project.name,project.background,nodes);return true;
    }
    private void updateFeedback(){
        try{DialCaptionRenderer.validate(project);}catch(java.io.IOException invalid){status(tx(invalid.getMessage()));return;}
        int overlaps=0;for(int i=0;i<project.elements.size();i++)for(int j=i+1;j<project.elements.size();j++)
            if(project.elements.get(i).overlaps(project.elements.get(j)))overlaps++;
        String preparation=neoMode?NeoProjectCompiler.incompatibility(project):null;
        if(preparation!=null&&(!project.elements.isEmpty()||project.analogClock)){status(tx(preparation));return;}
        status((project.background==null?tx(neoMode?"Чёрный фон. Фотография необязательна. ":"Выберите фотографию. "):"")+tx("Показателей: ")+project.elements.size()+tx(neoMode?" из 10. ":" из 11. ")
            +(overlaps>0?tx("Перекрытий: ")+overlaps+tx(". Оранжевые рамки перекрываются; порядок на часах не гарантирован."):""));
    }
    private boolean canSave(){return !busy&&project!=null&&(!project.elements.isEmpty()||project.analogClock)&&pendingUri.isEmpty()
        &&(neoMode&&project.background==null||source!=null&&project.background!=null);}
    private void save() {
        if(!canSave())return;
        try {project.validate(false);DialCaptionRenderer.validate(project);setBusy(true);status(tx("Сохранение ревизии…"));
            DialProject snapshot=project;boolean savedForNeo=neoMode;
            worker.execute(()->{
                Bitmap loaded=null,rendered=null,quantized=null,image=null;
                try {
                    DialProject savedProject=snapshot;
                    if(savedProject.background==null){
                        Bitmap black=Bitmap.createBitmap(466,466,Bitmap.Config.ARGB_8888);
                        byte[] png;
                        try{black.eraseColor(Color.BLACK);java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();
                            if(!black.compress(Bitmap.CompressFormat.PNG,100,output))throw new java.io.IOException(tx("Не удалось сохранить чёрный фон"));png=output.toByteArray();}
                        finally{black.recycle();}
                        DialImageNormalizer.Result normalized=new DialImageNormalizer.Result(png,466,466);
                        repository.storeSource(normalized);savedProject=savedProject.with(savedProject.name,normalized.background,savedProject.elements);
                    }
                    savedProject.validate(true);loaded=repository.loadSource(savedProject.background);
                    rendered=DialImageNormalizer.renderBackground(loaded,savedProject.background);
                    quantized=Gt01PgfCodec.quantizedPreview(rendered);image=DialEditorView.preview(savedProject,quantized,savedForNeo,true);
                    DialProjectRepository.Revision saved=repository.save(savedProject,image);
                    main.post(()->{if(destroyed)return;project=saved.project;setBusy(false);
                        try{repository.closeDraft();}catch(Exception e){message(e.getMessage());}
                        project=null;if(dialog!=null){dialog.setOnDismissListener(null);dialog.dismiss();dialog=null;}
                        recycleImages();galleryChanged.run();message(tx("Циферблат сохранён в вашей галерее."));});
                }catch(Exception|OutOfMemoryError e){main.post(()->{if(!destroyed){setBusy(false);status(e.getMessage());message(e.getMessage());}});}
                finally{if(image!=null)image.recycle();if(quantized!=null)quantized.recycle();if(rendered!=null)rendered.recycle();if(loaded!=null)loaded.recycle();}
            });
        }catch(Exception e){setBusy(false);message(e.getMessage());}
    }
    void checkpoint() {
        if(project==null||destroyed)return;
        try{repository.saveDraft(project,selectedId,cropMode,pendingUri);}catch(Exception e){status(tx("Черновик не сохранён: ")+e.getMessage());}
    }
    void saveState(Bundle state){checkpoint();state.putBoolean("dialEditor.open",dialog!=null&&dialog.isShowing());state.putInt("dialEditor.panel",activePanel);}
    void destroy() {
        checkpoint();destroyed=true;worker.shutdownNow();
        if(dialog!=null){dialog.setOnDismissListener(null);dialog.dismiss();dialog=null;}
        recycleImages();
    }
    private void recycleImages(){if(background!=null){background.recycle();background=null;}if(source!=null){source.recycle();source=null;}}
    private void setBusy(boolean value){busy=value;if(form!=null)enable(form,!value);
        if(saveButton!=null)saveButton.setEnabled(canSave());
        if(zoom!=null)zoom.setEnabled(!value&&cropMode&&project!=null&&project.background!=null);}
    private static void enable(View v,boolean enabled){v.setEnabled(enabled);if(v instanceof ViewGroup){ViewGroup group=(ViewGroup)v;
        for(int i=0;i<group.getChildCount();i++)enable(group.getChildAt(i),enabled);}}
    private TextView label(String text){TextView view=ui.label(text,13,ui.muted);view.setPadding(0,ui.dp(8),0,ui.dp(8));return view;}
    private void styleTab(Button tab,boolean selected){
        ui.buttonText(tab,selected?ui.text:ui.muted);tab.setSelected(selected);
        android.graphics.drawable.GradientDrawable line=new android.graphics.drawable.GradientDrawable();line.setColor(selected?ui.accent:ui.border);
        android.graphics.drawable.LayerDrawable background=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{line});
        background.setLayerHeight(0,ui.dp(selected?2:1));background.setLayerGravity(0,Gravity.BOTTOM);tab.setBackground(background);
    }
    private void styleField(Button tile,String id,boolean selected){
        android.graphics.drawable.GradientDrawable background=new android.graphics.drawable.GradientDrawable();
        background.setColor(selected?Color.rgb((Color.red(ui.panel)*9+Color.red(ui.accent))/10,(Color.green(ui.panel)*9+Color.green(ui.accent))/10,(Color.blue(ui.panel)*9+Color.blue(ui.accent))/10):ui.panel);
        background.setStroke(ui.dp(1),selected?ui.accent:ui.border);tile.setBackground(background);tile.setSelected(selected);
        tile.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);tile.setPadding(ui.dp(10),0,ui.dp(8),0);tile.setMaxLines(2);
        UiIcons.Kind icon=switch(id){
            case "TIME_M_D","TIME_W"->UiIcons.Kind.CALENDAR;
            case "HOUR","MIN","TIME_S","AM_PM"->UiIcons.Kind.WATCH;
            case "HEART"->UiIcons.Kind.HEART;
            case "DISTAN","STEPS"->UiIcons.Kind.STEPS;
            case "KCAL"->UiIcons.Kind.FLAME;
            default->UiIcons.Kind.ACTIVITY;
        };
        android.graphics.drawable.Drawable glyph=UiIcons.drawable(icon,selected?ui.accent:ui.muted);
        glyph.setBounds(0,0,ui.dp(18),ui.dp(18));
        tile.setCompoundDrawablesRelative(glyph,null,null,null);tile.setCompoundDrawablePadding(ui.dp(8));
    }
    private String fieldLabel(DialRuntimeProfile.Field field){return "HOUR".equals(field.id)?tx("Часы (HH)"):tx(field.label);}
    private String tx(String text){return UiText.choose("en".equals(new AppPreferences(activity).language()),text);}
    private Button button(String text){Button button=ui.action(text,false,()->{});ui.buttonText(button,ui.text);ui.outline(button);return button;}
    private void status(String text){if(feedback!=null)feedback.setText(text==null?tx("Не удалось выполнить действие"):text);}
    private void message(String text){if(!destroyed)Toast.makeText(activity,text==null?tx("Не удалось выполнить действие"):text,Toast.LENGTH_LONG).show();}
}
