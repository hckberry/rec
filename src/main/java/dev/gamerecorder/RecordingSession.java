package dev.gamerecorder;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.stb.STBIWriteCallback;
import org.lwjgl.stb.STBImageWrite;
import org.lwjgl.system.MemoryUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

final class RecordingSession {
    private record Frame(ByteBuffer buf, int w, int h, int slots, int cx, int cy, boolean cursor, long slot) {}
    private record Encoded(byte[] jpg, int slots) {}

    private static final long PART_LIMIT = 3_500_000_000L; // AVI max is 4 GB, so split into parts
    private static final String[] CURSOR = {
        "X", "XX", "XWX", "XWWX", "XWWWX", "XWWWWX", "XWWWWWX", "XWWWWWWX", "XWWWWWWWX",
        "XWWWWWXXXXX", "XWWXWWX", "XWX XWWX", "XX  XWWX", "X    XWWX", "     XWWX", "      XX"
    };

    private final RecorderConfig cfg;
    private final Path baseNoExt;
    private final int outW, outH;
    private final ExecutorService pool;
    private final BlockingQueue<Future<Encoded>> queue = new LinkedBlockingQueue<>();
    private final BlockingQueue<ByteBuffer> free = new LinkedBlockingQueue<>();
    private final Thread writer;
    private final long nativeHandle;
    private final String ffmpeg, ext;
    private final long startNanos = System.nanoTime();
    private final AtomicLong realFrames = new AtomicLong(), slotsWritten = new AtomicLong();
    private volatile boolean closing;
    private long slots;
    private int parts = 1;
    volatile boolean failed;
    volatile String error;

    // --- native (hardware) path state: constant-fps slots + async PBO readback ---
    private static final int PBO_N = 4;
    private long lastSlot = -1;
    private boolean usePbo;
    private int[] pbo;
    private int pboW, pboH, pboPending, pboTail, pboNext, pboOk;
    private final long[] pSlot = new long[PBO_N];
    private final int[] pCx = new int[PBO_N], pCy = new int[PBO_N];
    private final boolean[] pCur = new boolean[PBO_N];

    RecordingSession(MinecraftClient mc, RecorderConfig cfg) throws IOException {
        this.cfg = cfg;
        Framebuffer fb = mc.getFramebuffer();
        int sw = fb.textureWidth, sh = fb.textureHeight;
        outH = Math.max(16, Math.min(cfg.height, sh) & ~15);
        outW = Math.max(16, (int) Math.round(sw * (double) outH / sh) & ~15);
        Path dir = FabricLoader.getInstance().getGameDir().resolve("recordings");
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        baseNoExt = dir.resolve("recording_" + stamp);
        for (int i = 0; i < cfg.threads + 3; i++) free.add(MemoryUtil.memAlloc(sw * sh * 4));
        boolean wantNative = !cfg.backend.equals("avi") && !cfg.backend.equals("ffmpeg");
        long nh = 0;
        if (wantNative) {
            if (NativeEncoder.load()) {
                nh = NativeEncoder.nOpen(baseNoExt + ".mp4", outW, outH, cfg.fps, cfg.bitrate * 1_000_000);
                if (nh == 0) diag.append("native: ").append(NativeEncoder.nLastError()).append("; ");
            } else {
                diag.append("native: ").append(NativeEncoder.loadError).append("; ");
            }
        }
        if (nh == 0 && cfg.backend.equals("native")) { freeBuffers(); throw new IOException(diag.toString()); }
        this.nativeHandle = nh;
        this.usePbo = nh != 0 && cfg.pbo;
        this.ffmpeg = (nh != 0 || cfg.backend.equals("avi") || cfg.backend.equals("native")) ? null : findFfmpeg();
        if (ffmpeg == null && nh == 0 && cfg.backend.equals("ffmpeg")) { freeBuffers(); throw new IOException("ffmpeg not found: " + diag); }
        this.ext = (nh != 0 || ffmpeg != null) ? ".mp4" : ".avi";
        if (nh == 0 && ffmpeg == null) {
            // Helper for converting the big AVIs to small MP4s afterwards in Termux: sh convert.sh
            try {
                Files.writeString(baseNoExt.getParent().resolve("convert.sh"),
                    "#!/bin/sh\ncd \"$(dirname \"$0\")\" || exit 1\nfor f in *.avi; do\n  [ -f \"$f\" ] || continue\n"
                    + "  ffmpeg -y -i \"$f\" -c:v libx264 -preset veryfast -crf 26 -pix_fmt yuv420p \"${f%.avi}.mp4\" && rm \"$f\"\ndone\necho done\n");
            } catch (IOException ignored) {}
        }
        pool = Executors.newFixedThreadPool(nh != 0 ? 1 : cfg.threads, r -> {
            Thread t = new Thread(r, "GameRecorder-encoder");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        });
        if (nh != 0) {
            writer = null;
        } else {
            FrameSink first = openSink(1);
            writer = new Thread(() -> writeLoop(first), "GameRecorder-writer");
            writer.setDaemon(true);
            writer.start();
        }
    }

