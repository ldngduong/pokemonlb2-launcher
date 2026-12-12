package com.dsemu.drastic.filesystem;

import java.io.File;

public final class NativePathHandle {
    public final String filePath;
    public final String fileName;
    public final int fileFd = -1;

    NativePathHandle(File file) {
        filePath = file.getAbsolutePath();
        fileName = file.getName();
    }
}
