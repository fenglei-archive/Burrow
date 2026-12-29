package org.securechat.mobile.core;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.util.Log;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import org.securechat.mobile.Diag;
import org.securechat.mobile.core.security.DatabaseEncryptionException;
import org.securechat.mobile.core.security.DatabaseKeyManager;
import org.securechat.mobile.core.security.DatabaseNativeLibrary;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * SQLCipher 数据库准备流程：原生库加载 → 取 Keystore 包装的口令 → 一次性迁移旧明文库
 * → 需要时在打开前备份加密库文件。
 *
 * <p>所有迁移写入 {@code burrow_community_enc.db.migrating} 临时库，逐表复制成功后
 * 才原子重命名为 {@code burrow_community_enc.db}。旧明文 {@code burrow_community.db}
 * 及其 -wal/-shm 在整个过程中保持原样，后续也不再被读取。</p>
 */
final class CommunityDatabaseBootstrap {
    private static final String TAG = "BurrowDb";
    static final String LEGACY_DB_NAME = "burrow_community.db";
    static final String ENCRYPTED_DB_NAME = "burrow_community_enc.db";
    private static final String MIGRATING_SUFFIX = ".migrating";
    private static final String WORK_SUFFIX = ".migrating-work.db";
    private static final String PREFS_NAME = "burrow_db_migration_v1";
    private static final String KEY_SCHEMA_SEEN = "schema_seen_version";
    private static final String KEY_MIGRATED = "legacy_migration_completed";
    private static final String KEY_CLEANUP_PENDING = "legacy_cleanup_pending";
    private static final Object LOCK = new Object();

    private CommunityDatabaseBootstrap() {}

