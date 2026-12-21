package dev.gamerecorder;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Minimal MJPEG AVI writer (no native libs, no AWT). Empty chunks = "repeat previous frame". */
final class AviWriter implements FrameSink {
    private static final int MOVI = 220;
    private final FileChannel ch;
    private long pos;
    private int[] offs = new int[8192], sizes = new int[8192];
    private int n;
    private long frames;

    AviWriter(Path p, int w, int h, int fps) throws IOException {
        ch = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        ByteBuffer b = ByteBuffer.allocate(224).order(ByteOrder.LITTLE_ENDIAN);
        fcc(b, "RIFF"); b.putInt(0); fcc(b, "AVI ");
        fcc(b, "LIST"); b.putInt(192); fcc(b, "hdrl");
        fcc(b, "avih"); b.putInt(56);
        b.putInt(1_000_000 / fps); b.putInt(0); b.putInt(0); b.putInt(0x10);
        b.putInt(0); b.putInt(0); b.putInt(1); b.putInt(1 << 20);
        b.putInt(w); b.putInt(h); b.putInt(0); b.putInt(0); b.putInt(0); b.putInt(0);
        fcc(b, "LIST"); b.putInt(116); fcc(b, "strl");
        fcc(b, "strh"); b.putInt(56);
        fcc(b, "vids"); fcc(b, "MJPG"); b.putInt(0); b.putShort((short) 0); b.putShort((short) 0);
        b.putInt(0); b.putInt(1); b.putInt(fps); b.putInt(0); b.putInt(0); b.putInt(1 << 20); b.putInt(-1); b.putInt(0);
        b.putShort((short) 0); b.putShort((short) 0); b.putShort((short) w); b.putShort((short) h);
        fcc(b, "strf"); b.putInt(40);
        b.putInt(40); b.putInt(w); b.putInt(h); b.putShort((short) 1); b.putShort((short) 24);
        fcc(b, "MJPG"); b.putInt(w * h * 3); b.putInt(0); b.putInt(0); b.putInt(0); b.putInt(0);
        fcc(b, "LIST"); b.putInt(0); fcc(b, "movi");
        if (b.position() != 224) throw new IOException("AVI header size bug: " + b.position());
        b.position(0);
        writeFully(b);
        pos = 224;
    }

    @Override public long size() { return pos; }

    @Override public void writeFrame(byte[] jpg, int slots) throws IOException {
        int len = jpg.length, pad = len & 1;
        ByteBuffer b = ByteBuffer.allocate(8 + len + pad).order(ByteOrder.LITTLE_ENDIAN);
        fcc(b, "00dc"); b.putInt(len); b.put(jpg);
        b.position(0);
        writeFully(b);
        add((int) (pos - MOVI), len);
        pos += 8 + len + pad;
        for (int i = 1; i < slots; i++) {
            ByteBuffer e = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            fcc(e, "00dc"); e.putInt(0); e.position(0);
            writeFully(e);
            add((int) (pos - MOVI), 0);
            pos += 8;
        }
        frames += slots;
    }

    @Override public void close() throws IOException {
        ByteBuffer idx = ByteBuffer.allocate(8 + 16 * n).order(ByteOrder.LITTLE_ENDIAN);
        fcc(idx, "idx1"); idx.putInt(16 * n);
        for (int i = 0; i < n; i++) { fcc(idx, "00dc"); idx.putInt(0x10); idx.putInt(offs[i]); idx.putInt(sizes[i]); }
        idx.position(0);
        writeFully(idx);
        long idxStart = pos;
        pos += idx.capacity();
        patch(4, (int) (pos - 8));
        patch(48, (int) frames);
        patch(140, (int) frames);
        patch(216, (int) (idxStart - MOVI));
        ch.close();
    }

    private void add(int off, int size) {
        if (n == offs.length) { offs = java.util.Arrays.copyOf(offs, n * 2); sizes = java.util.Arrays.copyOf(sizes, n * 2); }
        offs[n] = off; sizes[n] = size; n++;
    }
    private void patch(long at, int v) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v);
        b.position(0);
        ch.write(b, at);
    }
    private void writeFully(ByteBuffer b) throws IOException { while (b.hasRemaining()) ch.write(b); }
    private static void fcc(ByteBuffer b, String s) { b.put(s.getBytes(StandardCharsets.US_ASCII)); }
}
