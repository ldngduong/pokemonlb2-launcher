package com.dsemu.drastic.filesystem;

import java.io.File;
import java.io.IOException;

public final class DraSticPathCache {
    private static File data;
    private static File rom;

    public static void configure(File dataDir, File romFile) {
        data = dataDir;
        rom = romFile;
    }

    public static NativePathHandle open(String path, String mode) {
        File file = resolve(path);
        if (file == null || (file.equals(rom) && !mode.equals("r") && !mode.equals("rb"))) return null;
        if (mode.startsWith("w") || mode.startsWith("a")) file.getParentFile().mkdirs();
        return new NativePathHandle(file);
    }

    public static boolean rename(String from, String to) {
        File source = resolve(from);
        File destination = resolve(to);
        return source != null && destination != null && !source.equals(rom) && !destination.equals(rom)
                && source.renameTo(destination);
    }

    public static boolean remove(String path) {
        File file = resolve(path);
        return file != null && !file.equals(rom) && file.delete();
    }

    private static File resolve(String supplied) {
        if (data == null || rom == null || supplied == null || supplied.isEmpty()) return null;
        try {
            if (supplied.equals(rom.getAbsolutePath())) return rom;
            String path = supplied;
            if (path.startsWith("DraStic/") || path.startsWith("User/")) {
                path = path.substring(path.indexOf('/') + 1);
            }
            File file = path.startsWith("/") ? new File(path) : new File(data, path);
            file = file.getCanonicalFile();
            return file.getPath().startsWith(data.getCanonicalPath() + "/") ? file : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private DraSticPathCache() {}
}