    /** 在 SQLiteOpenHelper 构造前调用；成功返回 SQLCipher 口令。 */
    static byte[] prepare(Context context) {
        if (context == null) throw new IllegalArgumentException("context");
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        synchronized (LOCK) {
            DatabaseNativeLibrary.ensureLoaded();
            File dbFile = app.getDatabasePath(ENCRYPTED_DB_NAME);
            File dir = dbFile.getParentFile();
            if (dir == null) throw new DatabaseEncryptionException("数据库目录不可用");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new DatabaseEncryptionException("无法创建数据库目录");
            }
            File legacyFile = new File(dir, LEGACY_DB_NAME);
            boolean encryptedExists = dbFile.isFile() && dbFile.length() > 0;
            SharedPreferences prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            boolean migratedBefore = prefs.getBoolean(KEY_MIGRATED, false);
            byte[] passphrase = DatabaseKeyManager.getOrCreate(app, encryptedExists || migratedBefore);
            try {
                // 上次进程中断可能留下自建临时文件（迁移工作副本是明文），每次准备时清理。
                // 这里只清理固定临时名，不触碰旧明文库或正式加密库。
                cleanupTemporaryFiles(dir);
                if (encryptedExists) {
                    backupEncryptedIfUpgradeNeeded(prefs, dbFile);
                } else if (migratedBefore) {
                    Log.e(TAG, "encrypted database missing after completed migration; legacy backup kept");
                    throw new DatabaseEncryptionException(
                            "加密数据库文件缺失，但迁移标记显示已完成；旧明文备份保持原样，未重新读取");
                } else {
                    if (dbFile.exists() && dbFile.isFile() && dbFile.length() == 0) {
                        // 长度 0 的残留文件不含任何数据；清掉以便迁移结果能原子落盘。
                        deleteDatabaseFiles(dbFile);
                    }
                    if (legacyFile.isFile() && legacyFile.length() > 0) {
                        backupLegacyBeforeMigration(dir, legacyFile);
                        migrateLegacy(app, prefs, dir, legacyFile, dbFile, passphrase);
                    }
                }
                return passphrase;
            } catch (DatabaseEncryptionException e) {
                throw e;
            } catch (Throwable e) {
                Log.e(TAG, "database bootstrap failed: " + e.getClass().getSimpleName());
                safeDiag(app, "database bootstrap failed: " + e.getClass().getSimpleName());
                throw new DatabaseEncryptionException("数据库加密准备失败，旧明文库保持原样", e);
            }
        }
    }

    /** onOpen 时记录应用已使用过的 schema 版本，供下次打开前判断是否需要备份。 */
    static void markSchemaSeen(Context context) {
        try {
            Context app = context.getApplicationContext();
            if (app == null) app = context;
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putInt(KEY_SCHEMA_SEEN, CommunityDatabase.DB_VERSION).apply();
        } catch (Throwable e) {
            Log.w(TAG, "could not persist schema seen version: " + e.getClass().getSimpleName());
        }
    }

    /**
     * 加密库已经成功打开且迁移标记为完成时，清除旧明文库及其迁移前备份。
     * 这只在 SQLCipher 库正常打开后执行，避免迁移失败时误删唯一的旧数据。
     */
    static void cleanupLegacyPlaintext(Context context) {
        try {
            Context app = context.getApplicationContext();
            if (app == null) app = context;
            SharedPreferences prefs = app.getSharedPreferences(
                    PREFS_NAME, Context.MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_MIGRATED, false)) return;
            // 迁移后的第一次成功打开只登记清理意愿，下一次成功打开才删除明文旧库；
            // 这样加密库若跨进程启动失败，仍保留一次回滚机会。
            if (!prefs.getBoolean(KEY_CLEANUP_PENDING, false)) {
                prefs.edit().putBoolean(KEY_CLEANUP_PENDING, true).commit();
                return;
            }
            File dir = app.getDatabasePath(ENCRYPTED_DB_NAME).getParentFile();
            if (dir == null) return;
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                String name = f.getName();
                if (name.equals(LEGACY_DB_NAME) || name.startsWith(LEGACY_DB_NAME + "-")
                        || name.startsWith(LEGACY_DB_NAME + ".")) {
                    deleteQuietly(f);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "legacy plaintext cleanup failed: " + e.getClass().getSimpleName());
        }
    }

    private static void backupEncryptedIfUpgradeNeeded(SharedPreferences prefs, File dbFile) {
        int seen = prefs.getInt(KEY_SCHEMA_SEEN, 0);
        if (seen >= CommunityDatabase.DB_VERSION) return;
        String suffix = ".backup-pre-v" + CommunityDatabase.DB_VERSION + "-from-v" + seen
                + "-" + System.currentTimeMillis();
        File backup = new File(dbFile.getParentFile(), dbFile.getName() + suffix);
        boolean ok = copyFile(dbFile, backup);
        ok &= copyFile(new File(dbFile.getPath() + "-wal"), new File(backup.getPath() + "-wal"));
        ok &= copyFile(new File(dbFile.getPath() + "-shm"), new File(backup.getPath() + "-shm"));
        if (ok) {
            Log.i(TAG, "encrypted database files backed up before upgrade: " + backup.getName());
        } else {
            Log.w(TAG, "encrypted database backup incomplete before upgrade");
        }
    }

    private static void backupLegacyBeforeMigration(File dir, File legacyFile) {
        String suffix = ".pre-encryption-" + System.currentTimeMillis();
        File backup = new File(dir, LEGACY_DB_NAME + suffix);
        copyFile(legacyFile, backup);
        copyFile(new File(legacyFile.getPath() + "-wal"), new File(backup.getPath() + "-wal"));
        copyFile(new File(legacyFile.getPath() + "-shm"), new File(backup.getPath() + "-shm"));
        Log.i(TAG, "legacy plaintext database retained and copied to " + backup.getName());
    }

    private static void cleanupTemporaryFiles(File dir) {
        File work = new File(dir, LEGACY_DB_NAME + WORK_SUFFIX);
        File enc = new File(dir, ENCRYPTED_DB_NAME + MIGRATING_SUFFIX);
        deleteDatabaseFiles(work);
        deleteDatabaseFiles(enc);
    }

    private static void migrateLegacy(Context app, SharedPreferences prefs, File dir,
                                      File legacyFile, File target, byte[] passphrase) {
        File work = new File(dir, LEGACY_DB_NAME + WORK_SUFFIX);
        File temp = new File(dir, ENCRYPTED_DB_NAME + MIGRATING_SUFFIX);
        android.database.sqlite.SQLiteDatabase legacyDb = null;
        SQLiteDatabase enc = null;
        int tableCount = 0;
        long rowCount = 0;
        try {
            // 在副本上让 Android SQLite 恢复/检查旧 WAL，绝不改写旧库原件。
            copyFileOrThrow(legacyFile, work);
            copyIfExistsOrThrow(new File(legacyFile.getPath() + "-wal"), new File(work.getPath() + "-wal"));
            legacyDb = android.database.sqlite.SQLiteDatabase.openDatabase(
                    work.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE);

            deleteDatabaseFiles(temp);
            enc = SQLiteDatabase.openOrCreateDatabase(temp, passphrase, null, null, null);
            enc.beginTransaction();
            try {
                CommunityDatabase.createSchema(enc);
                for (String table : userTables(legacyDb)) {
                    List<String> common = commonColumns(legacyDb, enc, table);
                    if (common.isEmpty()) {
                        Log.w(TAG, "legacy table skipped (no common columns): " + table);
                        continue;
                    }
                    long expected = countRows(legacyDb, table);
                    long copied = copyTable(legacyDb, enc, table, common);
                    if (copied != expected) {
                        throw new DatabaseEncryptionException(
                                "旧库表复制行数不一致: " + table + " expected=" + expected + " copied=" + copied);
                    }
                    tableCount++;
                    rowCount += copied;
                }
                enc.setTransactionSuccessful();
            } finally {
                enc.endTransaction();
            }
            enc.setVersion(CommunityDatabase.DB_VERSION);
            enc.close();
            enc = null;

            if (!temp.isFile() || temp.length() <= 0) {
                throw new DatabaseEncryptionException("迁移生成的加密数据库为空");
            }
            if (target.exists()) {
                throw new DatabaseEncryptionException("目标加密数据库已存在，放弃覆盖");
            }
            if (!temp.renameTo(target)) {
                throw new DatabaseEncryptionException("无法将迁移后的加密数据库原子落盘");
            }
            prefs.edit().putBoolean(KEY_MIGRATED, true)
                    .putInt(KEY_SCHEMA_SEEN, CommunityDatabase.DB_VERSION).commit();
            Log.i(TAG, "legacy plaintext database migrated to SQLCipher: tables=" + tableCount
                    + ", rows=" + rowCount);
            safeDiag(app, "community db migrated to SQLCipher (tables=" + tableCount
                    + ", rows=" + rowCount + ")");
        } catch (Throwable e) {
            closeQuietly(enc);
            closeQuietly(legacyDb);
            deleteDatabaseFiles(temp);
            Log.e(TAG, "legacy migration failed: " + e.getClass().getSimpleName());
            safeDiag(app, "community db migration failed: " + e.getClass().getSimpleName());
            if (e instanceof DatabaseEncryptionException) throw (DatabaseEncryptionException) e;
            throw new DatabaseEncryptionException(
                    "旧明文库迁移到加密库失败，旧库保持原样，可在下次启动重试", e);
        } finally {
            closeQuietly(enc);
            closeQuietly(legacyDb);
            deleteDatabaseFiles(temp);
            deleteDatabaseFiles(work);
        }
    }

    private static List<String> userTables(android.database.sqlite.SQLiteDatabase db) {
        List<String> tables = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"
                        + " AND name <> 'android_metadata' ORDER BY name", null)) {
            while (c.moveToNext()) tables.add(c.getString(0));
        }
        return tables;
    }

    private static List<String> commonColumns(android.database.sqlite.SQLiteDatabase legacy,
                                              SQLiteDatabase enc, String table) {
        Set<String> legacyCols = columns(legacy, table);
        Set<String> encCols = columns(enc, table);
        List<String> common = new ArrayList<>();
        for (String col : legacyCols) {
            if (encCols.contains(col)) common.add(col);
        }
        return common;
    }

    private static Set<String> columns(android.database.sqlite.SQLiteDatabase db, String table) {
        Set<String> cols = new LinkedHashSet<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + quoteIdent(table) + ")", null)) {
            int nameIndex = c.getColumnIndexOrThrow("name");
            while (c.moveToNext()) cols.add(c.getString(nameIndex));
        }
        return cols;
    }

    private static Set<String> columns(SQLiteDatabase db, String table) {
        Set<String> cols = new LinkedHashSet<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + quoteIdent(table) + ")", null)) {
            int nameIndex = c.getColumnIndexOrThrow("name");
            while (c.moveToNext()) cols.add(c.getString(nameIndex));
        }
        return cols;
    }

    private static long countRows(android.database.sqlite.SQLiteDatabase db, String table) {
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + quoteIdent(table), null)) {
            return c.moveToFirst() ? c.getLong(0) : 0L;
        }
    }

    private static long copyTable(android.database.sqlite.SQLiteDatabase legacy, SQLiteDatabase enc,
                                  String table, List<String> columns) {
        StringBuilder colList = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) colList.append(',');
            colList.append(quoteIdent(columns.get(i)));
        }
        long copied = 0;
        try (Cursor c = legacy.rawQuery(
                "SELECT " + colList + " FROM " + quoteIdent(table), null)) {
            while (c.moveToNext()) {
                ContentValues values = new ContentValues(columns.size());
                for (int i = 0; i < columns.size(); i++) {
                    String column = columns.get(i);
                    switch (c.getType(i)) {
                        case Cursor.FIELD_TYPE_NULL:
                            values.putNull(column);
                            break;
                        case Cursor.FIELD_TYPE_INTEGER:
                            values.put(column, c.getLong(i));
                            break;
                        case Cursor.FIELD_TYPE_FLOAT:
                            values.put(column, c.getDouble(i));
                            break;
                        case Cursor.FIELD_TYPE_STRING:
                            values.put(column, c.getString(i));
                            break;
                        case Cursor.FIELD_TYPE_BLOB:
                            values.put(column, c.getBlob(i));
                            break;
                        default:
                            throw new DatabaseEncryptionException(
                                    "旧库列类型未知: " + table + "." + column);
                    }
                }
                long rowId = enc.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_ABORT);
                if (rowId == -1L) {
                    throw new DatabaseEncryptionException("旧库行复制失败: " + table);
                }
                copied++;
            }
        }
        return copied;
    }

    private static String quoteIdent(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static void deleteDatabaseFiles(File db) {
        if (db == null) return;
        deleteQuietly(db);
        deleteQuietly(new File(db.getPath() + "-journal"));
        deleteQuietly(new File(db.getPath() + "-wal"));
        deleteQuietly(new File(db.getPath() + "-shm"));
    }

    private static void deleteQuietly(File file) {
        if (file == null) return;
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "could not delete temporary file " + file.getName());
            }
        } catch (Throwable ignored) {}
    }

    private static void closeQuietly(android.database.sqlite.SQLiteDatabase db) {
        if (db == null) return;
        try { db.close(); } catch (Throwable ignored) {}
    }

    private static void closeQuietly(SQLiteDatabase db) {
        if (db == null) return;
        try { db.close(); } catch (Throwable ignored) {}
    }

    private static boolean copyFile(File source, File target) {
        if (source == null || !source.isFile()) return true;
        try {
            copyFileOrThrow(source, target);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "could not copy " + source.getName() + " to " + target.getName());
            return false;
        }
    }

    private static void copyIfExistsOrThrow(File source, File target) throws IOException {
        if (source != null && source.isFile()) copyFileOrThrow(source, target);
    }

    private static void copyFileOrThrow(File source, File target) throws IOException {
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
            out.flush();
        } catch (IOException e) {
            try { target.delete(); } catch (Throwable ignored) {}
            throw e;
        }
    }

    private static void safeDiag(Context app, String message) {
        try { Diag.log(app, message); } catch (Throwable ignored) {}
    }
}