    private void freeBuffers() {
        ByteBuffer b;
        while ((b = free.poll()) != null) MemoryUtil.memFree(b);
    }

    String describe() {
        return outW + "x" + outH + " @" + cfg.fps + "fps, "
            + (nativeHandle != 0 ? "MP4/H.264 hardware encoder, " + (usePbo ? "async readback" : "sync readback") : ffmpeg != null ? "MP4/H.264 via ffmpeg" : "AVI fallback (" + diag + ")")
            + " -> " + baseNoExt.getParent() + " (" + baseNoExt.getFileName() + ext + ")";
    }

    private Path part(int n) {
        return Path.of(baseNoExt + (n == 1 ? "" : "_part" + n) + ext);
    }

    private FrameSink openSink(int n) throws IOException {
        if (ffmpeg != null)
            return new FfmpegSink(ffmpeg, part(n), baseNoExt.getParent().resolve("ffmpeg.log"), cfg);
        return new AviWriter(part(n), outW, outH, cfg.fps);
    }

    private final StringBuilder diag = new StringBuilder();

    private boolean runs(String c) {
        try {
            Process p = new ProcessBuilder(c, "-version").redirectErrorStream(true).start();
            boolean done = p.waitFor(20, TimeUnit.SECONDS);
            String out = "";
            try {
                int n = Math.min(p.getInputStream().available(), 120);
                out = new String(p.getInputStream().readNBytes(n)).trim().replace('\n', ' ');
            } catch (Exception ignored) {}
            if (done && p.exitValue() == 0) return true;
            diag.append(Path.of(c).getFileName()).append(done ? " exit code " + p.exitValue() : " timed out")
                .append(out.isEmpty() ? "" : " [" + out + "]").append("; ");
            p.destroyForcibly();
        } catch (Exception e) {
            diag.append(e.getMessage()).append("; ");
        }
        return false;
    }

    private String findFfmpeg() {
        Path gd = FabricLoader.getInstance().getGameDir();
        java.util.List<Path> files = new java.util.ArrayList<>();
        if (!cfg.ffmpegPath.isEmpty()) files.add(Path.of(cfg.ffmpegPath));
        files.add(gd.resolve("ffmpeg").resolve("ffmpeg"));
        files.add(gd.resolve("ffmpeg").resolve("ffmpeg.exe"));
        for (Path f : files) {
            if (!Files.isRegularFile(f)) continue;
            f.toFile().setExecutable(true, false);
            if (runs(f.toString())) return f.toString();
            // Shared storage on Android is usually "noexec": copy into the launcher's private folder and run it there.
            String[] dirs = { System.getProperty("java.io.tmpdir"), System.getProperty("user.home"), System.getenv("HOME") };
            for (String d : dirs) {
                if (d == null || d.isEmpty()) continue;
                try {
                    Path dir = Path.of(d, "gamerecorder");
                    Files.createDirectories(dir);
                    Path t = dir.resolve("ffmpeg");
                    if (!Files.exists(t) || Files.size(t) != Files.size(f))
                        Files.copy(f, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    t.toFile().setExecutable(true, false);
                    if (runs(t.toString())) return t.toString();
                } catch (Exception e) {
                    diag.append(d).append(": ").append(e).append("; ");
                }
            }
        }
        if (runs("ffmpeg")) return "ffmpeg";
        if (diag.length() == 0) diag.append("no file found at <game folder>/ffmpeg/ffmpeg");
        return null;
    }

    /** Runs on the render thread right after each frame is drawn. */
    void onFrame(MinecraftClient mc) {
        if (failed || closing) return;
        if (nativeHandle != 0) { onFrameNative(mc); return; }
        long due = (System.nanoTime() - startNanos) * cfg.fps / 1_000_000_000L + 1 - slots;
        if (due <= 0) return;
        ByteBuffer buf = free.poll();
        if (buf == null) return; // encoder is behind: skip, the next frame covers the gap
        Framebuffer fb = mc.getFramebuffer();
        int w = fb.textureWidth, h = fb.textureHeight, need = w * h * 4;
        if (buf.capacity() < need) { MemoryUtil.memFree(buf); buf = MemoryUtil.memAlloc(need); }
        buf.clear();
        buf.limit(need);

        int prev = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fb.fbo);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prev);

