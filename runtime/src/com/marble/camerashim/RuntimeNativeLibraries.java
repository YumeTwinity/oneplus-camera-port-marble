package com.marble.camerashim;

public final class RuntimeNativeLibraries {
    private RuntimeNativeLibraries() {}

    public static void preloadLut(String path) {
        System.load(path);
    }
}
