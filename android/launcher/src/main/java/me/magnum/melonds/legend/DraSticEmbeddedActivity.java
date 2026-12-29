package me.magnum.melonds.legend;

import static me.magnum.melonds.legend.TranslationKt.tr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.CornerPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.format.DateUtils;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import com.dsemu.drastic.DraSticJNI;
import com.dsemu.drastic.filesystem.DraSticPathCache;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import me.magnum.melonds.launcher.R;

public final class DraSticEmbeddedActivity extends Activity implements InputManager.InputDeviceListener {
    private static final int TOUCH = 1 << 31;
    private static final long LUA_ENABLED = 1L << 42;
    private static final long RAW_SAVE = 1L << 50;
    private static final long FAST_FORWARD = 1L << 29;
    private static final long THREADED_3D = 1L << 28;
    private static final long SOUND = 1L << 31;
    private static final long DEFAULT_AUDIO_LATENCY = 3L << 8;
    private static final int FROZEN_AFTER_MS = 8000;
    private static final int STYLUS = 12;
    private static final int DIRECTION_PAD = 13;
    private static final int SPEED_BUTTON = 14;
    private static final int MENU_BUTTON = 15;
    private static final int SAVESTATE_SLOTS = 9;
    private static final byte[] SAVESTATE_MAGIC = "DraStic-SaveState".getBytes(StandardCharsets.US_ASCII);
    private static final int OVERLAY_GAP = -2;
    private static final int[] FACE_KEYS = {0, 1, 10, 11};
    private static final String[] LABELS = {"A", "B", "SELECT", "START", "", "", "", "", "R", "L", "X", "Y"};
    // DS hardware order -> DraStic JNI order (Up, Down, Left, Right, A, B, X, Y, L, R, Start, Select).
    private static final int[] NATIVE_BITS = {4, 5, 11, 10, 3, 2, 0, 1, 9, 8, 6, 7};
    private volatile boolean running;
    private volatile boolean exitRequested;
    private volatile boolean resetRequested;
    private boolean resetReady;
    private boolean resumed;
    private byte[] saveBeforeReset;
    private EmbeddedRelay relay;
    private final Object frames = new Object();
    private long config = RAW_SAVE | SOUND | 32L | DEFAULT_AUDIO_LATENCY | (4L << 16);
    private static final int UNLIMITED = 0;
    private int fastForwardFps;
    private Screens screens;
    private GLSurfaceView surface;
    private DraSticVideo video;
    private InputManager inputManager;
    private int pad;
    private int hat;
    private int virtualPad;
    private int touch;
    private ShellColor shellColor;
    private boolean useJoystick;
    private boolean soundEnabled;
    private boolean fullPortraitTouchscreen;
    private boolean largeLandscapeControls;
    private boolean alwaysShowTouchControls;
    private int activeControllerId = -1;
    private boolean stateInProgress;
    private final DraSticFrames frameCounter = new DraSticFrames();
    private final Handler clock = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::checkFrames;
    private boolean threaded3d;
    private boolean showFrameRate;
    private boolean freezeReported;
    private TextView frameRate;
    private LinearLayout layoutTools;
    private TextView layoutTitle;
    private File savestateDir;

    private enum ShellColor {
        KYUREM("Kyurem", 0xff15283e, 0xff99dcf3),
        VIOLET("Tím", 0xff030164, 0xffe8e085),
        NAVY("Xanh navy", 0xff01204e, 0xfffaa968),
        TEAL("Xanh ngọc", 0xff028391, 0xfff6dcac),
        CREAM("Kem", 0xfff6dcac, 0xff028391),
        APRICOT("Cam đào", 0xfffaa968, 0xff01204e),
        VERMILION("Đỏ cam", 0xfff85525, 0xfff6dcac);

        final String label;
        final int base;
        final int accent;

