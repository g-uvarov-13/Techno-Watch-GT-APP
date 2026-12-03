package app.chasovoy.neodiag;

import android.content.Context;
import java.io.IOException;

/** Immutable ordinary BIN identity. Local descriptors have no asset path. */
public final class NeoOrdinaryDialPackage {
    public static final String ORIGINAL_SHA256 = "3a5f283ea8189524303cb78da48cef12abd31c6f9006e60495903cca21ec4c5d";
    public static final String MODIFIED_SHA256 = "19b31881ecf66521fbec42f97d3e482616d1eb954627f9a1bc0a4565c9e3b821";
    public static final int TEMPLATE = 146, FILE_API = 35, FILE_FEATURE = 1, WIDTH = 466, HEIGHT = 466;
    public static final String FAMILY = "NEO";
    public final String id, paletteId, title, binAsset, previewAsset, sha256;
    public final int sizeBytes;
    public final boolean localProject;

    public NeoOrdinaryDialPackage(String id, String paletteId, String title, String binAsset,
            String previewAsset, int sizeBytes, String sha256) {
        this(id,paletteId,title,binAsset,previewAsset,sizeBytes,sha256,false);
    }

    public static NeoOrdinaryDialPackage localProject(String projectId,int revision,String title,int size,String sha256) {
        if(projectId==null||!projectId.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")||revision<1)
            throw new IllegalArgumentException("invalid_neo_project_identity");
        return new NeoOrdinaryDialPackage(projectId,"r"+revision,title,null,null,size,sha256,true);
    }

    public static int transferCrc(byte[] bytes) { return UbgPhotoFile.transferCrc(bytes); }

    private NeoOrdinaryDialPackage(String id, String paletteId, String title, String binAsset,
            String previewAsset, int sizeBytes, String sha256,boolean localProject) {
        if (id == null || !id.matches("[a-z0-9][a-z0-9_-]{0,63}")
                || paletteId == null || !paletteId.matches("[a-z0-9][a-z0-9_-]{0,63}")
                || title == null || title.isEmpty() || title.length() > 160
                || (!localProject&&(!safeAsset(binAsset)||!binAsset.endsWith(".bin")
                    || !safeAsset(previewAsset)||!previewAsset.endsWith(".png")))
                || sizeBytes < 1 || sizeBytes > 720896 || sha256 == null || !sha256.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("invalid_neo_package_descriptor");
        this.id = id; this.paletteId = paletteId; this.title = title; this.binAsset = binAsset;
        this.previewAsset = previewAsset; this.sizeBytes = sizeBytes; this.sha256 = sha256;
        this.localProject=localProject;
    }

    private static boolean safeAsset(String path) {
        return path != null && (path.startsWith("neo_dials/") || path.startsWith("neo_two_dials/"))
                && path.matches("[a-zA-Z0-9_./-]+") && !path.contains("..") && !path.contains("//");
    }

    public byte[] load(Context context) throws IOException {
        if(localProject)throw new IOException("local_neo_project_requires_private_store");
        byte[] bytes = NeoOrdinaryDialJournal.asset(context, binAsset, sizeBytes);
        if (bytes.length != sizeBytes || !sha256.equals(NeoPhotoTransfer.digest(bytes)))
            throw new IOException("pinned_asset_mismatch");
        return bytes;
    }

    public static NeoOrdinaryDialPackage original() {
        return new NeoOrdinaryDialPackage("speedpulse-original", "original", "SpeedPulse · оригинал",
                "neo_two_dials/speedpulse-original.bin", "neo_two_dials/preview.png", 364716, ORIGINAL_SHA256);
    }

    public static NeoOrdinaryDialPackage modified() {
        return new NeoOrdinaryDialPackage("speedpulse-man", "original", "SpeedPulse · человечек",
                "neo_two_dials/speedpulse-man-seconds-offline.bin", "neo_two_dials/preview.png", 364716, MODIFIED_SHA256);
    }
}
