package dev.gamerecorder;

import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

public final class Recorder {
    private static RecordingSession session;

    private Recorder() {}

    public static synchronized String start(MinecraftClient mc) {
        if (session != null) return "Already recording.";
        try {
            session = new RecordingSession(mc, RecorderConfig.load());
            return "Recording started -> " + session.describe();
        } catch (Throwable t) {
            session = null;
            return "Could not start recording: " + t;
        }
    }

    public static synchronized String stop() {
        if (session == null) return "Not recording.";
        RecordingSession s = session;
        session = null;
        return s.stop();
    }

    public static synchronized String status() {
        return session == null ? "Not recording." : "Recording: " + session.describe();
    }

    public static void onFrame(MinecraftClient mc) {
        RecordingSession s = session;
        if (s == null) return;
        s.onFrame(mc);
        if (s.failed) {
            String msg = "Recording error: " + s.error + " | " + stop();
            mc.inGameHud.getChatHud().addMessage(Text.literal(msg));
        }
    }
}
