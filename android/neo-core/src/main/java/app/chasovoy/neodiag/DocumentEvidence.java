package app.chasovoy.neodiag;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.UUID;

final class DocumentEvidence {
    static final String MIME_JSON = "application/json";
    private static final String REPORT_DIRECTORY = "neo-reports";

    static String fileName() {
        return "neo-report-" + Instant.now().toString().substring(0, 10) + ".json";
    }

    static Intent share(Context context, byte[] json) throws IOException {
        File directory = new File(context.getCacheDir(), REPORT_DIRECTORY);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Cannot create report directory");
        }
        File destination = new File(directory, "neo-report-" + UUID.randomUUID() + ".json");
        File pending = File.createTempFile("neo-report-", ".part", context.getCacheDir());
        try {
            try (FileOutputStream output = new FileOutputStream(pending)) {
                output.write(json);
                output.getFD().sync();
            }
            Files.move(pending.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending.toPath());
        }
        Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".reports", destination, fileName());
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(MIME_JSON);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.setClipData(ClipData.newUri(context.getContentResolver(), fileName(), uri));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(send, context.getString(R.string.share_report));
    }

    static void write(ContentResolver resolver, Uri uri, byte[] json, CancellationSignal cancellation) throws IOException {
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(uri, "wt", cancellation);
        if (descriptor == null) {
            throw new IOException("File provider did not return a descriptor");
        }
        try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
            cancellation.throwIfCanceled();
            output.write(json);
        }
    }

    private DocumentEvidence() {}
}
