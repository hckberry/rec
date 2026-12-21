package dev.gamerecorder;

import net.fabricmc.loader.api.FabricLoader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

final class RecorderConfig {
    int fps = 60, height = 1080, quality = 75, threads = 3;
    boolean drawCursor = true, pbo = true;
    int crf = 26, bitrate = 8;
    String preset = "ultrafast", backend = "auto", ffmpegPath = "";

    static RecorderConfig load() {
        Path p = FabricLoader.getInstance().getConfigDir().resolve("gamerecorder.properties");
        Properties pr = new Properties();
        try {
            if (Files.exists(p)) try (var in = Files.newInputStream(p)) { pr.load(in); }
        } catch (IOException ignored) {}
        RecorderConfig c = new RecorderConfig();
        c.fps = clamp(i(pr, "fps", 60), 1, 120);
        c.height = clamp(i(pr, "height", 1080), 144, 4320);
        c.quality = clamp(i(pr, "quality", 75), 10, 100);
        c.threads = clamp(i(pr, "threads", 3), 1, 8);
        c.bitrate = clamp(i(pr, "bitrate", 8), 1, 100);
        c.crf = clamp(i(pr, "crf", 26), 10, 51);
        c.preset = pr.getProperty("preset", "ultrafast").trim();
        c.backend = pr.getProperty("backend", "auto").trim().toLowerCase();
        c.ffmpegPath = pr.getProperty("ffmpegPath", "").trim();
        c.pbo = !"false".equalsIgnoreCase(pr.getProperty("pbo", "true"));
        c.drawCursor = !"false".equalsIgnoreCase(pr.getProperty("drawCursor", "true"));
        pr.setProperty("fps", "" + c.fps);
        pr.setProperty("height", "" + c.height);
        pr.setProperty("quality", "" + c.quality);
        pr.setProperty("threads", "" + c.threads);
        pr.setProperty("drawCursor", "" + c.drawCursor);
        pr.setProperty("crf", "" + c.crf);
        pr.setProperty("pbo", "" + c.pbo);
        pr.setProperty("bitrate", "" + c.bitrate);
        pr.setProperty("preset", c.preset);
        pr.setProperty("backend", c.backend);
        pr.setProperty("ffmpegPath", c.ffmpegPath);
        try (var out = Files.newOutputStream(p)) {
            pr.store(out, "Game Recorder. backend = auto|native|ffmpeg|avi. pbo = async GPU readback (faster; set false if video is black/garbled). bitrate = Mbps for the hardware encoder (8 = ~60 MB/min). crf = MP4 quality (higher = smaller, 23-30 good). preset = x264 speed (ultrafast..medium). quality = JPEG 10-100 (AVI + pipe). ffmpegPath = optional path to ffmpeg.");
        } catch (IOException ignored) {}
        return c;
    }
    private static int i(Properties p, String k, int d) {
        try { return Integer.parseInt(p.getProperty(k, "" + d).trim()); } catch (Exception e) { return d; }
    }
    private static int clamp(int v, int a, int b) { return Math.max(a, Math.min(b, v)); }
}
