package com.dsemu.drastic;

/** JNI declarations for the local DraStic ARM64 binary used in the embedding test. */
public final class DraSticJNI {
    static { System.loadLibrary("drastic_arm64"); }

    public static native void onInit(Object activity, int version, int api);
    public static native String getVersionString(int mode);
    public static native boolean startGame(String rom, int slot, long config, int benchmark, boolean cached, long clock);
    public static native void setFirmwareUserdata(String name, int config);
    public static native void setAutosaveInterval(int interval);
    public static native void setAudioVolume(int volume);
    public static native void applyConfig(long flags);
    public static native void pauseSystem(int paused);
    public static native void quitSystem();
    public static native void releaseSystem();
    public static native int getFrameInfo();
    public static native void renderFrame(int topTexture, int bottomTexture, boolean swapScreens);
    public static native int updateFrame(int pad, int coordinates, int turboButtons);
    public static native void updateInput(int pad, int coordinates, int turboButtons);
    public static native boolean luaIsActive();

    private DraSticJNI() {}
}
