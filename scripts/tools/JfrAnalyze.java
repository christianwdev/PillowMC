import jdk.jfr.consumer.*;
import java.nio.file.*;
import java.util.*;

public class JfrAnalyze {
    public static void main(String[] args) throws Exception {
        Path p = Path.of(args[0]);
        Map<String, Long> selfCpu = new HashMap<>();
        Map<String, Long> inclCpu = new HashMap<>();
        Map<String, Long> allocBytes = new HashMap<>();
        Map<String, Long> threadSamples = new HashMap<>();
        long totalSamples = 0, totalAlloc = 0;
        try (RecordingFile rf = new RecordingFile(p)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String name = e.getEventType().getName();
                if (name.equals("jdk.ExecutionSample")) {
                    RecordedThread t = e.getThread("sampledThread");
                    String tname = t != null ? t.getJavaName() : "?";
                    if (tname.equals("Server thread")) {
                        // check if spinning in pollTask/onSpinWait
                    }
                    RecordedStackTrace st = e.getStackTrace();
                    if (st == null || st.getFrames().isEmpty()) continue;
                    String top = fmt(st.getFrames().get(0));
                    if (top.contains("onSpinWait") || top.contains("ChunkBenchPlugin.runWorldgenBench")) continue;
                    totalSamples++;
                    threadSamples.merge(tname.replaceAll("-\\d+$", "-*"), 1L, Long::sum);
                    selfCpu.merge(top, 1L, Long::sum);
                    Set<String> seen = new HashSet<>();
                    for (RecordedFrame f : st.getFrames()) {
                        String fn = fmt(f);
                        if (seen.add(fn)) inclCpu.merge(fn, 1L, Long::sum);
                    }
                } else if (name.equals("jdk.ObjectAllocationInNewTLAB") || name.equals("jdk.ObjectAllocationOutsideTLAB")) {
                    long sz = e.hasField("allocationSize") ? e.getLong("allocationSize") : 0L;
                    if (e.hasField("tlabSize") && sz == 0) sz = e.getLong("tlabSize");
                    RecordedClass rc = e.getClass("objectClass");
                    String cls = rc != null ? rc.getName() : "?";
                    RecordedStackTrace st = e.getStackTrace();
                    String site = (st != null && !st.getFrames().isEmpty()) ? fmt(st.getFrames().get(0)) : "?";
                    totalAlloc += sz;
                    allocBytes.merge(cls + " @ " + site, sz, Long::sum);
                }
            }
        }
        System.out.println("=== TOTAL NON-SPIN CPU SAMPLES: " + totalSamples + " ===");
        System.out.println("\n--- SAMPLES BY THREAD GROUP ---");
        printTop(threadSamples, totalSamples, 15, false);
        System.out.println("\n--- TOP 30 SELF CPU ---");
        printTop(selfCpu, totalSamples, 30, false);
        System.out.println("\n--- TOP 35 INCLUSIVE CPU (net.minecraft.*) ---");
        Map<String, Long> mcIncl = new HashMap<>();
        inclCpu.forEach((k, v) -> { if (k.startsWith("net.minecraft.")) mcIncl.put(k, v); });
        printTop(mcIncl, totalSamples, 35, false);
        System.out.println("\n--- TOP 25 ALLOCATIONS (total sampled=" + (totalAlloc / (1024*1024)) + " MB) ---");
        printTop(allocBytes, Math.max(1, totalAlloc), 25, true);
    }
    static String fmt(RecordedFrame f) {
        RecordedMethod m = f.getMethod();
        return m.getType().getName() + "." + m.getName();
    }
    static void printTop(Map<String, Long> m, long tot, int n, boolean mb) {
        m.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(n).forEach(e -> {
            double pct = 100.0 * e.getValue() / tot;
            if (mb) System.out.printf("  %5.1f%% (%6.1f MB)  %s%n", pct, e.getValue() / (1024.0 * 1024.0), e.getKey());
            else System.out.printf("  %5.1f%% (%5d)  %s%n", pct, e.getValue(), e.getKey());
        });
    }
}
