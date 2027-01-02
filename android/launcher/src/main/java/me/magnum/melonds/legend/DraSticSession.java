package me.magnum.melonds.legend;

import static me.magnum.melonds.legend.TranslationKt.tr;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.net.Uri;
import me.magnum.melonds.common.romprocessors.NdsRomFileProcessor;
import me.magnum.melonds.common.uridelegates.StandardFileUriHandler;
import me.magnum.melonds.domain.model.rom.Rom;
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
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

final class DraSticSession {
    // One native engine per process. Never block the activity thread on GL shutdown.
    private static volatile Thread engine;

    // The game screens that exist now, and a game that was started but has no screen yet.
    // While there is one, its save belongs to it: copying it back would end the session too early.
    private static final Set<Object> openGames = Collections.newSetFromMap(new IdentityHashMap<>());
    private static boolean opening;

    static synchronized void gameOpening() { opening = true; }

    static synchronized void gameCreated(Object screen) { opening = false; openGames.add(screen); }

    static synchronized void gameDestroyed(Object screen) {
        openGames.remove(screen);
        DraSticSession.class.notifyAll();
    }

    /** The game gave its result back, so it is finishing. Android may destroy its screen much later. */
    static synchronized void gameReturned() {
        opening = false;
        openGames.clear();
        DraSticSession.class.notifyAll();
    }

