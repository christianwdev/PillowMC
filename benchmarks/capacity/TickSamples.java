import java.nio.file.Path;
import java.util.TreeMap;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

/** Attribute each sampled server-thread stack once, to the calling workload.
 * Listener work is charged to the action that fired the event. */
class TickSamples {
    static String bucket(RecordedStackTrace stack) {
        if (stack == null) return "other";
        String group = "other";
        for (RecordedFrame frame : stack.getFrames()) {
            var method = frame.getMethod();
            String type = method.getType().getName();
            String name = method.getName();
            if (type.equals("dev.pillowmc.capacity.CapacityProbe$Station")) {
                if (name.equals("edit")) return "edits";
                if (name.equals("scan")) return "scans";
                if (name.equals("switchLines")) return "redstone";
            }
            if (type.equals("dev.pillowmc.capacity.FullWork") ||
                    type.equals("dev.pillowmc.capacity.CapacityProbe") && name.equals("query")) return "pluginCalls";
            if (type.endsWith(".RedStoneWireBlock") || type.endsWith(".CraftBlock") && name.equals("setType"))
                group = "redstone";
            if (type.endsWith(".HopperBlockEntity")) return "hoppers";
            if (type.endsWith(".ServerLevel") && name.equals("tickNonPassenger")) return "entities";
            if (type.endsWith(".ChunkMap") || type.endsWith(".PlayerChunkSender") ||
                    type.endsWith(".ServerChunkCache") || type.contains(".network.")) {
                if (group.equals("other")) group = "chunksAndNetwork";
            }
            if (type.endsWith(".CraftTask") && group.equals("other")) group = "scheduler";
        }
        return group;
    }

    public static void main(String[] args) throws Exception {
        var counts = new TreeMap<String, Integer>();
        try (var file = new RecordingFile(Path.of(args[0]))) {
            while (file.hasMoreEvents()) {
                var e = file.readEvent();
                if (!e.getEventType().getName().equals("jdk.ExecutionSample")) continue;
                if (!"Server thread".equals(e.getThread("sampledThread").getJavaName())) continue;
                counts.merge(bucket(e.getStackTrace()), 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) throw new IllegalArgumentException("No server thread samples");
        System.out.println(counts.entrySet().stream().map(e -> "\"" + e.getKey() + "\":" + e.getValue())
                .collect(java.util.stream.Collectors.joining(",", "{", "}")));
    }
}
