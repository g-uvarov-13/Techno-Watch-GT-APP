package app.gtdial.lab;

import android.content.Context;
import app.chasovoy.neodiag.NeoOrdinaryDialPackage;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** Main catalog for the known Neo BIN family; the manifest itself is a compiled write allow-list. */
final class NeoDialRepository {
    private static final String CATALOG_SHA256 = "1f1e73b8fcc23c595d5088c3ba3983d945da6c62b009685c66bced8a43495c97";
    static final class Item {
        final String id, name, defaultPaletteId;
        final String[] displayFields;
        final boolean frameCycle;
        final List<NeoOrdinaryDialPackage> variants;
        final java.util.Map<String,String> paletteNames;
        final java.util.Map<String,Integer> paletteColors;
        Item(String id, String name, String defaultPaletteId, String[] displayFields, boolean frameCycle,
                List<NeoOrdinaryDialPackage> variants, java.util.Map<String,String> paletteNames, java.util.Map<String,Integer> paletteColors) {
            this.id=id; this.name=name; this.defaultPaletteId=defaultPaletteId;
            this.displayFields=displayFields; this.frameCycle=frameCycle;
            this.variants=Collections.unmodifiableList(variants);this.paletteNames=Collections.unmodifiableMap(paletteNames);
            this.paletteColors=Collections.unmodifiableMap(paletteColors);
        }
        NeoOrdinaryDialPackage variant(String paletteId) {
            for(NeoOrdinaryDialPackage variant:variants)if(variant.paletteId.equals(paletteId))return variant;
            return variants.get(0);
        }
    }
    private final List<Item> items;
    NeoDialRepository(Context context) throws IOException {
        byte[] bytes=asset(context,"neo_dials/catalog.json",65536);
        if(!CATALOG_SHA256.equals(sha256(bytes)))throw new IOException("Neo catalog integrity mismatch");
        try {
            JSONObject root=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
            if(root.getInt("schemaVersion")!=1 || !NeoOrdinaryDialPackage.FAMILY.equals(root.getString("family"))
                    || root.getInt("template")!=146 || root.getInt("fileApi")!=35 || root.getInt("fileFeature")!=1
                    || root.getInt("width")!=466 || root.getInt("height")!=466)throw new IOException("Neo catalog family mismatch");
            JSONArray source=root.getJSONArray("items");
            if(source.length()<1 || source.length()>32)throw new IOException("Neo catalog size");
            ArrayList<Item> parsed=new ArrayList<>(); HashSet<String> ids=new HashSet<>(),keys=new HashSet<>();
            for(int i=0;i<source.length();i++) {
                JSONObject item=source.getJSONObject(i); String id=item.getString("id"),name=item.getString("name"),def=item.getString("defaultPaletteId");
                if(!ids.add(id))throw new IOException("Duplicate Neo id");
                JSONArray raw=item.getJSONArray("variants"), fields=item.getJSONArray("displayFields");
                if(raw.length()<1 || raw.length()>6 || fields.length()>16)throw new IOException("Neo variant limit");
                ArrayList<NeoOrdinaryDialPackage> variants=new ArrayList<>();java.util.Map<String,String> paletteNames=new java.util.LinkedHashMap<>(); boolean hasDefault=false;
                java.util.Map<String,Integer> paletteColors=new java.util.LinkedHashMap<>();
                for(int x=0;x<raw.length();x++) {
                    JSONObject v=raw.getJSONObject(x); String palette=v.getString("paletteId"),bin=v.getString("binAsset"),preview=v.getString("previewAsset");
                    if(!keys.add(id+"/"+palette) || !safePath(bin) || !safePath(preview))throw new IOException("Invalid Neo asset identity");
                    NeoOrdinaryDialPackage descriptor=new NeoOrdinaryDialPackage(id,palette,name,bin,preview,v.getInt("sizeBytes"),v.getString("sha256"));
                    String paletteName=v.getString("name");if(paletteName.isEmpty()||paletteName.length()>80)throw new IOException("Invalid Neo palette name");
                    paletteNames.put(palette,paletteName);variants.add(descriptor);
                    if(v.has("color"))paletteColors.put(palette,android.graphics.Color.parseColor(v.getString("color")));
                    if(def.equals(palette))hasDefault=true;
                }
                if(!hasDefault)throw new IOException("Missing Neo default palette");
                String[] display=new String[fields.length()];for(int x=0;x<display.length;x++)display[x]=fields.getString(x);
                boolean frameCycle="frameCycle".equals(item.optString("motion"))
                        ||(id.startsWith("neo-")&&!"neo-static".equals(id));
                parsed.add(new Item(id,name,def,display,frameCycle,variants,paletteNames,paletteColors));
            }
            items=Collections.unmodifiableList(parsed);
        } catch(org.json.JSONException|IllegalArgumentException e) { throw new IOException("Invalid Neo catalog",e); }
    }
    List<Item> list(){return items;}
    NeoOrdinaryDialPackage resolve(String id,String paletteId)throws IOException {
        for(Item item:items)if(item.id.equals(id))for(NeoOrdinaryDialPackage variant:item.variants)
            if(variant.paletteId.equals(paletteId))return variant;
        throw new IOException("Neo package is not in the pinned catalog");
    }
    private static boolean safePath(String path){return path.startsWith("neo_dials/")&&path.matches("neo_dials/[a-zA-Z0-9_./-]+")&&!path.contains("..")&&!path.contains("//");}
    private static byte[] asset(Context context,String path,int maximum)throws IOException {
        try(InputStream in=context.getAssets().open(path);ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[4096];int n;while((n=in.read(buffer))!=-1){if(n>maximum-out.size())throw new IOException("Neo asset size limit");out.write(buffer,0,n);}return out.toByteArray();
        }
    }
    private static String sha256(byte[] bytes){try{StringBuilder out=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(bytes))out.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return out.toString();}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
}