    private static synchronized void awaitGameClosed() throws IOException {
        long end = System.nanoTime() + 8_000_000_000L;
        try {
            while (opening || !openGames.isEmpty()) {
                long left = (end - System.nanoTime()) / 1_000_000L;
                if (left <= 0) throw new IOException(tr("Game vẫn đang đóng. Vui lòng thử lại sau."));
                DraSticSession.class.wait(left);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(tr("Chờ lưu game bị gián đoạn."), interrupted);
        }
    }

    static synchronized void startEngine(Thread worker) throws IOException {
        if (engine != null && engine.isAlive()) throw new IOException(tr("Phiên chơi trước vẫn đang đóng."));
        engine = worker;
        worker.start();
    }

    static void awaitEngine() throws IOException {
        Thread worker = engine;
        if (worker == null || !worker.isAlive()) return;
        try {
            worker.join(8000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(tr("Chờ lưu game bị gián đoạn."), interrupted);
        }
        if (worker.isAlive()) throw new IOException(tr("Game vẫn đang đóng. Vui lòng thử lại sau."));
    }
    static final String ROM = "embedded_rom";
    static final String MELON_CORE = "embedded_melonds";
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

    static File workingSave(Context context, boolean melon) {
        return melon ? new File(context.getFilesDir(), "melonds-game/legend.sav")
                : new File(dataDirectory(context), "backup/legend.sav");
    }

    static File prepareSavestateDirectory(File data, String revision) throws IOException {
        if (revision == null || !revision.matches("[a-f0-9]{64}")) {
            throw new IOException(tr("Không xác định được phiên bản ROM DraStic."));
        }
        File directory = new File(data, "state-slots/" + revision);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException(tr("Không tạo được thư mục trạng thái DraStic."));
        }
        // The core also opens savestates directly by path, outside its Java path cache.
        File nativePath = new File(data, "savestates");
        File nextLink = new File(data, "savestates-next");
        try {
            if (nativePath.getCanonicalFile().equals(directory.getCanonicalFile())) return directory;
            if (nativePath.isDirectory() && OsConstants.S_ISDIR(Os.lstat(nativePath.getPath()).st_mode)) {
                File legacy = File.createTempFile("savestates-unversioned-", ".bak", data);
                if (!legacy.delete()) throw new IOException(tr("Không chuẩn bị được thư mục sao lưu trạng thái cũ."));
                Os.rename(nativePath.getPath(), legacy.getPath());
            }
            nextLink.delete();
            Os.symlink(directory.getAbsolutePath(), nextLink.getPath());
            Os.rename(nextLink.getPath(), nativePath.getPath());
            return directory;
        } catch (ErrnoException failure) {
            throw new IOException(tr("Không mở được thư mục trạng thái DraStic."), failure);
        }
    }

    Intent prepare(File source, File romDir, File backupDir, String speed, boolean autoFastForward, boolean melon) throws IOException {
        byte[] digest = DraSticGameFiles.digest(source);
        String revision = DraSticGameFiles.hex(digest);
        if (melon) return prepareSave(source, source, romDir, backupDir, revision, speed, autoFastForward, true, true);

        File data = dataDirectory(context);
        File dataBackup = new File(data, "backup");
        File scripts = new File(data, "scripts");
        File media = context.getExternalFilesDir(null);
        File romCache = new File(media == null ? context.getFilesDir() : media, "drastic");
        for (File dir : new File[]{dataBackup, scripts, romCache}) {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(tr("Không tạo được thư mục DraStic."));
        }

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

        return prepareSave(source, adapted, romDir, backupDir, revision, speed, autoFastForward, false, online);
    }

    private Intent prepareSave(File source, File activeRom, File romDir, File backupDir, String revision,
                               String speed, boolean autoFastForward, boolean melon, boolean online) throws IOException {
        awaitGameClosed();
        awaitEngine();
        File canonical = new File(romDir, source.getName().substring(0, source.getName().length() - 4) + ".sav");
        byte[] old = canonical.exists() ? DraSticGameFiles.readSave(new FileInputStream(canonical)) : null;
        File working = workingSave(context, melon);
        File workingDirectory = working.getParentFile();
        if (!workingDirectory.isDirectory() && !workingDirectory.mkdirs()) {
            throw new IOException(tr("Không tạo được thư mục save của lõi."));
        }
        keepUnsyncedSave(working, old, backupDir, melon);
        if (old == null) {
            if (working.exists() && !working.delete()) throw new IOException(tr("Không dọn được save tạm của lõi."));
        } else {
            backup(backupDir, old, melon ? "before-melonds" : "before-drastic");
            DraSticGameFiles.writeSave(working, old);
        }
        Intent launch;
        if (melon) {
            NdsRomFileProcessor processor = new NdsRomFileProcessor(context, new StandardFileUriHandler());
            Rom rom = processor.getRomFromUri(Uri.fromFile(activeRom), Uri.fromFile(romDir));
            if (rom == null) throw new IOException(tr("melonDS không đọc được thông tin ROM."));
            launch = LegendApplication.Companion.openMelon(context, rom, working);
        } else {
            launch = new Intent(context, DraSticEmbeddedActivity.class);
        }
        String previousSave = old == null ? "" : DraSticGameFiles.hex(DraSticGameFiles.digest(old));
        CloudSave cloud = new CloudSave(context);
        CloudSave.Account account = CloudSave.Companion.eligible(source) ? cloud.account() : null;
        String cloudAccount = account == null ? null : account.getId();
        boolean continues = cloudAccount != null && cloud.canContinue(cloudAccount, previousSave);
        if (!preferences.edit().putString("pending_save", canonical.getName()).putString("pending_digest", previousSave)
                .putBoolean("pending_melonds", melon).putString("pending_cloud_account", cloudAccount).putBoolean("pending_cloud_continues", continues).commit()) {
            throw new IOException(tr("Không thể lưu trạng thái phiên chơi."));
        }
        return launch
                .putExtra(ROM, activeRom.getAbsolutePath())
                .putExtra(MELON_CORE, melon)
                .putExtra(ROM_REVISION, revision)
                .putExtra(SPEED, speed)
                .putExtra(AUTO_FAST_FORWARD, autoFastForward)
                .putExtra(CLOUD_ACCOUNT, cloudAccount)
                .putExtra(CLOUD_BASELINE, previousSave)
                .putExtra(CLOUD_CONTINUES, continues)
                .putExtra(ONLINE, online);
    }

    // The save of the core is about to be replaced. Progress that never came back to the main save stays in the backups.
    private static void keepUnsyncedSave(File working, byte[] old, File backupDir, boolean melon) throws IOException {
        if (working.length() == 0) return;
        byte[] last;
        try {
            last = DraSticGameFiles.readWorkingSave(new FileInputStream(working));
        } catch (IOException unusable) {
            return;
        }
        if (!Arrays.equals(last, old)) backup(backupDir, last, melon ? "melonds-unsynced" : "drastic-unsynced");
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
        awaitGameClosed();
        awaitEngine();
        String name = preferences.getString("pending_save", null);
        if (name == null) return;
        String started = preferences.getString("pending_digest", "");
        boolean melon = preferences.getBoolean("pending_melonds", false);
        String core = melon ? "melonds" : "drastic";
        File working = workingSave(context, melon);
        boolean conflict = false;
        if (working.length() != 0) {
            byte[] fresh;
            try {
                fresh = DraSticGameFiles.readWorkingSave(new FileInputStream(working));
            } catch (IOException malformed) {
                if (!backupDir.isDirectory() && !backupDir.mkdirs()) throw malformed;
                File recovery = File.createTempFile(core + "-recovery-", ".bak", backupDir);
                try (InputStream input = new FileInputStream(working); FileOutputStream output = new FileOutputStream(recovery)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                }
                clearPending();
                throw new IOException(tr("Save của phiên chơi chưa hợp lệ. Tệp đã được sao lưu và save chính vẫn dùng được."), malformed);
            }
            if (!started.equals(DraSticGameFiles.hex(DraSticGameFiles.digest(fresh)))) {
                File canonical = new File(romDir, name);
                byte[] current = canonical.exists() ? DraSticGameFiles.readSave(new FileInputStream(canonical)) : null;
                if (!Arrays.equals(current, fresh)) {
                    conflict = current != null && !started.equals(DraSticGameFiles.hex(DraSticGameFiles.digest(current)));
                    if (conflict) backup(backupDir, fresh, core + "-conflict");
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
        if (conflict) throw new IOException(tr("Save đã thay đổi trong lúc chơi. Tiến trình mới được giữ trong bản sao lưu."));
    }

    private void clearPending() throws IOException {
        if (!preferences.edit().remove("pending_save").remove("pending_digest").remove("pending_cloud_account")
                .remove("pending_cloud_continues").remove("pending_melonds").commit()) {
            throw new IOException(tr("Chưa đóng được phiên chơi."));
        }
    }

    private static void backup(File dir, byte[] raw, String label) throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(tr("Không thể tạo thư mục sao lưu."));
        String digest = DraSticGameFiles.hex(DraSticGameFiles.digest(raw));
        File snapshot = new File(dir, label + "-" + digest.substring(0, 16) + ".sav");
        if (!snapshot.exists()) DraSticGameFiles.writeSave(snapshot, raw);
    }
}
