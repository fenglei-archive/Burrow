package org.securechat.mobile.core.importing;

import android.content.Context;

import org.securechat.mobile.Diag;
import org.securechat.mobile.core.CommunityDatabase;
import org.securechat.mobile.core.security.SecureJsonCrypto;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/** App 启动时在后台把旧 JSON 复制到新社区数据库；旧 JSON 仍保留，失败不会影响当前聊天。 */
public final class LegacyImportRunner {
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private LegacyImportRunner() {}

    public static void runOnceAsync(Context context, String selfId, String selfName) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        if (!RUNNING.compareAndSet(false, true)) return;
        SecureJsonCrypto.install(app);
        SecureJsonCrypto.encryptExistingState(app, app.getFilesDir());
        new Thread(() -> {
            CommunityDatabase db = null;
            try {
                db = new CommunityDatabase(app);
                if (LegacyImportWriter.isCompleted(db.getWritableDatabase())) return;
                LegacySnapshot snapshot = LegacyJsonReader.readSnapshot(
                        app.getFilesDir(), selfId == null ? "" : selfId,
                        selfName == null ? "" : selfName);
                LegacyImportWriter.Result result = LegacyImportWriter.importInto(
                        db, snapshot, selfId == null ? "" : selfId, selfId, System.currentTimeMillis());
                Diag.log(app, "legacy import " + (result.skipped ? "skipped" : result.summary()));
                writeSummary(app, result);
            } catch (Throwable e) {
                Diag.log(app, "legacy import failed: " + e);
            } finally {
                if (db != null) {
                    try { db.close(); } catch (Throwable ignored) {}
                }
                RUNNING.set(false);
            }
        }, "burrow-legacy-import").start();
    }

    private static void writeSummary(Context app, LegacyImportWriter.Result result) {
        try (FileOutputStream out = new FileOutputStream(
                new File(app.getFilesDir(), "legacy_import_summary.txt"), false)) {
            String text = (result.skipped ? "skipped\n" : "completed\n") + result.summary() + "\n";
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }
}