        boolean cur = cfg.drawCursor && mc.currentScreen != null;
        int cx = 0, cy = 0;
        if (cur) {
            cx = (int) (mc.mouse.getX() * w / (double) mc.getWindow().getWidth());
            cy = (int) (mc.mouse.getY() * h / (double) mc.getWindow().getHeight());
        }
        Frame f = new Frame(buf, w, h, (int) due, cx, cy, cur, 0L);
        slots += due;
        queue.add(pool.submit(() -> encode(f)));
    }

    // ---------------- native path: constant-fps capture ----------------

    private void onFrameNative(MinecraftClient mc) {
        long slot = (System.nanoTime() - startNanos) * cfg.fps / 1_000_000_000L;
        if (slot <= lastSlot) return; // already captured this 1/fps slot
        Framebuffer fb = mc.getFramebuffer();
        int w = fb.textureWidth, h = fb.textureHeight;
        boolean cur = cfg.drawCursor && mc.currentScreen != null;
        int cx = 0, cy = 0;
        if (cur) {
            cx = (int) (mc.mouse.getX() * w / (double) mc.getWindow().getWidth());
            cy = (int) (mc.mouse.getY() * h / (double) mc.getWindow().getHeight());
        }
        if (usePbo) {
            try {
                pboIssue(fb, w, h, slot, cx, cy, cur);
                lastSlot = slot;
                return;
            } catch (Throwable t) {
                usePbo = false; // fall back to plain synchronous readback
                try { flushPbos(); } catch (Throwable ignored) {}
                try { freePbos(); } catch (Throwable ignored) {}
            }
        }
        ByteBuffer buf = acquire(w, h);
        if (buf == null) return; // encoder thread is behind: this slot gets filled with a duplicate
        int prev = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fb.fbo);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prev);
        lastSlot = slot;
        submitNative(buf, w, h, slot, cx, cy, cur);
    }

    private ByteBuffer acquire(int w, int h) {
        ByteBuffer buf = free.poll();
        if (buf == null) return null;
        int need = w * h * 4;
        if (buf.capacity() < need) { MemoryUtil.memFree(buf); buf = MemoryUtil.memAlloc(need); }
        buf.clear();
        buf.limit(need);
        return buf;
    }

    private void submitNative(ByteBuffer buf, int w, int h, long slot, int cx, int cy, boolean cur) {
        Frame f = new Frame(buf, w, h, 1, cx, cy, cur, slot);
        pool.submit(() -> nativeWrite(f));
    }

    private void pboIssue(Framebuffer fb, int w, int h, long slot, int cx, int cy, boolean cur) {
        if (pbo == null || w != pboW || h != pboH) {
            if (pbo != null) flushPbos();
            freePbos();
            pbo = new int[PBO_N];
            for (int i = 0; i < PBO_N; i++) {
                pbo[i] = GL15.glGenBuffers();
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[i]);
                GL15.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, (long) w * h * 4, GL15.GL_STREAM_READ);
            }
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            pboW = w; pboH = h; pboPending = 0; pboTail = 0; pboNext = 0;
        }
        int prev = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fb.fbo);
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[pboNext]);
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
        GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, 0L); // async: returns immediately
        GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prev);
        pSlot[pboNext] = slot; pCx[pboNext] = cx; pCy[pboNext] = cy; pCur[pboNext] = cur;
        pboNext = (pboNext + 1) % PBO_N;
        pboPending++;
        if (pboPending > 2) retrievePbo(); // the oldest read was issued 2 frames ago, so it is finished: no GPU stall
    }

    private void flushPbos() {
        while (pboPending > 0) retrievePbo();
    }

    private void retrievePbo() {
        int i = pboTail;
        pboTail = (pboTail + 1) % PBO_N;
        pboPending--;
        ByteBuffer buf = acquire(pboW, pboH);
        if (buf == null) return; // encoder behind: drop this frame, the gap is filled with a duplicate
        int need = pboW * pboH * 4;
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo[i]);
        ByteBuffer mapped = org.lwjgl.opengl.GL30.glMapBufferRange(GL21.GL_PIXEL_PACK_BUFFER, 0, need, org.lwjgl.opengl.GL30.GL_MAP_READ_BIT);
        if (mapped == null) {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            free.offer(buf);
            throw new IllegalStateException("PBO map failed");
        }
        MemoryUtil.memCopy(MemoryUtil.memAddress(mapped), MemoryUtil.memAddress(buf), need);
        boolean black = false;
        if (pboOk < 100) { // safety net: if the first frames are all black, async readback is not working here
            boolean any = false;
            for (int k = 0; k + 3 < need && !any; k += 4099) any = (mapped.get(k) | mapped.get(k + 1) | mapped.get(k + 2)) != 0;
            if (any) pboOk = 100; else if (++pboOk >= 6) black = true;
        }
        GL15.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
        GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
        if (black) { free.offer(buf); throw new IllegalStateException("PBO frames are black"); }
        submitNative(buf, pboW, pboH, pSlot[i], pCx[i], pCy[i], pCur[i]);
    }

    private void freePbos() {
        if (pbo != null) { GL15.glDeleteBuffers(pbo); pbo = null; }
        pboPending = 0;
    }

    private void nativeWrite(Frame f) {
        try {
            if (f.cursor) drawCursorRgba(f);
            int r = NativeEncoder.nWriteFrame(nativeHandle, f.buf, f.w, f.h, f.slot());
            if (r < 0) { error = NativeEncoder.nLastError(); failed = true; }
            else realFrames.incrementAndGet();
        } catch (Throwable t) {
            error = String.valueOf(t);
            failed = true;
        } finally {
            free.offer(f.buf);
        }
    }

    private void drawCursorRgba(Frame f) {
        int s = Math.max(1, f.h / 540);
        for (int r = 0; r < CURSOR.length; r++) {
            String row = CURSOR[r];
            for (int c = 0; c < row.length(); c++) {
                char ch = row.charAt(c);
                if (ch != 'X' && ch != 'W') continue;
                byte v = (byte) (ch == 'W' ? 255 : 0);
                for (int dy = 0; dy < s; dy++) for (int dx = 0; dx < s; dx++) {
                    int px = f.cx + c * s + dx, py = f.cy + r * s + dy;
                    if (px < 0 || py < 0 || px >= f.w || py >= f.h) continue;
                    int i = ((f.h - 1 - py) * f.w + px) * 4; // GL buffer is bottom-up
                    f.buf.put(i, v); f.buf.put(i + 1, v); f.buf.put(i + 2, v);
                }
            }
        }
    }

    private Encoded encode(Frame f) {
        ByteBuffer rgb = MemoryUtil.memAlloc(outW * outH * 3);
        STBIWriteCallback cb = null;
        try {
            byte[] srcRow = new byte[f.w * 4];
            byte[] dst = new byte[outW * 3];
            int[] xmap = new int[outW];
            for (int x = 0; x < outW; x++) xmap[x] = Math.min(f.w - 1, (int) ((long) x * f.w / outW));
            int last = -1;
            for (int y = 0; y < outH; y++) {
                int sy = Math.min(f.h - 1, (int) ((long) y * f.h / outH));
                if (sy != last) {
                    f.buf.get((f.h - 1 - sy) * f.w * 4, srcRow); // GL rows are bottom-up
                    for (int x = 0, o = 0; x < outW; x++) {
                        int s = xmap[x] * 4;
                        dst[o++] = srcRow[s]; dst[o++] = srcRow[s + 1]; dst[o++] = srcRow[s + 2];
                    }
                    last = sy;
                }
                rgb.put(y * outW * 3, dst);
            }
            if (f.cursor) drawCursor(rgb, (int) ((long) f.cx * outW / f.w), (int) ((long) f.cy * outH / f.h));

            ByteArrayOutputStream out = new ByteArrayOutputStream(outW * outH / 6);
            cb = STBIWriteCallback.create((ctx, data, size) -> {
                byte[] t = new byte[size];
                MemoryUtil.memByteBuffer(data, size).get(t);
                out.write(t, 0, size);
            });
            if (STBImageWrite.stbi_write_jpg_to_func(cb, 0L, outW, outH, 3, rgb, cfg.quality) == 0)
                throw new IllegalStateException("JPEG encode failed");
            return new Encoded(out.toByteArray(), f.slots);
        } finally {
            if (cb != null) cb.free();
            MemoryUtil.memFree(rgb);
            free.offer(f.buf);
        }
    }

    private void drawCursor(ByteBuffer rgb, int ox, int oy) {
        int s = Math.max(1, outH / 540);
        for (int r = 0; r < CURSOR.length; r++) {
            String row = CURSOR[r];
            for (int c = 0; c < row.length(); c++) {
                char ch = row.charAt(c);
                if (ch != 'X' && ch != 'W') continue;
                byte v = (byte) (ch == 'W' ? 255 : 0);
                for (int dy = 0; dy < s; dy++) for (int dx = 0; dx < s; dx++) {
                    int px = ox + c * s + dx, py = oy + r * s + dy;
                    if (px < 0 || py < 0 || px >= outW || py >= outH) continue;
                    int i = (py * outW + px) * 3;
                    rgb.put(i, v); rgb.put(i + 1, v); rgb.put(i + 2, v);
                }
            }
        }
    }

    private void writeLoop(FrameSink w) {
        try {
            while (!(closing && queue.isEmpty())) {
                Future<Encoded> fut = queue.poll(50, TimeUnit.MILLISECONDS);
                if (fut == null) continue;
                Encoded e = fut.get();
                w.writeFrame(e.jpg(), e.slots());
                realFrames.incrementAndGet();
                slotsWritten.addAndGet(e.slots());
                if (w.size() > PART_LIMIT) {
                    w.close();
                    w = openSink(++parts);
                }
            }
        } catch (Throwable t) {
            error = String.valueOf(t.getCause() != null ? t.getCause() : t);
            failed = true;
        } finally {
            try { w.close(); } catch (Exception ignored) {}
        }
    }

    String stop() {
        if (nativeHandle != 0 && pbo != null) {
            try { flushPbos(); } catch (Throwable ignored) {}
            try { freePbos(); } catch (Throwable ignored) {}
        }
        closing = true;
        if (nativeHandle != 0) {
            pool.shutdown();
            try { pool.awaitTermination(60, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            NativeEncoder.nClose(nativeHandle);
        } else {
            try { writer.join(120_000); } catch (InterruptedException ignored) {}
            pool.shutdown();
            try { pool.awaitTermination(30, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
        ByteBuffer b;
        while ((b = free.poll()) != null) MemoryUtil.memFree(b);
        long real = realFrames.get(), total = nativeHandle != 0 ? lastSlot + 1 : slotsWritten.get();
        return "Recording saved (" + parts + " file" + (parts > 1 ? "s" : "") + ") in " + baseNoExt.getParent()
            + " | " + real + " unique frames of " + total + " ("
            + String.format("%.1f", total / (double) cfg.fps) + "s), avg "
            + String.format("%.1f", real * cfg.fps / (double) Math.max(1, total)) + " real fps";
    }
}