        ShellColor(String label, int base, int accent) {
            this.label = label;
            this.base = base;
            this.accent = accent;
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        enableEdgeToEdge();
        inputManager = getSystemService(InputManager.class);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            View decor = getWindow().getDecorView();
            decor.post(() -> {
                WindowInsetsController insets = decor.getWindowInsetsController();
                if (insets == null) return;
                insets.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                insets.hide(WindowInsets.Type.systemBars());
            });
        } else {
            getWindow().getDecorView().setSystemUiVisibility(5894);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::onBackPressed);
        }
        String storedColor = getPreferences(MODE_PRIVATE).getString("shell_color", ShellColor.KYUREM.name());
        useJoystick = getPreferences(MODE_PRIVATE).getBoolean("virtual_joystick", false);
        soundEnabled = getPreferences(MODE_PRIVATE).getBoolean("game_sound", true);
        fullPortraitTouchscreen = getPreferences(MODE_PRIVATE).getBoolean("full_portrait_touchscreen", false);
        largeLandscapeControls = getPreferences(MODE_PRIVATE).getBoolean("large_landscape_controls", false);
        alwaysShowTouchControls = getPreferences(MODE_PRIVATE).getBoolean("always_show_touch_controls", false);
        threaded3d = getPreferences(MODE_PRIVATE).getBoolean("threaded_3d", false);
        showFrameRate = getPreferences(MODE_PRIVATE).getBoolean("show_frame_rate", false);
        if (threaded3d) config |= THREADED_3D;
        shellColor = ShellColor.KYUREM;
        for (ShellColor color : ShellColor.values()) {
            if (color.name().equals(storedColor)) shellColor = color;
        }
        String speed = getIntent().getStringExtra(DraSticSession.SPEED);
        // Index of the core's own speed table: 1.5x, 2x, 3x, 4x and 600 fps. From 5x up the core never waits,
        // so the last one runs as fast as the device can.
        long step;
        switch (speed == null ? "" : speed) {
            case "1.5": step = 1; fastForwardFps = 90; break;
            case "2": step = 2; fastForwardFps = 120; break;
            case "4": step = 4; fastForwardFps = 240; break;
            case "-1": step = 5; fastForwardFps = UNLIMITED; break;
            default: step = 3; fastForwardFps = 180;
        }
        config |= step << 12;
        boolean afterReset = state != null;
        boolean fast = getIntent().getBooleanExtra(DraSticSession.AUTO_FAST_FORWARD, false);
        if (afterReset) fast = state.getBoolean("fast_forward", fast);
        if (fast) config |= FAST_FORWARD;
        boolean online = getIntent().getBooleanExtra(DraSticSession.ONLINE, false);
        if (online) config |= LUA_ENABLED;
        File root = DraSticSession.dataDirectory(this);
        String romPath = getIntent().getStringExtra(DraSticSession.ROM);
        if (romPath == null) { finish(); return; }
        File rom = new File(romPath);
        try {
            for (String folder : new String[]{"backup", "scripts", "config", "system", "cheats", "user"}) {
                new File(root, folder).mkdirs();
            }
            copyAsset(root, "game_database.xml", "game_database.xml");
            copyAsset(root, "LC_default.dat", "config/LC_default.dat");
            copyAsset(root, "drastic_bios_arm7.bin", "system/drastic_bios_arm7.bin");
            copyAsset(root, "drastic_bios_arm9.bin", "system/drastic_bios_arm9.bin");
            if (!rom.isFile()) throw new IOException(tr("Không tìm thấy ROM DraStic."));
            String revision = getIntent().getStringExtra(DraSticSession.ROM_REVISION);
            savestateDir = DraSticSession.prepareSavestateDirectory(root, revision);
            DraSticPathCache.configure(root, rom);
            DraSticJNI.onInit(this, 109, Build.VERSION.SDK_INT);
            Log.i("EmbeddedDraStic", "Loaded DraStic " + DraSticJNI.getVersionString(0));
            DraSticJNI.setFirmwareUserdata("Legend", 0x070701);
            DraSticJNI.setAutosaveInterval(0);
            DraSticJNI.setAudioVolume(soundEnabled ? 100 : 0);
            if (online) {
                relay = new EmbeddedRelay(root);
                relay.start();
            } else if (!afterReset) {
                Toast.makeText(this, tr("ROM này chơi offline. Bản tương thích DraStic cần thiết để chơi online."), Toast.LENGTH_LONG).show();
            }
            final long startupConfig = config;
            String cloudAccount = getIntent().getStringExtra(DraSticSession.CLOUD_ACCOUNT);
            String cloudBaseline = getIntent().getStringExtra(DraSticSession.CLOUD_BASELINE);
            boolean continuesCloudSave = getIntent().getBooleanExtra(DraSticSession.CLOUD_CONTINUES, true);
            BatterySaveWatcher battery = cloudAccount == null ? null
                    : new BatterySaveWatcher(this, cloudAccount, cloudBaseline, continuesCloudSave,
                            DraSticSession.workingSave(this, false));
            running = true;
            surface = new GLSurfaceView(this);
            surface.setEGLContextClientVersion(2);
            surface.setPreserveEGLContextOnPause(true);
            video = new DraSticVideo(frames, () -> running && !exitRequested);
            surface.setRenderer(video);
            surface.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder holder) {
                    updatePresentationRate();
                }
                @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}
                @Override public void surfaceDestroyed(SurfaceHolder holder) {}
            });
            screens = new Screens();
            FrameLayout game = new FrameLayout(this);
            game.addView(surface);
            game.addView(screens);
            frameRate = new TextView(this);
            frameRate.setTextColor(Color.WHITE);
            frameRate.setTextSize(12);
            frameRate.setPadding(12, 4, 12, 4);
            frameRate.setBackgroundColor(0xa0000000);
            frameRate.setVisibility(View.GONE);
            game.addView(frameRate, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
            layoutTools = createLayoutTools();
            game.addView(layoutTools, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
            ViewCompat.setOnApplyWindowInsetsListener(game, (view, insets) -> {
                screens.setSafeArea(insets.getInsets(WindowInsetsCompat.Type.displayCutout()
                        | WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.mandatorySystemGestures()),
                        insets.getInsets(WindowInsetsCompat.Type.displayCutout()));
                frameRate.setTranslationY(insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top);
                return insets;
            });
            setContentView(game);
            ViewCompat.requestApplyInsets(game);
            screens.post(this::updatePresentationRate);
            // The counter only runs for players who use one of its two features.
            if (showFrameRate || threaded3d) frameCounter.start();
            DraSticSession.startEngine(new Thread(() -> {
                if (battery != null) battery.start();
                boolean result;
                try {
                    result = DraSticJNI.startGame(rom.getAbsolutePath(), -1, startupConfig, 0, false, -1);
                } finally {
                    frameCounter.stop();
                    synchronized (frames) {
                        running = false;
                        DraSticJNI.releaseSystem();
                    }
                    if (battery != null) battery.stop();
                }
                if (relay != null) relay.interrupt();
                if (resetRequested) finishReset();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (resetRequested) {
                        resetReady = true;
                        if (resumed) restartGame();
                        return;
                    }
                    if (exitRequested || result) finish();
                    else showError(tr("Không mở được ROM bằng DraStic."));
                });
            }, "legend-embedded-emulation"));
        } catch (IOException | LinkageError failure) {
            Log.e("EmbeddedDraStic", "Startup failed", failure);
            showError(failure.getLocalizedMessage());
        }
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (surface != null) surface.post(this::updatePresentationRate);
    }

    private void enableEdgeToEdge() {
        if (Build.VERSION.SDK_INT < 28) return;
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(params);
    }

    private void copyAsset(File root, String asset, String name) throws IOException {
        File target = new File(root, name);
        if (target.isFile()) return;
        try (InputStream input = getAssets().open("drastic-system/" + asset); FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
    }

    @Override protected void onPause() {
        resumed = false;
        clock.removeCallbacks(tick);
        if (inputManager != null) inputManager.unregisterInputDeviceListener(this);
        if (running) {
            pad = 0;
            hat = 0;
            if (screens != null) screens.clearControls();
            synchronized (frames) {
                if (running && !exitRequested) DraSticJNI.pauseSystem(1);
            }
        }
        if (surface != null) surface.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (resetReady) { restartGame(); return; }
        if (surface != null) surface.onResume();
        if (inputManager != null && screens != null) {
            inputManager.registerInputDeviceListener(this, null);
            refreshController();
        }
        synchronized (frames) {
            if (running && !exitRequested) DraSticJNI.pauseSystem(0);
        }
        frameCounter.resumeIfStarted();
        clock.removeCallbacks(tick);
        clock.postDelayed(tick, 1000);
    }

    private void checkFrames() {
        if (!resumed || exitRequested) return;
        int[] measured = frameCounter.measure();
        if (frameRate != null) {
            frameRate.setVisibility(showFrameRate && measured != null ? View.VISIBLE : View.GONE);
            if (measured != null) {
                frameRate.setText(measured[0] + " fps · " + measured[1] + " ms" + ((config & THREADED_3D) != 0 ? " · 3D+" : ""));
            }
        }
        if (measured != null && measured[1] >= FROZEN_AFTER_MS && (config & THREADED_3D) != 0
                && !freezeReported && !stateInProgress) reportFreeze();
        clock.postDelayed(tick, 1000);
    }

    // A frozen core cannot be closed, so the whole app starts again. The launcher then picks up the
    // battery file the way it does after any session that ended early.
    private void reportFreeze() {
        freezeReported = true;
        Log.e("EmbeddedDraStic", "No frame for " + FROZEN_AFTER_MS + " ms with threaded 3D");
        new AlertDialog.Builder(this).setTitle(tr("Game bị đứng hình"))
                .setMessage(tr("Có thể do 3D đa luồng. Launcher sẽ tắt chế độ này và mở lại. Save trong game vẫn còn, phần chưa lưu sẽ mất."))
                .setCancelable(false)
                .setNegativeButton(tr("Chờ thêm"), (dialog, button) -> {
                    frameCounter.resumeIfStarted();
                    freezeReported = false;
                })
                .setPositiveButton(tr("Mở lại"), (dialog, button) -> {
                    getPreferences(MODE_PRIVATE).edit().putBoolean("threaded_3d", false).commit();
                    Intent launcher = getPackageManager().getLaunchIntentForPackage(getPackageName());
                    if (launcher != null) startActivity(Intent.makeRestartActivityTask(launcher.getComponent()));
                    Process.killProcess(Process.myPid());
                }).show();
    }

    private void toggleThreaded3d() {
        threaded3d = !threaded3d;
        getPreferences(MODE_PRIVATE).edit().putBoolean("threaded_3d", threaded3d).apply();
        new AlertDialog.Builder(this).setTitle(threaded3d ? tr("Đã bật 3D đa luồng") : tr("Đã tắt 3D đa luồng"))
                .setMessage(tr("Có hiệu lực từ lần mở game sau, hoặc khi bạn chọn Reset game.")
                        + (threaded3d ? "\n\n" + tr("Chế độ này đang thử nghiệm. Nó giúp game nhẹ hơn nhưng đôi khi có thể làm game đứng hình.") : ""))
                .setPositiveButton(tr("Đóng"), null).show();
    }

    private void toggleFrameRate() {
        showFrameRate = !showFrameRate;
        getPreferences(MODE_PRIVATE).edit().putBoolean("show_frame_rate", showFrameRate).apply();
        if (showFrameRate && running && !exitRequested) frameCounter.start();
        if (!showFrameRate && frameRate != null) frameRate.setVisibility(View.GONE);
    }

    @Override public void onInputDeviceAdded(int deviceId) { refreshController(); }

    @Override public void onInputDeviceRemoved(int deviceId) { refreshController(); }

    @Override public void onInputDeviceChanged(int deviceId) { refreshController(); }

    private void refreshController() {
        if (inputManager == null || screens == null) return;
        pad = 0;
        hat = 0;
        applyInput();
        if (activeControllerId != -1 && !isController(inputManager.getInputDevice(activeControllerId))) {
            activeControllerId = -1;
        }
        updateControlVisibility();
    }

    private static boolean isController(InputDevice device) {
        return device != null && !device.isVirtual()
                && (device.supportsSource(InputDevice.SOURCE_GAMEPAD)
                    || device.supportsSource(InputDevice.SOURCE_JOYSTICK));
    }

    private void markControllerUsed(InputDevice device) {
        if (!running || !isController(device) || activeControllerId == device.getId()) return;
        activeControllerId = device.getId();
        updateControlVisibility();
    }

    private void updateControlVisibility() {
        if (screens != null) {
            screens.setControllerLayout(activeControllerId != -1 && !alwaysShowTouchControls);
        }
    }

    @Override protected void onDestroy() {
        stopEngine();
        if (relay != null) relay.interrupt();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (screens != null && screens.editing) { screens.stopEditing(); return; }
        if (!running) { finish(); return; }
        if (exitRequested) return;
        showGameMenu();
    }

    private void confirmExit() {
        new AlertDialog.Builder(this).setTitle(tr("Thoát game?"))
                .setMessage(tr("Nhớ lưu tiến trình trong game trước khi thoát."))
                .setNegativeButton(tr("Chơi tiếp"), null).setPositiveButton(tr("Thoát"), (dialog, button) -> {
                    stopEngine();
                }).show();
    }

    private void confirmReset() {
        String message = tr("Game sẽ khởi động lại như khi tắt bật máy DS. Save trong game vẫn còn, phần chưa lưu sẽ mất.");
        if (savestatesBlocked()) message += "\n\n" + tr("Bạn cũng sẽ rời phiên online.");
        new AlertDialog.Builder(this).setTitle(tr("Reset game?")).setMessage(message)
                .setNegativeButton(tr("Chơi tiếp"), null)
                .setPositiveButton(tr("Reset"), (dialog, button) -> resetGame()).show();
    }

    // Close the engine completely and open it again. This flushes the battery file the same way
    // leaving the game does, and gives the network adapter a new session.
    private void resetGame() {
        if (!running || exitRequested || stateInProgress) return;
        try {
            saveBeforeReset = DraSticGameFiles.readWorkingSave(
                    new FileInputStream(DraSticSession.workingSave(this, false)));
        } catch (IOException noCompleteSave) {
            saveBeforeReset = null;
        }
        resetRequested = true;
        screens.clearControls();
        stopEngine();
    }

    // The core frees its screen buffers and their mutex while it quits. Holding the frame lock here
    // makes sure that no frame is being drawn, and exitRequested keeps the renderer away from then on.
    private void stopEngine() {
        synchronized (frames) {
            if (!running || exitRequested) return;
            exitRequested = true;
            frameCounter.stop();
            DraSticJNI.quitSystem();
        }
    }

    /** Runs on the engine thread after the core has written its battery file. */
    private void finishReset() {
        File working = DraSticSession.workingSave(this, false);
        try {
            // A reset in the middle of an in-game save must not leave a half-written file.
            if (saveBeforeReset != null) {
                try {
                    DraSticGameFiles.readWorkingSave(new FileInputStream(working));
                } catch (IOException incomplete) {
                    Log.w("EmbeddedDraStic", "Incomplete save discarded by reset", incomplete);
                    DraSticGameFiles.writeSave(working, saveBeforeReset);
                }
            }
            // The next session reuses the same mailbox files.
            if (relay != null) relay.join(4000);
        } catch (IOException failure) {
            Log.e("EmbeddedDraStic", "Could not restore the save after reset", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void restartGame() {
        resetReady = false;
        try {
            DraSticSession.awaitEngine();
            recreate();
        } catch (IOException failure) {
            showError(failure.getLocalizedMessage());
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("fast_forward", (config & FAST_FORWARD) != 0);
    }

    private void showGameMenu() {
        if (stateInProgress) return;
        if (screens.editing) screens.stopEditing();
        new AlertDialog.Builder(this).setTitle(tr("Menu"))
                .setItems(new String[]{tr("Lưu trạng thái"), tr("Tải trạng thái"),
                        soundEnabled ? tr("Tiếng game · Bật") : tr("Tiếng game · Tắt"),
                        tr("Nút cảm ứng"), tr("Bố cục màn ngang"), tr("Bố cục màn dọc"), tr("Giao diện"),
                        tr("Chỉnh vị trí nút"),
                        useJoystick ? tr("Di chuyển · Joystick") : tr("Di chuyển · Mũi tên"),
                        threaded3d ? tr("3D đa luồng · Bật") : tr("3D đa luồng · Tắt"),
                        showFrameRate ? tr("Số khung hình · Hiện") : tr("Số khung hình · Ẩn"),
                        tr("Reset game"), tr("Thoát về launcher")}, (dialog, choice) -> {
                    switch (choice) {
                        case 0: chooseSavestate(true); break;
                        case 1: chooseSavestate(false); break;
                        case 2: toggleSound(); break;
                        case 3: chooseTouchControls(); break;
                        case 4: chooseLandscapeLayout(); break;
                        case 5: choosePortraitLayout(); break;
                        case 6: chooseShellColor(); break;
                        case 7: editControls(); break;
                        case 8: chooseDirectionControl(); break;
                        case 9: toggleThreaded3d(); break;
                        case 10: toggleFrameRate(); break;
                        case 11: confirmReset(); break;
                        case 12: confirmExit(); break;
                    }
                }).show();
    }

    private void editControls() {
        if (screens.startEditing()) return;
        Toast.makeText(this, tr("Nút đang ẩn vì bạn dùng tay cầm. Chọn Nút cảm ứng · Luôn hiện để chỉnh."),
                Toast.LENGTH_LONG).show();
    }

    private LinearLayout createLayoutTools() {
        float density = getResources().getDisplayMetrics().density;
        int space = Math.round(6 * density);
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.VERTICAL);
        tools.setGravity(Gravity.CENTER_HORIZONTAL);
        tools.setPadding(space, space, space, space);
        tools.setVisibility(View.GONE);
        GradientDrawable panel = new GradientDrawable();
        panel.setCornerRadius(12 * density);
        panel.setColor(0xe609082b);
        tools.setBackground(panel);
        layoutTitle = new TextView(this);
        layoutTitle.setTextColor(Color.WHITE);
        layoutTitle.setTextSize(13);
        layoutTitle.setGravity(Gravity.CENTER);
        layoutTitle.setPadding(space, space, space, space);
        tools.addView(layoutTitle);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER);
        row.addView(layoutTool("−", tr("Thu nhỏ nút"), () -> screens.resizeSelected(-0.1f)));
        row.addView(layoutTool("+", tr("Phóng to nút"), () -> screens.resizeSelected(0.1f)));
        row.addView(layoutTool(tr("Đặt lại"), null, this::confirmControlReset));
        row.addView(layoutTool(tr("Xong"), null, () -> screens.stopEditing()));
        tools.addView(row);
        // The panel can be dragged away when it covers the place for a button.
        tools.setOnTouchListener(new View.OnTouchListener() {
            private float x;
            private float y;

            @Override public boolean onTouch(View view, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    x = event.getRawX() - view.getX();
                    y = event.getRawY() - view.getY();
                } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    placeLayoutTools(event.getRawX() - x, event.getRawY() - y);
                }
                return true;
            }
        });
        return tools;
    }

    private TextView layoutTool(String label, String description, Runnable action) {
        float density = getResources().getDisplayMetrics().density;
        TextView button = new TextView(this);
        button.setText(label);
        if (description != null) button.setContentDescription(description);
        button.setTextColor(Color.WHITE);
        button.setTextSize(15);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(Math.round(44 * density));
        button.setMinHeight(Math.round(40 * density));
        button.setPadding(Math.round(10 * density), 0, Math.round(10 * density), 0);
        GradientDrawable face = new GradientDrawable();
        face.setCornerRadius(8 * density);
        face.setColor(0xff3a3b46);
        button.setBackground(face);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        place.setMargins(Math.round(3 * density), 0, Math.round(3 * density), 0);
        button.setLayoutParams(place);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void placeLayoutTools(float x, float y) {
        layoutTools.setX(Math.max(0, Math.min(x, screens.getWidth() - layoutTools.getWidth())));
        layoutTools.setY(Math.max(0, Math.min(y, screens.getHeight() - layoutTools.getHeight())));
    }

    private void confirmControlReset() {
        new AlertDialog.Builder(this).setTitle(tr("Đặt lại vị trí nút?"))
                .setMessage(tr("Các nút của dạng màn này trở về vị trí và cỡ mặc định."))
                .setNegativeButton(tr("Hủy"), null)
                .setPositiveButton(tr("Đặt lại"), (dialog, button) -> screens.resetControls()).show();
    }

    private void chooseTouchControls() {
        new AlertDialog.Builder(this).setTitle(tr("Nút cảm ứng"))
                .setSingleChoiceItems(new String[]{tr("Tự ẩn khi dùng tay cầm"), tr("Luôn hiện")},
                        alwaysShowTouchControls ? 1 : 0, (dialog, choice) -> {
                    alwaysShowTouchControls = choice == 1;
                    getPreferences(MODE_PRIVATE).edit()
                            .putBoolean("always_show_touch_controls", alwaysShowTouchControls).apply();
                    updateControlVisibility();
                    dialog.dismiss();
                }).setNegativeButton(tr("Đóng"), null).show();
    }

    private void toggleSound() {
        soundEnabled = !soundEnabled;
        getPreferences(MODE_PRIVATE).edit().putBoolean("game_sound", soundEnabled).apply();
        synchronized (frames) {
            if (running) {
                // The core applies its stored volume when its audio output resumes.
                DraSticJNI.pauseSystem(1);
                DraSticJNI.setAudioVolume(soundEnabled ? 100 : 0);
                DraSticJNI.pauseSystem(0);
            }
        }
        Toast.makeText(this, soundEnabled ? tr("Đã bật tiếng game.") : tr("Đã tắt tiếng game."), Toast.LENGTH_SHORT).show();
    }

    private void choosePortraitLayout() {
        new AlertDialog.Builder(this).setTitle(tr("Bố cục màn dọc"))
                .setSingleChoiceItems(new String[]{tr("Thu gọn màn dưới"), tr("Màn dưới tràn chiều ngang")},
                        fullPortraitTouchscreen ? 1 : 0, (dialog, choice) -> {
                    fullPortraitTouchscreen = choice == 1;
                    getPreferences(MODE_PRIVATE).edit()
                            .putBoolean("full_portrait_touchscreen", fullPortraitTouchscreen).apply();
                    screens.layoutControls(screens.getWidth(), screens.getHeight());
                    dialog.dismiss();
                }).setNegativeButton(tr("Đóng"), null).show();
    }

    private void chooseLandscapeLayout() {
        new AlertDialog.Builder(this).setTitle(tr("Bố cục màn ngang"))
                .setSingleChoiceItems(new String[]{tr("Màn chính lớn"), tr("Hai màn bằng nhau · Nút lớn")},
                        largeLandscapeControls ? 1 : 0, (dialog, choice) -> {
                    largeLandscapeControls = choice == 1;
                    getPreferences(MODE_PRIVATE).edit()
                            .putBoolean("large_landscape_controls", largeLandscapeControls).apply();
                    screens.layoutControls(screens.getWidth(), screens.getHeight());
                    dialog.dismiss();
                }).setNegativeButton(tr("Đóng"), null).show();
    }

    private File savestateFile(int slot) {
        return new File(savestateDir, "legend_" + slot + ".dss");
    }

    private boolean savestatesBlocked() {
        return relay != null && relay.hasOpenConnection();
    }

    private void chooseSavestate(boolean save) {
        if (savestatesBlocked()) {
            Toast.makeText(this, tr("Hãy thoát phiên online để dùng trạng thái lưu."), Toast.LENGTH_LONG).show();
            return;
        }
        String title = save ? tr("Lưu trạng thái") : tr("Tải trạng thái");
        String[] slots = new String[SAVESTATE_SLOTS];
        boolean[] occupied = new boolean[SAVESTATE_SLOTS];
        for (int slot = 0; slot < slots.length; slot++) {
            long modified = savestateFile(slot).lastModified();
            occupied[slot] = modified != 0;
            String status = occupied[slot] ? DateUtils.formatDateTime(this, modified,
                    DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR | DateUtils.FORMAT_SHOW_TIME) : tr("Trống");
            slots[slot] = tr("Ô ") + (slot + 1) + " · " + status;
        }
        new AlertDialog.Builder(this).setTitle(title)
                .setItems(slots, (dialog, slot) -> {
                    if (!save && !occupied[slot]) {
                        Toast.makeText(this, tr("Ô này chưa có trạng thái lưu."), Toast.LENGTH_SHORT).show();
                    } else if (save && !occupied[slot]) {
                        runSavestate(true, slot);
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle((save ? tr("Ghi đè ô ") : tr("Tải ô ")) + (slot + 1) + "?")
                                .setMessage(save ? tr("Trạng thái cũ trong ô này sẽ bị thay thế.")
                                        : tr("Game sẽ quay về thời điểm lưu trong ô này."))
                                .setNegativeButton(tr("Hủy"), null)
                                .setPositiveButton(save ? tr("Ghi đè") : tr("Tải"), (confirm, button) -> runSavestate(save, slot))
                                .show();
                    }
                }).setNegativeButton(tr("Đóng"), null).show();
    }

    private void runSavestate(boolean save, int slot) {
        if (!running || stateInProgress || exitRequested) return;
        stateInProgress = true;
        screens.clearControls();
        new Thread(() -> {
            File state = savestateFile(slot);
            CountDownLatch written = new CountDownLatch(1);
            FileObserver watch = null;
            if (save) {
                watch = new FileObserver(savestateDir.getAbsolutePath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                    @Override public void onEvent(int event, String path) {
                        if (state.getName().equals(path)) written.countDown();
                    }
                };
                watch.startWatching();
            }
            String message;
            try {
                // loadState restores flash RAM without marking untouched sectors dirty.
                // Never replay a snapshot over a different battery generation.
                File working = DraSticSession.workingSave(this, false);
                File binding = new File(savestateDir, state.getName() + ".pair");
                byte[] battery = DraSticGameFiles.batteryDigest(working);
                if (!save && (!isDraSticState(state) || !DraSticGameFiles.matchesPair(binding,
                        DraSticGameFiles.statePair(state, battery)))) {
                    throw new IOException(tr("Trạng thái không khớp bản lưu trong game. Hãy vào game bằng Tiếp tục."));
                }
                boolean blocked;
                boolean accepted;
                synchronized (frames) {
                    blocked = savestatesBlocked();
                    accepted = !blocked && running && !exitRequested && (save
                            ? DraSticJNI.saveState(slot, false) : isDraSticState(state) && DraSticJNI.loadState(slot));
                }
                // The native return value means queued. Wait for the file to close before reporting a save.
                boolean success = accepted && (!save || (written.await(5, TimeUnit.SECONDS) && isDraSticState(state)));
                if (success && save) {
                    // Allow the normal delayed battery write to settle. A changing file
                    // cannot certify the flash image in this snapshot.
                    Thread.sleep(1400);
                    if (!running || exitRequested ||
                            !java.util.Arrays.equals(battery, DraSticGameFiles.batteryDigest(working))) {
                        throw new IOException(tr("Game đang ghi save. Hãy lưu lại trạng thái sau vài giây."));
                    }
                    DraSticGameFiles.writeSave(binding, DraSticGameFiles.statePair(state, battery));
                }
                message = blocked ? tr("Hãy thoát phiên online để dùng trạng thái lưu.")
                        : success ? (save ? tr("Đã lưu vào ô ") : tr("Đã tải ô ")) + (slot + 1) + "."
                        : (save ? tr("Không lưu được trạng thái.") : tr("Không tải được trạng thái."));
            } catch (IOException invalid) {
                message = invalid.getMessage();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                message = tr("Thao tác trạng thái đã bị gián đoạn.");
            } finally {
                if (watch != null) watch.stopWatching();
            }
            String result = message;
            runOnUiThread(() -> {
                stateInProgress = false;
                if (!isFinishing() && !isDestroyed()) {
                    Toast.makeText(this, result, Toast.LENGTH_SHORT).show();
                }
            });
        }, "legend-savestate").start();
    }

    private static boolean isDraSticState(File state) {
        try (FileInputStream input = new FileInputStream(state)) {
            for (byte expected : SAVESTATE_MAGIC) {
                if (input.read() != expected) return false;
            }
            return state.length() > 32;
        } catch (IOException failure) {
            return false;
        }
    }

    private void chooseDirectionControl() {
        new AlertDialog.Builder(this).setTitle(tr("Điều khiển di chuyển"))
                .setSingleChoiceItems(new String[]{tr("Mũi tên"), "Joystick"}, useJoystick ? 1 : 0, (dialog, choice) -> {
                    useJoystick = choice == 1;
                    getPreferences(MODE_PRIVATE).edit().putBoolean("virtual_joystick", useJoystick).apply();
                    screens.clearControls();
                    dialog.dismiss();
                }).setNegativeButton(tr("Đóng"), null).show();
    }

    private void chooseShellColor() {
        ShellColor[] colors = ShellColor.values();
        ArrayAdapter<ShellColor> choices = new ArrayAdapter<ShellColor>(this, android.R.layout.simple_list_item_1, colors) {
            @Override public View getView(int position, View recycled, android.view.ViewGroup parent) {
                TextView row = (TextView) super.getView(position, recycled, parent);
                ShellColor color = colors[position];
                row.setText(tr(color.label) + (color == shellColor ? "  ✓" : ""));
                GradientDrawable swatch = new GradientDrawable();
                swatch.setShape(GradientDrawable.OVAL);
                swatch.setColor(color.base);
                int size = Math.round(22 * getResources().getDisplayMetrics().density);
                swatch.setBounds(0, 0, size, size);
                row.setCompoundDrawablePadding(size / 2);
                row.setCompoundDrawablesRelative(swatch, null, null, null);
                return row;
            }
        };
        new AlertDialog.Builder(this).setTitle(tr("Giao diện")).setAdapter(choices, (dialog, position) -> {
            shellColor = colors[position];
            getPreferences(MODE_PRIVATE).edit().putString("shell_color", shellColor.name()).apply();
            screens.updatePalette();
        }).setNegativeButton(tr("Đóng"), null).show();
    }

    private void showError(String message) {
        new AlertDialog.Builder(this).setTitle("DraStic").setMessage(message)
                .setPositiveButton(tr("Đóng"), (dialog, button) -> finish()).setOnCancelListener(dialog -> finish()).show();
    }

    private void toggleFastForward() {
        synchronized (frames) {
            if (!running) return;
            config ^= FAST_FORWARD;
            DraSticJNI.applyConfig(config);
        }
        updatePresentationRate();
        if (screens != null) screens.invalidate();
        if (screens != null) screens.announceForAccessibility((config & FAST_FORWARD) != 0
                ? tr("Đã bật tăng tốc") : tr("Đã tắt tăng tốc"));
    }

    private void updatePresentationRate() {
        if (surface == null) return;
        Display display = surface.getDisplay();
        if (display == null) return;
        Display.Mode current = display.getMode();
        Display.Mode[] modes = display.getSupportedModes();
        float[] rates = new float[modes.length];
        for (int i = 0; i < modes.length; i++) {
            Display.Mode mode = modes[i];
            if (sameResolution(mode, current)) rates[i] = mode.getRefreshRate();
        }
        int target = (config & FAST_FORWARD) == 0 ? 60 : fastForwardFps;
        float requested = 0f;
        if (target == UNLIMITED) {
            for (float rate : rates) requested = Math.max(requested, rate);
        } else {
            requested = DisplayCadence.select(target, rates);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            Surface gameSurface = surface.getHolder().getSurface();
            if (gameSurface.isValid()) {
                gameSurface.setFrameRate(requested, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            }
        }
        // Also set the window mode for devices that ignore the Surface vote.
        int modeId = 0;
        for (Display.Mode mode : modes) {
            if (sameResolution(mode, current) && Math.abs(mode.getRefreshRate() - requested) < 0.1f) {
                modeId = mode.getModeId();
                break;
            }
        }
        WindowManager.LayoutParams params = getWindow().getAttributes();
        if (params.preferredDisplayModeId != modeId) {
            params.preferredDisplayModeId = modeId;
            getWindow().setAttributes(params);
        }
    }

    private static boolean sameResolution(Display.Mode a, Display.Mode b) {
        return a.getPhysicalWidth() == b.getPhysicalWidth() && a.getPhysicalHeight() == b.getPhysicalHeight();
    }

    private void applyInput() {
        int keys = (pad | hat | virtualPad) & 0x0fff;
        int nativePad = virtualPad & TOUCH;
        for (; keys != 0; keys &= keys - 1) {
            nativePad |= 1 << NATIVE_BITS[Integer.numberOfTrailingZeros(keys)];
        }
        // The third argument marks turbo buttons. Regular inputs stay down until released.
        synchronized (frames) {
            if (running) DraSticJNI.updateInput(nativePad, touch, 0);
        }
    }

    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.getAction() == MotionEvent.ACTION_MOVE) {
            float x = event.getAxisValue(MotionEvent.AXIS_HAT_X);
            float y = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
            hat = directions(x, y, 0.5f);
            if (hat == 0) hat = directions(event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y), 0.45f);
            if (hat != 0) markControllerUsed(event.getDevice());
            applyInput();
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    private static int directions(float x, float y, float deadZone) {
        int horizontal = x < -deadZone ? 1 << 5 : x > deadZone ? 1 << 4 : 0;
        int vertical = y < -deadZone ? 1 << 6 : y > deadZone ? 1 << 7 : 0;
        return horizontal | vertical;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int bit;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: bit = 6; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: bit = 7; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: bit = 5; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: bit = 4; break;
            case KeyEvent.KEYCODE_BUTTON_A: bit = 0; break;
            case KeyEvent.KEYCODE_BUTTON_B: bit = 1; break;
            case KeyEvent.KEYCODE_BUTTON_X: bit = 10; break;
            case KeyEvent.KEYCODE_BUTTON_Y: bit = 11; break;
            case KeyEvent.KEYCODE_BUTTON_L1: bit = 9; break;
            case KeyEvent.KEYCODE_BUTTON_R1: bit = 8; break;
            case KeyEvent.KEYCODE_BUTTON_START: bit = 3; break;
            case KeyEvent.KEYCODE_BUTTON_SELECT: bit = 2; break;
            case KeyEvent.KEYCODE_BUTTON_L2:
                if (event.getAction() == KeyEvent.ACTION_DOWN) markControllerUsed(event.getDevice());
                if (event.getAction() == KeyEvent.ACTION_UP) toggleFastForward();
                return true;
            case KeyEvent.KEYCODE_BUTTON_R2:
            case KeyEvent.KEYCODE_BUTTON_MODE:
                if (event.getAction() == KeyEvent.ACTION_DOWN) markControllerUsed(event.getDevice());
                if (event.getAction() == KeyEvent.ACTION_UP && running && !exitRequested) showGameMenu();
                return true;
            default: return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            markControllerUsed(event.getDevice());
            pad |= 1 << bit;
        }
        else if (event.getAction() == KeyEvent.ACTION_UP) pad &= ~(1 << bit);
        applyInput();
        return true;
    }

    private final class Screens extends View {
        private static final int INK = 0xff09082b;
        private static final int TEXT = 0xffeeedf9;
        private static final int MATTE = 0xff24252a;
        private static final float FACE_SPACING = 1.12f;
        private static final float OVERLAY_FACE_HIT_RADIUS = 0.94f;
        private final Rect upperScreen = new Rect();
        private final Rect lowerScreen = new Rect();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF[] buttons = new RectF[16];
        private final int[] captured = new int[32];
        private final RectF directionPad = new RectF();
        private final RectF bezel = new RectF();
        private final RectF buttonFace = new RectF();
        private final Shader[] consoleFaces = new Shader[16];
        private final Shader[] consolePressedFaces = new Shader[16];
        private final Rect artworkCrop = new Rect();
        private final RectF artworkBounds = new RectF();
        private final Paint artworkPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Path cross = new Path();
        private final Path icon = new Path();
        private Shader shell;
        private Shader consoleBezel;
        private Shader consoleDirectionFace;
        private Bitmap kyuremArtwork;
        private boolean landscapeArtwork;
        private Insets safeArea = Insets.NONE;
        private Insets displayCutout = Insets.NONE;
        private CornerPathEffect crossCorners;
        private int heldActions;
        private int hovered = -1;
        private int hoveredDirections;
        private float unit;
        private float faceUnit;
        private int stylusId = -1;
        private float stickX;
        private float stickY;
        private boolean controllerLayout;
        private boolean overlayControls;
        private boolean consoleLayout;
        // Places chosen by the player. standard holds the bounds before they are applied.
        private final RectF[] standard = new RectF[ControlLayout.FACE_BUTTONS + 1];
        private final float[] scales = new float[ControlLayout.FACE_BUTTONS + 1];
        private final RectF measured = new RectF();
        private ControlLayout custom = new ControlLayout();
        private String customKey = "";
        private float standardFaceUnit;
        private float padUnit;
        private boolean editing;
        private int selected = -1;
        private int dragPointer = -1;
        private float dragX;
        private float dragY;
        private float goodX;
        private float goodY;
        private float startX;
        private float startY;

        Screens() {
            super(DraSticEmbeddedActivity.this);
            Arrays.fill(captured, -1);
            for (int i = 0; i < buttons.length; i++) buttons[i] = new RectF();
            for (int i = 0; i < standard.length; i++) standard[i] = new RectF();
            paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            setContentDescription(tr("Hai màn hình Nintendo DS và bộ điều khiển cảm ứng"));
        }

        @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
            super.onSizeChanged(w, h, oldWidth, oldHeight);
            layoutControls(w, h);
        }

        void setControllerLayout(boolean enabled) {
            if (controllerLayout == enabled) return;
            controllerLayout = enabled;
            layoutControls(getWidth(), getHeight());
        }

        void setSafeArea(Insets insets, Insets cutout) {
            if (safeArea.equals(insets) && displayCutout.equals(cutout)) return;
            safeArea = insets;
            displayCutout = cutout;
            layoutControls(getWidth(), getHeight());
        }

        private void layoutControls(int w, int h) {
            boolean landscape = w > h;
            consoleLayout = landscape && largeLandscapeControls && !controllerLayout;
            Arrays.fill(scales, 1f);
            if (!landscape || consoleLayout) {
                w -= safeArea.left + safeArea.right;
                h -= (consoleLayout ? displayCutout.top : safeArea.top) + safeArea.bottom;
            }
            if (w <= 0 || h <= 0) return;
            clearControls();
            overlayControls = landscape && !consoleLayout;
            int gap = Math.max(2, Math.round(Math.min(w, h) * 0.009f));
            if (consoleLayout) {
                layoutConsoleControls(w, h, gap);
                applySafeAreaToLayout();
                return;
            }
            if (landscape) {
                unit = Math.min(w * 0.069f, h * 0.104f);
                layoutLandscapeScreens(w, h, gap);
            } else if (fullPortraitTouchscreen) {
                int reserved = controllerLayout ? 0 : Math.min(w * 46 / 100, h * 36 / 100);
                int width = Math.min(w, (h - reserved) * 2 / 3);
                int height = width * 3 / 4;
                int left = (w - width) / 2;
                upperScreen.set(left, 0, left + width, height);
                lowerScreen.set(left, height, left + width, height * 2);
            } else {
                int upperWidth = Math.min(w, h * 72 / 100);
                int upperLeft = (w - upperWidth) / 2;
                int upperHeight = upperWidth * 3 / 4;
                upperScreen.set(upperLeft, 0, upperLeft + upperWidth, upperHeight);
                int lowerHeight = controllerLayout ? Math.min(w * 3 / 4, h - upperHeight)
                        : Math.min(w * 56 / 100, (h - upperHeight) * 41 / 100);
                int lowerWidth = lowerHeight * 4 / 3;
                int left = (w - lowerWidth) / 2;
                lowerScreen.set(left, upperHeight, left + lowerWidth, upperHeight + lowerHeight);
            }

            float top = lowerScreen.bottom;
            float space = h - top;
            if (!landscape) unit = Math.min(w * 0.105f, space * 0.248f);
            if (controllerLayout) {
                applySafeAreaToLayout();
                layoutControllerMenu();
                return;
            }
            float center = landscape ? h * 0.74f : top + space * 0.57f;
            float leftPad = landscape ? upperScreen.left + unit * 1.75f : w * 0.24f;
            float rightPad = landscape ? lowerScreen.exactCenterX() : w - leftPad;
            placeDirectionPad(leftPad, center);
            float faceCenter = center;
            faceUnit = unit;
            if (landscape) {
                float controlTop = lowerScreen.bottom + gap;
                float controlBottom = h - Math.max(gap, safeArea.bottom);
                faceCenter = (controlTop + controlBottom) / 2;
                float fullDiameter = 2 * (FACE_SPACING + OVERLAY_FACE_HIT_RADIUS);
                float centerWidth = landscapeControlWidth(w) * 0.54f;
                faceUnit = Math.min(unit, Math.min(centerWidth, controlBottom - controlTop) / fullDiameter);
            }
            placeFaceButtons(rightPad, faceCenter);
            if (landscape) {
                layoutLandscapeActions(w, h, gap);
            } else {
                float side = fullPortraitTouchscreen ? w * 0.083f
                        : (lowerScreen.left - Math.max(4, w * 0.024f)) / 2;
                float shoulderHeight = fullPortraitTouchscreen ? Math.min(unit * 0.48f, space * 0.066f)
                        : Math.min(unit * 0.84f, lowerScreen.height() * 0.37f);
                float shoulderY = fullPortraitTouchscreen ? top + Math.max(gap, space * 0.025f) + shoulderHeight
                        : top - shoulderHeight - unit * 0.12f;
                place(9, side, shoulderY, side, shoulderHeight);
                place(8, w - side, shoulderY, side, shoulderHeight);
                float row = top + space * 0.091f;
                float rowHeight = Math.min(unit * 0.35f, space * 0.066f);
                float utility = top + space * 0.922f;
                place(2, w * 0.40f, utility, unit * 0.87f, unit * 0.31f);
                place(3, w * 0.60f, utility, unit * 0.87f, unit * 0.31f);
                float toolHalf = Math.min(w * 0.096f, unit);
                place(SPEED_BUTTON, w * 0.392f, row, toolHalf, rowHeight);
                place(MENU_BUTTON, w * 0.608f, row, toolHalf, rowHeight);
            }
            applySafeAreaToLayout();
        }

        private void layoutConsoleControls(int width, int height, int gap) {
            int rail = Math.round(Math.min(width * 0.076f, height * 0.15f));
            int screenHeight = Math.min(Math.round(height * 0.62f), (width - 2 * rail - gap) * 3 / 8);
            int screenWidth = screenHeight * 4 / 3;
            int left = (width - 2 * screenWidth - gap) / 2;
            upperScreen.set(left, gap, left + screenWidth, gap + screenHeight);
            int touchLeft = upperScreen.right + gap;
            lowerScreen.set(touchLeft, gap, touchLeft + screenWidth, gap + screenHeight);

            float deckTop = lowerScreen.bottom;
            float deckHeight = height - deckTop;
            unit = Math.min(width * 0.092f, (deckHeight - 2 * gap) / 3.65f);
            faceUnit = unit;
            float centerY = deckTop + deckHeight * 0.50f;
            placeDirectionPad(width * 0.175f, centerY);
            placeFaceButtons(width * 0.825f, centerY);

            float sideHalf = Math.min(left * 0.40f, unit * 0.75f);
            float shoulderX = left - sideHalf - Math.min(left * 0.11f, unit * 0.18f);
            float shoulderY = gap + screenHeight * 0.68f;
            float shoulderHalf = screenHeight * 0.31f;
            place(9, shoulderX, shoulderY, sideHalf, shoulderHalf);
            place(8, width - shoulderX, shoulderY, sideHalf, shoulderHalf);

            float utilityY = deckTop + deckHeight * 0.76f;
            float utilityHalf = Math.min(width * 0.052f, unit * 0.87f);
            float utilityHalfHeight = unit * 0.34f;
            place(2, width * 0.35f, utilityY, utilityHalf, utilityHalfHeight);
            place(MENU_BUTTON, width * 0.50f, utilityY, unit * 0.58f, utilityHalfHeight);
            place(3, width * 0.65f, utilityY, utilityHalf, utilityHalfHeight);
            float railTop = Math.max(gap, safeArea.top - displayCutout.top);
            float railBottom = shoulderY - shoulderHalf - gap;
            if (railBottom - railTop >= unit * 0.84f) {
                place(SPEED_BUTTON, width - shoulderX, (railTop + railBottom) * 0.5f, sideHalf, unit * 0.42f);
            } else {
                place(SPEED_BUTTON, width * 0.50f, deckTop + deckHeight * 0.25f, utilityHalf, utilityHalfHeight);
            }
        }

        private void placeDirectionPad(float x, float y) {
            padUnit = unit * scales[DIRECTION_PAD];
            float half = padUnit * 1.6f;
            directionPad.set(x - half, y - half, x + half, y + half);
            makeCross(x, y);
            crossCorners = new CornerPathEffect(padUnit * 0.13f);
            float keyHalf = padUnit * 0.58f;
            place(4, x + padUnit, y, keyHalf, keyHalf);
            place(5, x - padUnit, y, keyHalf, keyHalf);
            place(6, x, y - padUnit, keyHalf, keyHalf);
            place(7, x, y + padUnit, keyHalf, keyHalf);
        }

        private void placeFaceButtons(float x, float y) {
            float offset = faceUnit * (consoleLayout ? 1.08f : FACE_SPACING);
            float radius = faceUnit * (consoleLayout ? 0.69f : 0.61f);
            place(0, x + offset, y, radius, radius);
            place(1, x, y + offset, radius, radius);
            place(10, x, y - offset, radius, radius);
            place(11, x - offset, y, radius, radius);
        }

        private void applySafeAreaToLayout() {
            if (overlayControls) {
                if (!controllerLayout) keepLandscapeControlsClear();
            } else {
                int x = safeArea.left;
                int y = consoleLayout ? displayCutout.top : safeArea.top;
                upperScreen.offset(x, y);
                lowerScreen.offset(x, y);
                if (!controllerLayout) {
                    for (RectF button : buttons) if (!button.isEmpty()) button.offset(x, y);
                    directionPad.offset(x, y);
                    cross.offset(x, y);
                }
            }
            if (controllerLayout) stopEditing();
            else applyCustomLayout();
            video.setScreens(upperScreen, lowerScreen);
            updatePalette();
            if (editing) post(this::showLayoutTools);
        }

        /** Every screen arrangement keeps its own places. */
        private String layoutKey() {
            return consoleLayout ? "controls_landscape_equal" : overlayControls ? "controls_landscape_main"
                    : fullPortraitTouchscreen ? "controls_portrait_equal" : "controls_portrait_main";
        }

        private void applyCustomLayout() {
            standardFaceUnit = faceUnit;
            for (int element : ControlLayout.ELEMENTS) standard[element].set(bounds(element));
            String key = layoutKey();
            if (!key.equals(customKey)) {
                customKey = key;
                custom = ControlLayout.parse(getPreferences(MODE_PRIVATE).getString(key, null));
                selected = -1;
            }
            dragPointer = -1;
            // On another display the controls can end up on top of each other. Smaller ones fit again.
            for (float fit = 1f; fit > 0.55f; fit -= 0.1f) {
                placeCustomControls(fit);
                if (!customCovered()) return;
            }
            // Still no room: look for a free place for the ones in the way.
            placeCustomControls(1f);
            for (int element : ControlLayout.ELEMENTS) {
                float[] place = custom.get(element);
                if (place == null || !coversAnother(element)) continue;
                RectF now = bounds(element);
                float x = now.centerX();
                float y = now.centerY();
                for (float scale = place[2]; scale >= ControlLayout.MIN_SCALE - 0.001f; scale -= 0.1f) {
                    float[] center = settle(element, x, y, scale, true);
                    if (center == null) continue;
                    move(element, center[0], center[1], scale);
                    break;
                }
            }
            if (!customCovered()) return;
            // This display cannot hold the saved layout. It stays saved, but the standard one is shown.
            for (int element : ControlLayout.ELEMENTS) {
                move(element, standard[element].centerX(), standard[element].centerY(), 1f);
            }
        }

        private boolean customCovered() {
            for (int element : ControlLayout.ELEMENTS) {
                if (custom.get(element) != null && coversAnother(element)) return true;
            }
            return false;
        }

        private void placeCustomControls(float fit) {
            float[] area = controlArea();
            for (int element : ControlLayout.ELEMENTS) {
                float[] place = custom.get(element);
                if (place == null) continue;
                float x = area[0] + place[0] * (area[2] - area[0]);
                float y = area[1] + place[1] * (area[3] - area[1]);
                // A smaller display may lack the room for the chosen size. Then the size gives way, not the button.
                for (float scale = Math.max(ControlLayout.MIN_SCALE, place[2] * fit); scale >= ControlLayout.MIN_SCALE - 0.001f; scale -= 0.1f) {
                    float[] center = settle(element, x, y, scale);
                    if (center == null) continue;
                    move(element, center[0], center[1], scale);
                    break;
                }
            }
        }

        private float[] controlArea() {
            return new float[]{safeArea.left, consoleLayout ? displayCutout.top : safeArea.top,
                    getWidth() - safeArea.right, getHeight() - safeArea.bottom};
        }

        private float[] settle(int element, float x, float y, float scale) {
            return settle(element, x, y, scale, false);
        }

        private float[] settle(int element, float x, float y, float scale, boolean avoidControls) {
            float[] upper = {upperScreen.left, upperScreen.top, upperScreen.right, upperScreen.bottom};
            float[] lower = {lowerScreen.left, lowerScreen.top, lowerScreen.right, lowerScreen.bottom};
            // With equal landscape screens every control may float over the game. Next to a large main screen only
            // the direction pad does, as in the standard layout.
            float[][] obstacles = consoleLayout ? new float[0][]
                    : overlayControls && element == DIRECTION_PAD ? new float[][]{lower} : new float[][]{upper, lower};
            if (avoidControls) {
                int count = obstacles.length;
                obstacles = Arrays.copyOf(obstacles, count + ControlLayout.ELEMENTS.length - 1);
                for (int other : ControlLayout.ELEMENTS) {
                    if (other == element) continue;
                    RectF area = bounds(other);
                    obstacles[count++] = new float[]{area.left, area.top, area.right, area.bottom};
                }
            }
            RectF base = standard[element];
            return ControlLayout.settle(x, y, base.width() * scale / 2, base.height() * scale / 2,
                    controlArea(), obstacles);
        }

        private RectF bounds(int element) {
            if (element == DIRECTION_PAD) return directionPad;
            if (element != ControlLayout.FACE_BUTTONS) return buttons[element];
            measured.set(buttons[11].left, buttons[10].top, buttons[0].right, buttons[1].bottom);
            return measured;
        }

        private void move(int element, float x, float y, float scale) {
            scales[element] = scale;
            if (element == DIRECTION_PAD) {
                placeDirectionPad(x, y);
            } else if (element == ControlLayout.FACE_BUTTONS) {
                faceUnit = standardFaceUnit * scale;
                placeFaceButtons(x, y);
            } else {
                place(element, x, y, standard[element].width() * scale / 2, standard[element].height() * scale / 2);
            }
        }

        private void remember(int element) {
            float[] area = controlArea();
            RectF place = bounds(element);
            custom.set(element, clampPart((place.centerX() - area[0]) / (area[2] - area[0])),
                    clampPart((place.centerY() - area[1]) / (area[3] - area[1])), scales[element]);
            getPreferences(MODE_PRIVATE).edit().putString(customKey, custom.store()).apply();
        }

        private float clampPart(float part) { return Math.max(0f, Math.min(1f, part)); }

        /** The separate touch areas of a control, so that the empty corners of a pad stay usable. */
        private RectF[] touchAreas(int element) {
            if (element == ControlLayout.FACE_BUTTONS) {
                return new RectF[]{buttons[0], buttons[1], buttons[10], buttons[11]};
            }
            if (element != DIRECTION_PAD) return new RectF[]{buttons[element]};
            float x = directionPad.centerX();
            float y = directionPad.centerY();
            if (useJoystick) {
                // Three rectangles inside the drawn disc.
                float radius = padUnit * 1.4f;
                float narrow = radius * 0.38f;
                float middle = radius * 0.7f;
                return new RectF[]{new RectF(x - radius, y - narrow, x + radius, y + narrow),
                        new RectF(x - middle, y - middle, x + middle, y + middle),
                        new RectF(x - narrow, y - radius, x + narrow, y + radius)};
            }
            float neck = padUnit * 0.65f;
            return new RectF[]{new RectF(x - neck, directionPad.top, x + neck, directionPad.bottom),
                    new RectF(directionPad.left, y - neck, directionPad.right, y + neck)};
        }

        private boolean coversAnother(int element) {
            for (int other : ControlLayout.ELEMENTS) {
                if (other == element) continue;
                for (RectF mine : touchAreas(element)) {
                    for (RectF theirs : touchAreas(other)) {
                        // Controls may touch each other.
                        if (mine.left + 1 < theirs.right && theirs.left + 1 < mine.right
                                && mine.top + 1 < theirs.bottom && theirs.top + 1 < mine.bottom) return true;
                    }
                }
            }
            return false;
        }

        boolean startEditing() {
            if (controllerLayout) return false;
            clearControls();
            editing = true;
            selected = -1;
            dragPointer = -1;
            post(this::showLayoutTools);
            invalidate();
            return true;
        }

        void stopEditing() {
            if (!editing) return;
            cancelDrag();
            editing = false;
            selected = -1;
            layoutTools.setVisibility(GONE);
            clearControls();
        }

        void resetControls() {
            custom = new ControlLayout();
            getPreferences(MODE_PRIVATE).edit().remove(customKey).apply();
            selected = -1;
            layoutControls(getWidth(), getHeight());
        }

        private void showLayoutTools() {
            if (!editing) return;
            updateLayoutTitle();
            layoutTools.setVisibility(VISIBLE);
            layoutTools.measure(MeasureSpec.makeMeasureSpec(getWidth(), MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(getHeight(), MeasureSpec.AT_MOST));
            layoutTools.post(() -> placeLayoutTools(upperScreen.exactCenterX() - layoutTools.getWidth() / 2f,
                    upperScreen.exactCenterY() - layoutTools.getHeight() / 2f));
        }

        private void updateLayoutTitle() {
            if (selected == -1) {
                layoutTitle.setText(tr("Kéo nút để đổi chỗ. Chạm nút rồi bấm − + để đổi cỡ."));
                return;
            }
            String name;
            switch (selected) {
                case DIRECTION_PAD: name = tr("Nút di chuyển"); break;
                case ControlLayout.FACE_BUTTONS: name = "A B X Y"; break;
                case SPEED_BUTTON: name = tr("Tăng tốc"); break;
                case MENU_BUTTON: name = tr("Menu"); break;
                default: name = LABELS[selected];
            }
            layoutTitle.setText(name + " · " + Math.round(scales[selected] * 100) + "%");
        }

        void resizeSelected(float change) {
            if (!editing || selected == -1) {
                Toast.makeText(DraSticEmbeddedActivity.this, tr("Chạm vào nút cần đổi cỡ trước."), Toast.LENGTH_SHORT).show();
                return;
            }
            cancelDrag();
            RectF now = bounds(selected);
            float x = now.centerX();
            float y = now.centerY();
            float before = scales[selected];
            float scale = Math.round((before + change) * 10) / 10f;
            if (scale < ControlLayout.MIN_SCALE - 0.01f || scale > ControlLayout.MAX_SCALE + 0.01f) return;
            float[] center = settle(selected, x, y, scale);
            if (center != null) move(selected, center[0], center[1], scale);
            if (center != null && change > 0 && coversAnother(selected)) {
                // Growing into a neighbour: step aside when there is room.
                center = settle(selected, x, y, scale, true);
                if (center != null) move(selected, center[0], center[1], scale);
            }
            if (center == null || change > 0 && coversAnother(selected)) {
                move(selected, x, y, before);
                updatePalette();
                Toast.makeText(DraSticEmbeddedActivity.this, tr("Hết chỗ để phóng to."), Toast.LENGTH_SHORT).show();
                return;
            }
            remember(selected);
            updateLayoutTitle();
            updatePalette();
        }

        private void cancelDrag() {
            if (dragPointer == -1) return;
            dragPointer = -1;
            move(selected, goodX, goodY, scales[selected]);
            updatePalette();
        }

        private void editTouch(MotionEvent event) {
            int action = event.getActionMasked();
            float x = event.getX(event.getActionIndex());
            float y = event.getY(event.getActionIndex());
            if (action == MotionEvent.ACTION_DOWN) {
                selected = elementAt(x, y);
                if (selected != -1) {
                    dragPointer = event.getPointerId(0);
                    goodX = startX = bounds(selected).centerX();
                    goodY = startY = bounds(selected).centerY();
                    dragX = goodX - x;
                    dragY = goodY - y;
                }
                updateLayoutTitle();
                invalidate();
            } else if (action == MotionEvent.ACTION_MOVE && dragPointer != -1) {
                int index = event.findPointerIndex(dragPointer);
                if (index >= 0) dragTo(event.getX(index) + dragX, event.getY(index) + dragY);
            } else if (action == MotionEvent.ACTION_CANCEL) {
                cancelDrag();
            } else if (dragPointer != -1 && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                    && event.getPointerId(event.getActionIndex()) == dragPointer) {
                dragTo(x + dragX, y + dragY);
                if (coversAnother(selected) && swapWith(elementUnder(selected))) {
                    dragPointer = -1;
                    return;
                }
                boolean moved = goodX != startX || goodY != startY;
                // A control dropped on another one goes back to the last free place on its way.
                cancelDrag();
                if (moved) remember(selected);
            }
        }

        private void dragTo(float x, float y) {
            float[] center = settle(selected, x, y, scales[selected]);
            if (center == null) return;
            move(selected, center[0], center[1], scales[selected]);
            if (!coversAnother(selected)) {
                goodX = center[0];
                goodY = center[1];
            }
            updatePalette();
        }

        /** The control below the dragged one, when it was dropped close to its middle. */
        private int elementUnder(int element) {
            RectF own = bounds(element);
            float x = own.centerX();
            float y = own.centerY();
            for (int other : ControlLayout.ELEMENTS) {
                RectF area = bounds(other);
                if (other != element && Math.hypot(x - area.centerX(), y - area.centerY())
                        < Math.max(area.width(), area.height()) / 2) return other;
            }
            return -1;
        }

        /** Lets the dragged control and the one it was dropped on change places, when both fit there. */
        private boolean swapWith(int other) {
            if (other == -1) return false;
            RectF area = bounds(other);
            float otherX = area.centerX();
            float otherY = area.centerY();
            float[] mine = settle(selected, otherX, otherY, scales[selected]);
            float[] theirs = settle(other, startX, startY, scales[other]);
            if (mine == null || theirs == null) return false;
            move(selected, mine[0], mine[1], scales[selected]);
            move(other, theirs[0], theirs[1], scales[other]);
            if (coversAnother(selected) || coversAnother(other)) {
                move(other, otherX, otherY, scales[other]);
                return false;
            }
            remember(other);
            remember(selected);
            updatePalette();
            return true;
        }

        private int elementAt(float x, float y) {
            float slop = 8 * getResources().getDisplayMetrics().density;
            int closest = -1;
            float best = Float.POSITIVE_INFINITY;
            for (int element : ControlLayout.ELEMENTS) {
                RectF area = bounds(element);
                if (x < area.left - slop || x > area.right + slop || y < area.top - slop || y > area.bottom + slop) continue;
                float distance = (float) Math.hypot(x - area.centerX(), y - area.centerY()) / Math.max(area.width(), area.height());
                if (distance < best) {
                    best = distance;
                    closest = element;
                }
            }
            return closest;
        }

        private void drawEditOutlines(Canvas canvas) {
            float density = getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.STROKE);
            for (int element : ControlLayout.ELEMENTS) {
                boolean chosen = element == selected;
                paint.setStrokeWidth((chosen ? 2.5f : 1f) * density);
                paint.setColor(chosen ? coversAnother(element) ? 0xffff5252 : 0xffffd54f : 0xb0ffffff);
                bezel.set(bounds(element));
                bezel.inset(-2 * density, -2 * density);
                canvas.drawRoundRect(bezel, 6 * density, 6 * density, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }

        private boolean overScreen(RectF control) {
            return control.intersects(upperScreen.left, upperScreen.top, upperScreen.right, upperScreen.bottom)
                    || control.intersects(lowerScreen.left, lowerScreen.top, lowerScreen.right, lowerScreen.bottom);
        }

        private void layoutControllerMenu() {
            // Keep the DS touchscreen unobstructed even when both screens fill the display.
            float density = getResources().getDisplayMetrics().density;
            float halfSize = 22 * density;
            float margin = 6 * density;
            float bottom = getHeight() - safeArea.bottom;
            int screenBottom = Math.max(upperScreen.bottom, lowerScreen.bottom);
            if (bottom - screenBottom >= 2 * halfSize + 2 * margin) {
                place(MENU_BUTTON, getWidth() - safeArea.right - margin - halfSize,
                        bottom - margin - halfSize, halfSize, halfSize);
            } else {
                place(MENU_BUTTON, Math.max(upperScreen.left, safeArea.left) + margin + halfSize,
                        Math.max(upperScreen.top, safeArea.top) + margin + halfSize, halfSize, halfSize);
            }
        }

        private void keepLandscapeControlsClear() {
            float dx = safeOffset(directionPad.left, directionPad.right, safeArea.left, getWidth() - safeArea.right);
            float dy = safeOffset(directionPad.top, directionPad.bottom, safeArea.top, getHeight() - safeArea.bottom);
            directionPad.offset(dx, dy);
            cross.offset(dx, dy);
            for (int key = 4; key <= 7; key++) buttons[key].offset(dx, dy);
        }

        private float safeOffset(float start, float end, float safeStart, float safeEnd) {
            return start < safeStart ? safeStart - start : Math.min(0, safeEnd - end);
        }

        private void layoutLandscapeScreens(int width, int height, int gap) {
            int usableWidth = width - gap;
            if (controllerLayout) {
                int screenHeight = Math.min(height, usableWidth * 3 / 8);
                int screenWidth = screenHeight * 4 / 3;
                int left = (usableWidth - 2 * screenWidth) / 2;
                int top = (height - screenHeight) / 2;
                upperScreen.set(left, top, left + screenWidth, top + screenHeight);
                lowerScreen.set(left + screenWidth + gap, top, left + 2 * screenWidth + gap, top + screenHeight);
                return;
            }
            int mainHeight = Math.min(height, Math.round(usableWidth * 0.63f) * 3 / 4);
            int mainWidth = mainHeight * 4 / 3;
            int maxTouchHeight = height - Math.round(3 * unit) - 2 * gap;
            int columnWidth = usableWidth - mainWidth;
            int touchWidth = Math.min(columnWidth, maxTouchHeight * 4 / 3);
            int touchHeight = Math.round(touchWidth * 3 / 4f);
            int mainTop = (height - mainHeight) / 2;
            upperScreen.set(0, mainTop, mainWidth, mainTop + mainHeight);
            int touchLeft = upperScreen.right + gap;
            lowerScreen.set(touchLeft, 0, touchLeft + touchWidth, touchHeight);
        }

        private float landscapeControlWidth(int width) {
            float center = lowerScreen.exactCenterX();
            float safeLeft = Math.max(lowerScreen.left, safeArea.left);
            float safeRight = Math.min(lowerScreen.right, width - safeArea.right);
            return Math.max(0f, 2 * Math.min(center - safeLeft, safeRight - center));
        }

        private void layoutLandscapeActions(int width, int height, int gap) {
            float top = lowerScreen.bottom + gap;
            float space = height - Math.max(gap, safeArea.bottom) - top;
            float column = landscapeControlWidth(width);
            float center = lowerScreen.exactCenterX();
            float left = center - column * 0.38f;
            float right = center + column * 0.38f;
            float halfWidth = column * 0.097f;
            float halfHeight = Math.min(unit * 0.35f, space * 0.12f);
            place(9, left, top + space * 0.20f, halfWidth, halfHeight);
            place(8, right, top + space * 0.20f, halfWidth, halfHeight);
            place(2, left, top + space * 0.50f, halfWidth, halfHeight);
            place(3, right, top + space * 0.50f, halfWidth, halfHeight);
            place(SPEED_BUTTON, left, top + space * 0.80f, halfWidth, halfHeight);
            place(MENU_BUTTON, right, top + space * 0.80f, halfWidth, halfHeight);
        }

        private void updatePalette() {
            int base = shellColor.base;
            int rim = mix(base, Color.BLACK, 0.19f);
            boolean light = Color.luminance(base) > 0.32f;
            int highlight = mix(base, Color.WHITE, light ? 0.06f : 0.11f);
            shell = new LinearGradient(0, 0, getWidth() * 0.22f, Math.max(1, getHeight()),
                    new int[]{rim, base, highlight, rim}, new float[]{0, 0.34f, 0.78f, 1}, Shader.TileMode.CLAMP);
            if (consoleLayout) updateConsolePalette();
            if (shellColor == ShellColor.KYUREM) layoutKyuremArtwork();
            invalidate();
        }

        private void updateConsolePalette() {
            int raised = mix(MATTE, Color.WHITE, 0.14f);
            int edge = mix(MATTE, Color.BLACK, 0.35f);
            consoleBezel = consoleGradient(upperScreen.top - unit * 0.09f, upperScreen.bottom,
                    raised, MATTE, INK);
            consoleDirectionFace = consoleGradient(directionPad.top, directionPad.bottom, raised, MATTE, edge);
            int accent = shellColor.accent;
            float inset = unit * 0.045f;
            for (int id = 0; id < buttons.length; id++) {
                if (id >= 4 && id <= 7 || buttons[id].isEmpty()) continue;
                RectF button = buttons[id];
                consoleFaces[id] = consoleGradient(button.top + inset, button.bottom - inset, raised, MATTE, edge);
                consolePressedFaces[id] = consoleGradient(button.top + inset, button.bottom - inset,
                        mix(accent, Color.WHITE, 0.12f), accent, mix(accent, Color.BLACK, 0.23f));
            }
        }

        private Shader consoleGradient(float top, float bottom, int rim, int face, int edge) {
            return new LinearGradient(0f, top, 0f, bottom, new int[]{rim, face, edge},
                    new float[]{0f, 0.28f, 1f}, Shader.TileMode.CLAMP);
        }

        private void layoutKyuremArtwork() {
            if (kyuremArtwork == null || landscapeArtwork != consoleLayout) {
                landscapeArtwork = consoleLayout;
                int artwork = landscapeArtwork ? R.drawable.wallpaper_landscape : R.drawable.wallpaper_portrait;
                kyuremArtwork = BitmapFactory.decodeResource(getResources(), artwork);
            }
            if (kyuremArtwork == null) return;
            int width = getWidth();
            int height = getHeight();
            artworkBounds.set(overlayControls ? lowerScreen.left : 0,
                    consoleLayout ? 0 : lowerScreen.bottom - height * 0.08f, width, height);
            if (artworkBounds.isEmpty()) return;
            int imageWidth = kyuremArtwork.getWidth();
            int imageHeight = kyuremArtwork.getHeight();
            float scale = Math.max(artworkBounds.width() / imageWidth, artworkBounds.height() / imageHeight);
            int cropWidth = Math.min(imageWidth, Math.round(artworkBounds.width() / scale));
            int cropHeight = Math.min(imageHeight, Math.round(artworkBounds.height() / scale));
            int x = (imageWidth - cropWidth) / 2;
            int y = (imageHeight - cropHeight) / (landscapeArtwork ? 2 : 4);
            artworkCrop.set(x, y, x + cropWidth, y + cropHeight);
        }

        private int mix(int a, int b, float f) {
            return Color.rgb(Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * f),
                    Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * f),
                    Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f));
        }

        private int textOn(int background) {
            return Color.luminance(background) > 0.19f ? INK : TEXT;
        }

        private void makeCross(float x, float y) {
            float arm = padUnit * 1.6f;
            float neck = padUnit * 0.55f;
            cross.reset();
            cross.moveTo(x - neck, y - arm);
            cross.lineTo(x + neck, y - arm);
            cross.lineTo(x + neck, y - neck);
            cross.lineTo(x + arm, y - neck);
            cross.lineTo(x + arm, y + neck);
            cross.lineTo(x + neck, y + neck);
            cross.lineTo(x + neck, y + arm);
            cross.lineTo(x - neck, y + arm);
            cross.lineTo(x - neck, y + neck);
            cross.lineTo(x - arm, y + neck);
            cross.lineTo(x - arm, y - neck);
            cross.lineTo(x - neck, y - neck);
            cross.close();
        }

        private void place(int key, float x, float y, float halfWidth, float halfHeight) {
            buttons[key].set(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight);
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.save();
            if (Build.VERSION.SDK_INT >= 26) {
                canvas.clipOutRect(upperScreen);
                canvas.clipOutRect(lowerScreen);
            } else {
                canvas.clipRect(upperScreen, Region.Op.DIFFERENCE);
                canvas.clipRect(lowerScreen, Region.Op.DIFFERENCE);
            }
            paint.setShader(shell);
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            paint.setShader(null);
            if (shellColor == ShellColor.KYUREM && kyuremArtwork != null && !artworkBounds.isEmpty()) {
                canvas.drawBitmap(kyuremArtwork, artworkCrop, artworkBounds, artworkPaint);
                paint.setColor(consoleLayout ? 0x9708101b : 0x7308101b);
                canvas.drawRect(artworkBounds, paint);
            }
            if (consoleLayout) {
                drawConsoleBezel(canvas);
            } else {
                drawBezel(canvas, upperScreen);
                drawBezel(canvas, lowerScreen);
            }
            canvas.restore();
            paint.setTextAlign(Paint.Align.CENTER);
            if (controllerLayout) {
                drawButton(canvas, MENU_BUTTON, null, pressed(MENU_BUTTON), false);
                return;
            }
            drawButton(canvas, 0, LABELS[0], pressed(0), true);
            drawButton(canvas, 1, LABELS[1], pressed(1), true);
            drawButton(canvas, 10, LABELS[10], pressed(10), true);
            drawButton(canvas, 11, LABELS[11], pressed(11), true);
            if (useJoystick) drawJoystick(canvas);
            else drawDirections(canvas);
            drawButton(canvas, 2, LABELS[2], pressed(2), false);
            drawButton(canvas, 3, LABELS[3], pressed(3), false);
            drawButton(canvas, 8, LABELS[8], pressed(8), false);
            drawButton(canvas, 9, LABELS[9], pressed(9), false);
            drawButton(canvas, SPEED_BUTTON, null, pressed(SPEED_BUTTON), false);
            drawButton(canvas, MENU_BUTTON, null, pressed(MENU_BUTTON), false);
            if (editing) drawEditOutlines(canvas);
        }

        private boolean pressed(int key) {
            return ((virtualPad | pad | hat | heldActions) & (1 << key)) != 0;
        }

        private void drawBezel(Canvas canvas, Rect screen) {
            float trim = Math.max(2, unit * 0.072f);
            bezel.set(screen);
            bezel.inset(-trim, -trim);
            if (screen == lowerScreen && lowerScreen.top == upperScreen.bottom) bezel.top = lowerScreen.top;
            paint.setColor(INK);
            canvas.drawRoundRect(bezel, trim, trim, paint);
        }

        private void drawConsoleBezel(Canvas canvas) {
            float trim = unit * 0.085f;
            bezel.set(upperScreen.left, upperScreen.top, lowerScreen.right, lowerScreen.bottom);
            bezel.inset(-trim, -trim);
            paint.setColor(INK);
            applyKeyShadow(false);
            canvas.drawRoundRect(bezel, trim, trim, paint);
            paint.clearShadowLayer();
            bezel.inset(trim * 0.20f, trim * 0.20f);
            paint.setShader(consoleBezel);
            canvas.drawRoundRect(bezel, trim, trim, paint);
            paint.setShader(null);

            paint.setColor(INK);
            bezel.set(upperScreen);
            bezel.inset(-trim * 0.32f, -trim * 0.32f);
            canvas.drawRect(bezel, paint);
            bezel.set(lowerScreen);
            bezel.inset(-trim * 0.32f, -trim * 0.32f);
            canvas.drawRect(bezel, paint);
        }

        private void drawDirections(Canvas canvas) {
            boolean floating = overlayControls || overScreen(directionPad);
            paint.setPathEffect(crossCorners);
            paint.setColor(MATTE);
            if (floating) paint.setAlpha(76);
            applyKeyShadow(floating);
            if (consoleLayout && !floating) paint.setShader(consoleDirectionFace);
            canvas.drawPath(cross, paint);
            paint.setShader(null);
            paint.clearShadowLayer();
            if (consoleLayout && !floating) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(padUnit * 0.026f);
                paint.setColor(INK);
                canvas.drawPath(cross, paint);
                paint.setStyle(Paint.Style.FILL);
            }
            paint.setPathEffect(null);
            for (int key = 4; key <= 7; key++) {
                RectF direction = buttons[key];
                float x = direction.centerX();
                float y = direction.centerY();
                float line = padUnit * 0.24f;
                boolean active = pressed(key) || (hoveredDirections & (1 << key)) != 0;
                if (active) {
                    canvas.save();
                    canvas.clipPath(cross);
                    paint.setColor(shellColor.accent);
                    if (floating) paint.setAlpha(140);
                    canvas.drawRect(direction, paint);
                    canvas.restore();
                }
                paint.setColor(active ? textOn(shellColor.accent) : TEXT);
                if (floating && !active) paint.setAlpha(176);
                paint.setStrokeWidth(padUnit * 0.062f);
                paint.setStrokeCap(Paint.Cap.ROUND);
                if (key <= 5) canvas.drawLine(x - line, y, x + line, y, paint);
                else canvas.drawLine(x, y - line, x, y + line, paint);
            }
        }

        private void drawJoystick(Canvas canvas) {
            boolean floating = overlayControls || overScreen(directionPad);
            float x = directionPad.centerX();
            float y = directionPad.centerY();
            paint.setColor(MATTE);
            if (floating) paint.setAlpha(76);
            applyKeyShadow(floating);
            if (consoleLayout && !floating) paint.setShader(consoleDirectionFace);
            canvas.drawCircle(x, y, padUnit * 1.44f, paint);
            paint.setShader(null);
            paint.clearShadowLayer();
            boolean moved = (virtualPad & 0xf0) != 0;
            paint.setColor(moved ? shellColor.accent : TEXT);
            if (floating) paint.setAlpha(moved ? 140 : 85);
            canvas.drawCircle(x + stickX, y + stickY, padUnit * 0.72f, paint);
        }

        private void drawButton(Canvas canvas, int id, String label, boolean active, boolean round) {
            RectF bounds = buttons[id];
            float radius = bounds.height() * (round ? 0.5f : 0.34f);
            boolean highlighted = active || hovered == id;
            boolean floating = consoleLayout && overScreen(bounds);
            boolean translucent = (overlayControls && round) || floating
                    || (controllerLayout && id == MENU_BUTTON && bounds.intersects(
                            upperScreen.left, upperScreen.top, upperScreen.right, upperScreen.bottom));
            paint.setColor(consoleLayout && !floating ? INK : highlighted ? shellColor.accent : MATTE);
            if (translucent) paint.setAlpha(highlighted ? 140 : 76);
            applyKeyShadow(translucent);
            drawCap(canvas, id, bounds, radius);
            paint.clearShadowLayer();
            if (consoleLayout && !floating) {
                float inset = unit * 0.045f;
                buttonFace.set(bounds);
                buttonFace.inset(inset, inset);
                paint.setShader(highlighted ? consolePressedFaces[id] : consoleFaces[id]);
                drawCap(canvas, id, buttonFace, Math.max(0f, radius - inset));
                paint.setShader(null);
            }
            paint.setColor(highlighted ? textOn(shellColor.accent) : TEXT);
            if (translucent && !highlighted) paint.setAlpha(176);
            if (label == null) {
                drawUtilitySymbol(canvas, id, bounds, highlighted);
                return;
            }
            float textSize = Math.min(bounds.height() * 0.49f, bounds.width() / (label.length() * 0.64f));
            if (consoleLayout && (id == 8 || id == 9)) textSize = Math.min(textSize, unit * 0.62f * scales[id]);
            paint.setTextSize(textSize);
            canvas.drawText(label, bounds.centerX(), bounds.centerY()
                    - (paint.ascent() + paint.descent()) / 2, paint);
        }

        private void applyKeyShadow(boolean translucent) {
            paint.setShadowLayer(unit * 0.11f, 0, 0, translucent ? 0x44000000 : 0xaa000000);
        }

        private final float[] shoulderRadii = new float[8];

        private void drawCap(Canvas canvas, int id, RectF bounds, float radius) {
            if (overlayControls || (id != 8 && id != 9)) {
                canvas.drawRoundRect(bounds, radius, radius, paint);
                return;
            }
            if (consoleLayout) radius = Math.min(radius, bounds.width() * 0.28f);
            Arrays.fill(shoulderRadii, 0);
            if (id == 9) Arrays.fill(shoulderRadii, 2, 6, radius);
            else {
                Arrays.fill(shoulderRadii, 0, 2, radius);
                Arrays.fill(shoulderRadii, 6, 8, radius);
            }
            icon.reset();
            icon.addRoundRect(bounds, shoulderRadii, Path.Direction.CW);
            canvas.drawPath(icon, paint);
        }

        private void drawUtilitySymbol(Canvas canvas, int id, RectF face, boolean highlighted) {
            float x = face.centerX();
            float y = face.centerY();
            float size = face.height() * 0.20f;
            if (id == SPEED_BUTTON) {
                if (!highlighted && (config & FAST_FORWARD) != 0) {
                    int accent = shellColor.accent;
                    paint.setColor(Color.luminance(accent) < 0.19f ? mix(accent, Color.WHITE, 0.47f) : accent);
                }
                icon.reset();
                for (int arrow = -1; arrow <= 0; arrow++) {
                    float left = x + arrow * size * 1.10f - size * 0.12f;
                    icon.moveTo(left, y - size);
                    icon.lineTo(left + size, y);
                    icon.lineTo(left, y + size);
                    icon.close();
                }
                canvas.drawPath(icon, paint);
            } else {
                paint.setStrokeWidth(face.height() * 0.072f);
                paint.setStrokeCap(Paint.Cap.ROUND);
                for (int line = -1; line <= 1; line++) {
                    float lineY = y + line * size * 0.83f;
                    canvas.drawLine(x - size * 1.15f, lineY, x + size * 1.15f, lineY, paint);
                }
            }
        }

        void clearControls() {
            Arrays.fill(captured, -1);
            stylusId = -1;
            virtualPad = 0;
            touch = 0;
            heldActions = 0;
            hovered = -1;
            hoveredDirections = 0;
            stickX = 0;
            stickY = 0;
            applyInput();
            invalidate();
        }

        @Override public boolean onHoverEvent(MotionEvent event) {
            hovered = -1;
            hoveredDirections = 0;
            if (event.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT) {
                float x = event.getX();
                float y = event.getY();
                hovered = hitControl(x, y);
                if (hovered == DIRECTION_PAD) hoveredDirections = dpadInput(x, y);
            }
            invalidate();
            return true;
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (!running) return true;
            if (editing) {
                editTouch(event);
                return true;
            }
            int action = event.getActionMasked();
            int changed = event.getActionIndex();
            if (action == MotionEvent.ACTION_CANCEL) {
                clearControls();
                return true;
            }
            int id = event.getPointerId(changed);
            float x = event.getX(changed);
            float y = event.getY(changed);
            boolean down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN;
            boolean up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP;
            if (down) captured[id] = capture(id, x, y);

            int released = up ? captured[id] : -1;
            if (up) {
                captured[id] = -1;
                if (id == stylusId) stylusId = -1;
            }
            int previousPad = virtualPad;
            int previousTouch = touch;
            int previousActions = heldActions;
            float previousStickX = stickX;
            float previousStickY = stickY;
            virtualPad = 0;
            touch = 0;
            heldActions = 0;
            stickX = 0;
            stickY = 0;
            for (int i = 0; i < event.getPointerCount(); i++) {
                int pointer = event.getPointerId(i);
                int control = captured[pointer];
                float px = event.getX(i);
                float py = event.getY(i);
                if (control == STYLUS) {
                    int sx = clamp((int) ((px - lowerScreen.left) * 256 / lowerScreen.width()), 255);
                    int sy = clamp((int) ((py - lowerScreen.top) * 192 / lowerScreen.height()), 191);
                    virtualPad |= TOUCH;
                    touch = (sx << 16) | sy;
                } else if (control == DIRECTION_PAD) {
                    if (useJoystick) moveStick(px, py);
                    virtualPad |= dpadInput(px, py);
                } else if (control >= 0 && control < STYLUS) {
                    virtualPad |= 1 << control;
                } else if (control >= SPEED_BUTTON && buttons[control].contains(px, py)) {
                    heldActions |= 1 << control;
                }
            }
            if (virtualPad != previousPad || touch != previousTouch) applyInput();
            if (virtualPad != previousPad || heldActions != previousActions
                    || stickX != previousStickX || stickY != previousStickY) invalidate();
            if (released == SPEED_BUTTON && buttons[released].contains(x, y)) toggleFastForward();
            if (released == MENU_BUTTON && buttons[released].contains(x, y)) onBackPressed();
            return true;
        }

        private int capture(int id, float x, float y) {
            int control = hitControl(x, y);
            if (control != -1) return control;
            if (lowerScreen.contains((int) x, (int) y)) {
                if (stylusId != -1) return -1;
                stylusId = id;
                return STYLUS;
            }
            return -1;
        }

        private int hitControl(float x, float y) {
            if (controllerLayout) return buttons[MENU_BUTTON].contains(x, y) ? MENU_BUTTON : -1;
            for (int key = 0; key < buttons.length; key++) {
                if (key == 0 || key == 1 || (key >= 4 && key <= 7) || key == 10 || key == 11) continue;
                if (buttons[key].contains(x, y)) return key;
            }
            // Use the closest face button for touches near its edge. The narrow area
            // between buttons must never fall through to the virtual DS stylus.
            float limit = faceUnit * (overlayControls ? OVERLAY_FACE_HIT_RADIUS : consoleLayout ? 0.74f : 0.69f);
            float bestDistance = limit * limit;
            int closest = -1;
            for (int key : FACE_KEYS) {
                RectF button = buttons[key];
                float dx = x - button.centerX();
                float dy = y - button.centerY();
                float distance = dx * dx + dy * dy;
                if (distance < bestDistance) {
                    bestDistance = distance;
                    closest = key;
                }
            }
            if (closest >= 0) return closest;
            if (overlayControls || consoleLayout) {
                float centerX = buttons[10].centerX();
                float centerY = buttons[0].centerY();
                if (Math.abs(x - centerX) + Math.abs(y - centerY) < faceUnit * 1.23f) return OVERLAY_GAP;
            }
            if (useJoystick) return Math.hypot(x - directionPad.centerX(), y - directionPad.centerY()) <= padUnit * 1.6f
                    ? DIRECTION_PAD : -1;
            boolean onCross = directionPad.contains(x, y) && (Math.abs(x - directionPad.centerX()) <= padUnit * 0.65f
                    || Math.abs(y - directionPad.centerY()) <= padUnit * 0.65f);
            return onCross ? DIRECTION_PAD : -1;
        }

        private int dpadInput(float x, float y) {
            return directions(x - directionPad.centerX(), y - directionPad.centerY(), directionPad.width() * 0.14f);
        }

        private void moveStick(float x, float y) {
            float dx = x - directionPad.centerX();
            float dy = y - directionPad.centerY();
            float scale = padUnit * 0.73f / Math.max(padUnit * 0.73f, (float) Math.hypot(dx, dy));
            stickX = dx * scale;
            stickY = dy * scale;
        }

        private int clamp(int value, int max) {
            return Math.max(0, Math.min(value, max));
        }
    }
}
