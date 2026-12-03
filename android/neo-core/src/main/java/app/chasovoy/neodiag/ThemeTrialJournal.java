package app.chasovoy.neodiag;

import android.content.Context;
import android.util.AtomicFile;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;

/** A single process-local lease protects the private atomic snapshot for the full trial or recovery. */
final class ThemeTrialJournal implements AutoCloseable {
    private static final String FILE_NAME = "neo-layout-trial.bin";
    private static boolean leased;

    private final AtomicFile file;
    private boolean open = true;

    static synchronized ThemeTrialJournal acquire(Context context) {
        if (leased) {
            return null;
        }
        ThemeTrialJournal journal = new ThemeTrialJournal(new File(context.getNoBackupFilesDir(), FILE_NAME));
        leased = true;
        return journal;
    }

    static boolean needsRecovery(Context context) {
        try (ThemeTrialJournal journal = acquire(context)) {
            return journal != null && journal.read() != null;
        } catch (IOException | IllegalArgumentException e) {
            return true;
        }
    }

    private ThemeTrialJournal(File destination) {
        file = new AtomicFile(destination);
    }

    ThemeLayoutTrial.Snapshot read() throws IOException {
        requireOpen();
        try (FileInputStream input = file.openRead()) {
            byte[] bytes = new byte[ThemeLayoutTrial.JOURNAL_BYTES];
            int filled = 0;
            while (filled < bytes.length) {
                int count = input.read(bytes, filled, bytes.length - filled);
                if (count <= 0) {
                    throw new EOFException("incomplete_layout_trial_journal");
                }
                filled += count;
            }
            if (input.read() != -1) {
                throw new IOException("oversize_layout_trial_journal");
            }
            return ThemeLayoutTrial.decodeJournal(bytes);
        } catch (FileNotFoundException e) {
            File base = file.getBaseFile();
            if (base.exists() || new File(base.getPath() + ".bak").exists()) {
                throw e;
            }
            return null;
        }
    }

    void prepare(ThemeLayoutTrial.Snapshot next) throws IOException {
        replace(null, next);
    }

    void verify(ThemeLayoutTrial.Snapshot expected) throws IOException {
        if (!Arrays.equals(ThemeLayoutTrial.encodeJournal(read()), ThemeLayoutTrial.encodeJournal(expected))) {
            throw new IOException("layout_trial_journal_changed");
        }
    }

    void complete(ThemeLayoutTrial.Snapshot expected) throws IOException {
        replace(expected, null);
    }

    private void replace(ThemeLayoutTrial.Snapshot expected, ThemeLayoutTrial.Snapshot next) throws IOException {
        verify(expected);
        FileOutputStream output = file.startWrite();
        try {
            output.write(ThemeLayoutTrial.encodeJournal(next));
            output.getFD().sync();
            file.finishWrite(output);
        } catch (IOException | RuntimeException e) {
            file.failWrite(output);
            throw e;
        }
        verify(next);
    }

    private void requireOpen() {
        if (!open) {
            throw new IllegalStateException("layout_trial_journal_closed");
        }
    }

    @Override
    public void close() {
        synchronized (ThemeTrialJournal.class) {
            if (open) {
                open = false;
                leased = false;
            }
        }
    }
}
