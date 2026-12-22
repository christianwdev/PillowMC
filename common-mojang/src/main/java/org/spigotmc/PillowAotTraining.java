package org.spigotmc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.LongAdder;

/**
 * Tracks how much world generation the startup cache learned from. A cache recorded while the server barely ran makes
 * every later launch slower than one recorded during real generation, so a busy session on such a cache asks the next
 * launch to record a new one. The bootstrap launcher does the recording and keeps whichever cache learned from more.
 */
public final class PillowAotTraining {
    /** Smaller sessions are not worth recording again for. */
    private static final long MIN_SESSION_CHUNKS = 16_000L;
    /** More training than this no longer helps. On a Ryzen 9 9900X, 17,000 chunks still gave a 7% slower cache than 99,000. */
    private static final long WELL_TRAINED_CHUNKS = 64_000L;
    private static final LongAdder GENERATED = new LongAdder();

    private PillowAotTraining() {}

    public static void chunkGenerated() {
        GENERATED.increment();
    }

    /** @param ready whether the server finished starting; a failed start teaches the cache nothing, so it is not counted */
    public static void onServerStop(boolean ready) {
        String session = System.getProperty("pillowmc.aotSession");
        String file = System.getProperty("pillowmc.aotFile");
        if (!ready || session == null || file == null) return;
        try {
            finishSession(Path.of(file), session.equals("record"), GENERATED.sum());
        } catch (IOException | RuntimeException ignored) {
            // The cache only affects speed, and the folder may be read-only.
        }
    }

    static void finishSession(Path cache, boolean recording, long generated) throws IOException {
        Path chunks = cache.resolveSibling(cache.getFileName() + ".chunks");
        if (recording) {
            Files.writeString(chunks, Long.toString(generated));
        } else if (generated >= MIN_SESSION_CHUNKS) {
            long trained = 0L;
            try {
                trained = Long.parseLong(Files.readString(chunks).trim());
            } catch (IOException | NumberFormatException unknown) {
                // Treat a cache of unknown origin as untrained.
            }
            // Recording costs one slower launch, so only do it for a clear improvement.
            if (trained < WELL_TRAINED_CHUNKS && generated / 3L >= trained) {
                Files.writeString(cache.resolveSibling(cache.getFileName() + ".retrain"), "");
            }
        }
    }
}
