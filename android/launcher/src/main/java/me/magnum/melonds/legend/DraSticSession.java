package me.magnum.melonds.legend;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class DraSticSession {
    static final String ROM = "embedded_rom";
    static final String ROM_REVISION = "embedded_rom_revision";
    static final String SPEED = "embedded_speed";
    static final String AUTO_FAST_FORWARD = "embedded_auto_fast_forward";
    static final String ONLINE = "embedded_online";
    static final String CLOUD_ACCOUNT = "embedded_cloud_account";
    static final String CLOUD_BASELINE = "embedded_cloud_baseline";
    static final String CLOUD_CONTINUES = "embedded_cloud_continues";
    private final Context context;
    private final SharedPreferences preferences;

    DraSticSession(Context context) {
        this.context = context.getApplicationContext();
        preferences = context.getSharedPreferences("legend_drastic", Context.MODE_PRIVATE);
    }

    boolean hasPendingSave() { return preferences.contains("pending_save"); }

    static File dataDirectory(Context context) { return new File(context.getFilesDir(), "drastic-game"); }

    static File prepareSavestateDirectory(File data, String revision) throws IOException {
        if (revision == null || !revision.matches("[a-f0-9]{64}")) {
            throw new IOException("Không xác định được phiên bản ROM DraStic.");
        }
        File directory = new File(data, "state-slots/" + revision);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Không tạo được thư mục trạng thái DraStic.");
        }
        // The core also opens savestates directly by path, outside its Java path cache.
        File nativePath = new File(data, "savestates");
        File nextLink = new File(data, "savestates-next");
        try {
            if (nativePath.getCanonicalFile().equals(directory.getCanonicalFile())) return directory;
            if (nativePath.isDirectory() && OsConstants.S_ISDIR(Os.lstat(nativePath.getPath()).st_mode)) {
                File legacy = File.createTempFile("savestates-unversioned-", ".bak", data);
                if (!legacy.delete()) throw new IOException("Không chuẩn bị được thư mục sao lưu trạng thái cũ.");
                Os.rename(nativePath.getPath(), legacy.getPath());
            }
            nextLink.delete();
            Os.symlink(directory.getAbsolutePath(), nextLink.getPath());
            Os.rename(nextLink.getPath(), nativePath.getPath());
            return directory;
        } catch (ErrnoException failure) {
            throw new IOException("Không mở được thư mục trạng thái DraStic.", failure);
        }
    }

    Intent prepare(File source, File romDir, File backupDir, String speed, boolean autoFastForward) throws IOException {
        File data = dataDirectory(context);
        File dataBackup = new File(data, "backup");
        File scripts = new File(data, "scripts");
        File media = context.getExternalFilesDir(null);
        File romCache = new File(media == null ? context.getFilesDir() : media, "drastic");
        for (File dir : new File[]{dataBackup, scripts, romCache}) {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Không tạo được thư mục DraStic.");
        }

        byte[] digest = DraSticGameFiles.digest(source);
        String revision = DraSticGameFiles.hex(digest);
        String asset = "drastic/" + revision + "/socket-adapter";
        File target = new File(romCache, "legend.nds");
        File adapted;
        boolean online;
        try (InputStream patch = context.getAssets().open(asset + ".lbd")) {
            adapted = DraSticGameFiles.prepareRom(source, target, patch);
            installSocketScript(asset, data, scripts);
            online = true;
        } catch (FileNotFoundException missingPatch) {
            RemoteDraSticAdapter.Adapter remote = RemoteDraSticAdapter.load(context, source, digest);
            if (remote != null) {
                adapted = DraSticGameFiles.prepareRom(source, target, new ByteArrayInputStream(remote.getPatch()));
                installSocketScript("drastic/socket-mailbox", data, scripts, remote.getLuaPrefix());
                online = true;
            } else {
                adapted = DraSticGameFiles.stageUnadaptedRom(source, target, digest);
                online = false;
            }
        }

        File canonical = new File(romDir, source.getName().substring(0, source.getName().length() - 4) + ".sav");
        byte[] old = canonical.exists() ? DraSticGameFiles.readSave(new FileInputStream(canonical)) : null;
        File working = new File(dataBackup, "legend.sav");
        if (old == null) {
            if (working.exists() && !working.delete()) throw new IOException("Không dọn được save tạm DraStic.");
        } else {
            backup(backupDir, old, "before-drastic");
            DraSticGameFiles.writeSave(working, old);
        }
        String previousSave = old == null ? "" : DraSticGameFiles.hex(DraSticGameFiles.digest(old));
        CloudSave cloud = new CloudSave(context);
        CloudSave.Account account = CloudSave.Companion.eligible(source) ? cloud.account() : null;
        String cloudAccount = account == null ? null : account.getId();
        boolean continues = cloudAccount != null && cloud.canContinue(cloudAccount, previousSave);
        if (!preferences.edit().putString("pending_save", canonical.getName()).putString("pending_digest", previousSave)
                .putString("pending_cloud_account", cloudAccount).putBoolean("pending_cloud_continues", continues).commit()) {
            throw new IOException("Không thể lưu trạng thái phiên DraStic.");
        }
        return new Intent(context, DraSticEmbeddedActivity.class)
                .putExtra(ROM, adapted.getAbsolutePath())
                .putExtra(ROM_REVISION, revision)
                .putExtra(SPEED, speed)
                .putExtra(AUTO_FAST_FORWARD, autoFastForward)
                .putExtra(CLOUD_ACCOUNT, cloudAccount)
                .putExtra(CLOUD_BASELINE, previousSave)
                .putExtra(CLOUD_CONTINUES, continues)
                .putExtra(ONLINE, online);
    }

    private void installSocketScript(String asset, File data, File scripts) throws IOException {
        installSocketScript(asset, data, scripts, "");
    }

    private void installSocketScript(String asset, File data, File scripts, String prefix) throws IOException {
        try (InputStream input = context.getAssets().open(asset + ".lua");
             FileOutputStream lua = new FileOutputStream(new File(scripts, "legend.lua"))) {
            String path = data.getAbsolutePath().replace("\\", "\\\\").replace("\"", "\\\"");
            lua.write(("local embeddedRoot = \"" + path + "/\"\n").getBytes(StandardCharsets.UTF_8));
            lua.write(prefix.getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) lua.write(buffer, 0, count);
        }
    }

    void syncSave(File romDir, File backupDir) throws IOException {
        String name = preferences.getString("pending_save", null);
        if (name == null) return;
        String started = preferences.getString("pending_digest", "");
        File working = new File(dataDirectory(context), "backup/legend.sav");
        boolean conflict = false;
        if (working.length() != 0) {
            byte[] fresh;
            try {
                fresh = DraSticGameFiles.readSave(new FileInputStream(working));
            } catch (IOException malformed) {
                if (!backupDir.isDirectory() && !backupDir.mkdirs()) throw malformed;
                File recovery = File.createTempFile("drastic-recovery-", ".bak", backupDir);
                try (InputStream input = new FileInputStream(working); FileOutputStream output = new FileOutputStream(recovery)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                }
                clearPending();
                throw new IOException("Save DraStic chưa hợp lệ. Tệp đã được sao lưu và save chính vẫn dùng được.", malformed);
            }
            if (!started.equals(DraSticGameFiles.hex(DraSticGameFiles.digest(fresh)))) {
                File canonical = new File(romDir, name);
                byte[] current = canonical.exists() ? DraSticGameFiles.readSave(new FileInputStream(canonical)) : null;
                if (!Arrays.equals(current, fresh)) {
                    conflict = current != null && !started.equals(DraSticGameFiles.hex(DraSticGameFiles.digest(current)));
                    if (conflict) backup(backupDir, fresh, "drastic-conflict");
                    else DraSticGameFiles.writeSave(canonical, fresh);
                }
                String account = preferences.getString("pending_cloud_account", null);
                if (!conflict && account != null) {
                    try {
                        new CloudSave(context).queue(account, fresh, preferences.getBoolean("pending_cloud_continues", true));
                    } catch (Exception problem) {
                        Log.w("LegendCloudSave", "Canonical save kept after cloud queue error", problem);
                    }
                }
            }
        }
        clearPending();
        if (conflict) throw new IOException("Save đã thay đổi trong lúc chơi. Tiến trình mới được giữ trong bản sao lưu.");
    }

    private void clearPending() throws IOException {
        if (!preferences.edit().remove("pending_save").remove("pending_digest").remove("pending_cloud_account")
                .remove("pending_cloud_continues").commit()) {
            throw new IOException("Chưa đóng được phiên DraStic.");
        }
    }

    private static void backup(File dir, byte[] raw, String label) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Không thể tạo thư mục sao lưu.");
        String digest = DraSticGameFiles.hex(DraSticGameFiles.digest(raw));
        File snapshot = new File(dir, label + "-" + digest.substring(0, 16) + ".sav");
        if (!snapshot.exists()) DraSticGameFiles.writeSave(snapshot, raw);
    }
}
