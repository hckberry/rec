package dev.gamerecorder;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** JNI bridge to Android's hardware H.264 encoder (libgamerecorder.so, built from native/gamerecorder.c). */
final class NativeEncoder {
    static String loadError = "";
    private static boolean loaded;

    private NativeEncoder() {}

    static synchronized boolean load() {
        if (loaded) return true;
        String arch = System.getProperty("os.arch", "");
        if (!(arch.contains("aarch64") || arch.contains("arm64"))) { loadError = "not an ARM64 device (" + arch + ")"; return false; }
        try (InputStream in = NativeEncoder.class.getResourceAsStream("/native/arm64-v8a/libgamerecorder.so")) {
            if (in == null) { loadError = "native lib missing in jar (GitHub NDK step failed?)"; return false; }
            Path dir = Path.of(System.getProperty("java.io.tmpdir"), "gamerecorder");
            Files.createDirectories(dir);
            Path f = dir.resolve("libgamerecorder.so");
            Files.copy(in, f, StandardCopyOption.REPLACE_EXISTING);
            f.toFile().setReadable(true, false);
            f.toFile().setExecutable(true, false);
            System.load(f.toString());
            loaded = true;
            return true;
        } catch (Throwable t) {
            loadError = t.toString();
            return false;
        }
    }

    static native long nOpen(String path, int w, int h, int fps, int bitrate);
    /** slot = frame index at the target fps; skipped slots are filled with the previous frame. 0 = ok, negative = error. */
    static native int nWriteFrame(long handle, ByteBuffer rgba, int srcW, int srcH, long slot);
    static native int nClose(long handle);
    static native String nLastError();
}
