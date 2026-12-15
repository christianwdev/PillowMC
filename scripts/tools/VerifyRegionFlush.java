import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

/** Check both serial and parallel flushes using disposable test regions. */
public final class VerifyRegionFlush {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path dir = Files.createTempDirectory(Path.of("."), "verify-region-flush-");
        var info = new RegionStorageInfo("test", Level.OVERWORLD, "chunk");
        var calls = new AtomicIntegerArray(19);
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var rfsCtor = RegionFileStorage.class.getDeclaredConstructor(RegionStorageInfo.class, Path.class, boolean.class);
        rfsCtor.setAccessible(true);
        try (var storage = rfsCtor.newInstance(info, dir, false);
             var executor = Executors.newSingleThreadExecutor()) {
            storage.flush();
            for (int i = 0; i < calls.length(); ++i) {
                int index = i;
                var file = new RegionFile(info, dir.resolve("r." + i + ".0.mca"), dir, false) {
                    @Override
                    public void flush() throws IOException {
                        calls.incrementAndGet(index);
                        if (index == 1) {
                            started.countDown();
                            try {
                                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Timed out");
                            } catch (InterruptedException e) {
                                throw new AssertionError(e);
                            }
                        }
                        if (index == 0 || index == 9) throw new IOException("region " + index);
                        super.flush();
                    }
                };
                storage.regionCache.put(i, Optional.of(file));
            }
            storage.regionCache.put(-1, Optional.empty());
            var result = executor.submit(() -> {
                try {
                    storage.flush();
                    throw new AssertionError("Lost flush failures");
                } catch (IOException e) {
                    return e;
                }
            });
            try {
                if (!started.await(10, TimeUnit.SECONDS) || result.isDone()) {
                    throw new AssertionError("Flush did not wait for all workers");
                }
            } finally {
                resume.countDown();
            }
            IOException error = result.get(10, TimeUnit.SECONDS);
            if (!"region 0".equals(error.getMessage()) || error.getSuppressed().length != 1
                    || !"region 9".equals(error.getSuppressed()[0].getMessage())) throw error;
            for (int i = 0; i < calls.length(); ++i) {
                if (calls.get(i) != 1) throw new AssertionError("Wrong flush count for " + i);
            }
            System.out.println("Verified 19 region flushes, delayed completion and both I/O failures");
        } finally {
            Util.shutdownExecutors();
            for (int i = 0; i < calls.length(); i++) Files.deleteIfExists(dir.resolve("r." + i + ".0.mca"));
            Files.delete(dir);
        }
    }
}
