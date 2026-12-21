package dev.gamerecorder;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Pipes JPEG frames into an external ffmpeg that encodes small H.264 MP4 files. */
final class FfmpegSink implements FrameSink {
    private final Process proc;
    private final OutputStream out;

    FfmpegSink(String ffmpeg, Path outFile, Path log, RecorderConfig c) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-y", "-loglevel", "error",
            "-f", "image2pipe", "-framerate", "" + c.fps, "-c:v", "mjpeg", "-i", "-",
            "-c:v", "libx264", "-preset", c.preset, "-crf", "" + c.crf, "-pix_fmt", "yuv420p",
            "-r", "" + c.fps, "-g", "" + (c.fps * 2), "-threads", "0",
            // fragmented MP4: the file stays playable even if the app is killed mid-recording
            "-movflags", "frag_keyframe+empty_moov+default_base_moof", outFile.toString()));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        proc = pb.start();
        out = new BufferedOutputStream(proc.getOutputStream(), 1 << 20);
    }

    @Override public void writeFrame(byte[] jpg, int slots) throws IOException {
        for (int i = 0; i < slots; i++) out.write(jpg);
    }

    @Override public long size() { return 0; }

    @Override public void close() throws IOException {
        try { out.close(); } catch (IOException ignored) {}
        try {
            if (!proc.waitFor(120, TimeUnit.SECONDS)) proc.destroyForcibly();
        } catch (InterruptedException e) { proc.destroyForcibly(); }
    }
}
