package app.chasovoy.neodiag;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Builds the theme locally, without a GATT connection or an upload API. */
final class ThemePreparation {
    private static final int MAX_ASSET_BYTES = 1024 * 1024;

    interface MilestoneListener {
        void stage(String name, String status);
    }

    static JSONObject prepare(Context context, JSONObject geometry) {
        return prepare(context, geometry, (name, status) -> {});
    }

    static JSONObject prepare(Context context, JSONObject geometry, MilestoneListener milestones) {
        JSONObject result = new JSONObject();
        try {
            milestones.stage("theme_assets", "running");
            byte[] layout = asset(context, "layout.json");
            byte[] source = asset(context, "orbital.png");
            result.put("layout", new JSONObject(new String(layout, StandardCharsets.UTF_8)));
            result.put("layout_sha256", digest(layout));
            result.put("background_source_sha256", digest(source));
            milestones.stage("theme_assets", "ok");
            result.put("installable_package", false);
            result.put("physical_install_verified", false);
            result.put("remote_write_allowed", false);
            if (geometry == null || !"ok".equals(geometry.optString("status"))) {
                return result.put("status", "skipped").put("reason", "awaiting_watch_geometry");
            }
            int width = geometry.optInt("width_px");
            int height = geometry.optInt("height_px");
            int thumbWidth = geometry.optInt("thumb_width_px");
            int thumbHeight = geometry.optInt("thumb_height_px");
            int radius = geometry.optInt("corner_radius_px", -1);
            int thumbRadius = geometry.optInt("thumb_corner_radius_px", -1);
            if (!supportedDimensions(width, height, thumbWidth, thumbHeight, thumbRadius)
                    || !supportedRadius(width, height, radius)) {
                return result.put("status", "skipped").put("reason", "unsupported_render_dimensions");
            }
            milestones.stage("source_decode", "running");
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(source, 0, source.length, bounds);
            if (!supportedSize(bounds.outWidth, bounds.outHeight)) {
                return result.put("status", "error").put("reason", "background_decode_failed");
            }
            Bitmap bitmap = BitmapFactory.decodeByteArray(source, 0, source.length);
            if (bitmap == null) {
                return result.put("status", "error").put("reason", "background_decode_failed");
            }
            milestones.stage("source_decode", "ok");
            try {
                byte[] background = render(bitmap, width, height, radius, result, "background_png", milestones);
                byte[] thumbnail = render(bitmap, thumbWidth, thumbHeight, thumbRadius, result, "thumbnail_png", milestones);
                if (!UbgPhotoFile.fits(background.length, thumbnail.length)) {
                    return result.put("status", "skipped").put("reason", "watch_file_size_limit");
                }
                int photoId = 0x40000000 | (ByteBuffer.wrap(sha256(background)).getInt() & 0x3fffffff);
                milestones.stage("ubg_container", "running");
                byte[] file = UbgPhotoFile.build(background, thumbnail, photoId);
                milestones.stage("ubg_container", "ok");
                JSONObject watchFile = new JSONObject()
                        .put("format", "ubg_code_707_photo")
                        .put("photo_id", photoId)
                        .put("size_bytes", file.length)
                        .put("sha256", digest(file))
                        .put("crc16", UbgPhotoFile.transferCrc(file))
                        .put("container_crc16", UbgPhotoFile.containerCrc(file))
                        .put("base64", Base64.encodeToString(file, Base64.NO_WRAP));
                result.put("watch_file", watchFile);
                result.put("local_file_prepared", true);
            } finally {
                bitmap.recycle();
            }
            return result.put("status", "prepared").put("reason", "prepared_ubg_photo_file");
        } catch (IOException | JSONException | RuntimeException e) {
            milestones.stage("theme_preparation", "error");
            DiagnosticReport.put(result, "status", "error");
            DiagnosticReport.put(result, "reason", "local_preparation_failed");
            return result;
        }
    }

    static boolean supportedDimensions(int width, int height, int tw, int th, int radius) {
        return supportedSize(width, height) && tw > 0 && tw <= width && th > 0 && th <= height
                && supportedRadius(tw, th, radius);
    }

    private static boolean supportedSize(int width, int height) {
        return width > 0 && width <= Jieli707PhotoCodec.MAX_DIMENSION
                && height > 0 && height <= Jieli707PhotoCodec.MAX_DIMENSION;
    }

    private static boolean supportedRadius(int width, int height, int radius) {
        return radius >= 0 && radius <= 0xffff;
    }

    private static byte[] render(Bitmap source, int width, int height, int radius, JSONObject report, String name,
            MilestoneListener milestones)
            throws JSONException, IOException {
        milestones.stage(name + "_render", "running");
        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            BitmapShader shader = new BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix matrix = new Matrix();
            matrix.setScale((float) width / source.getWidth(), (float) height / source.getHeight());
            shader.setLocalMatrix(matrix);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            paint.setShader(shader);
            new Canvas(result).drawRoundRect(0, 0, width, height, radius, radius, paint);
            milestones.stage(name + "_render", "ok");
            milestones.stage(name + "_png", "running");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!result.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IOException("PNG encoding failed");
            }
            byte[] bytes = out.toByteArray();
            report.put(name, new JSONObject().put("width_px", width).put("height_px", height)
                    .put("size_bytes", bytes.length).put("sha256", digest(bytes))
                    .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)));
            milestones.stage(name + "_png", "ok");
            milestones.stage(name + "_707_encode", "running");
            int[] argb = new int[width * height];
            result.getPixels(argb, 0, width, 0, 0, width, height);
            byte[] encoded = Jieli707PhotoCodec.encode(width, height, argb);
            milestones.stage(name + "_707_encode", "ok");
            return encoded;
        } finally {
            result.recycle();
        }
    }

    private static byte[] asset(Context context, String name) throws IOException {
        try (InputStream input = context.getAssets().open("neo_theme/" + name);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = input.read(buffer)) != -1) {
                if (n > MAX_ASSET_BYTES - bytes.size()) {
                    throw new IOException("Theme asset exceeds size limit");
                }
                bytes.write(buffer, 0, n);
            }
            return bytes.toByteArray();
        }
    }

    private static String digest(byte[] bytes) {
        byte[] hash = sha256(bytes);
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            hex.append(Character.forDigit((value >>> 4) & 15, 16));
            hex.append(Character.forDigit(value & 15, 16));
        }
        return hex.toString();
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private ThemePreparation() {}
}
