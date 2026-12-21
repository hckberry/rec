package dev.gamerecorder;

import java.io.Closeable;
import java.io.IOException;

interface FrameSink extends Closeable {
    /** Write one JPEG frame that stays on screen for `slots` frame periods. */
    void writeFrame(byte[] jpg, int slots) throws IOException;
    /** Bytes written so far (0 = unlimited, no file splitting). */
    long size();
}
