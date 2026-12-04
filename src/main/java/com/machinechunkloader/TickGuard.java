package com.machinechunkloader;

import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

/**
 * Protects the server from a machine whose tick never returns.
 *
 * <p>Java cannot safely stop a running thread, so a machine stuck in an endless loop cannot be cut off mid-tick.
 * Instead a background thread watches every tick this mod makes. When one runs longer than {@code hangSeconds}, it
 * logs where the server is stuck and writes the machine's position to {@code config/machinechunkloader-quarantine.txt}
 * right away, before Minecraft's own watchdog stops the server. Quarantined positions are never tracked or ticked
 * again, so a bad block can freeze the server at most once. If the tick does finish late, the machine is dropped at
 * once without a restart.
 */
final class TickGuard {

    private static final Logger LOG = LogUtils.getLogger();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final Set<String> QUARANTINED = ConcurrentHashMap.newKeySet();
    private static final Object FILE_LOCK = new Object();

    // What the server thread is ticking right now. startNanos is written last and read first.
    private static volatile String currentDimension;
    private static volatile long currentPos;
    private static volatile String currentType;
    private static volatile Thread currentThread;
    private static volatile long currentLimitNanos;
    private static volatile long startNanos;

    private static long lastFlaggedStart;
    private static Thread watchdog;
    private static boolean loaded;

    private TickGuard() {}

    private static Path file() {
        return FMLPaths.CONFIGDIR.get().resolve("machinechunkloader-quarantine.txt");
    }

    static String key(String dimension, long pos) {
        return dimension + " " + BlockPos.getX(pos) + " " + BlockPos.getY(pos) + " " + BlockPos.getZ(pos);
    }

    /** Reads the quarantine file. Lines are {@code dimension x y z [anything else]}; {@code #} starts a comment. */
    static void load() {
        synchronized (FILE_LOCK) {
            loaded = true;
            QUARANTINED.clear();
            Path f = file();
            if (!Files.exists(f)) return;
            try {
                for (String raw : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    String line = raw.strip();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    String[] parts = line.split("\\s+");
                    if (parts.length < 4) continue;
                    try {
                        Integer.parseInt(parts[1]);
                        Integer.parseInt(parts[2]);
                        Integer.parseInt(parts[3]);
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    QUARANTINED.add(parts[0] + " " + parts[1] + " " + parts[2] + " " + parts[3]);
                }
            } catch (IOException e) {
                LOG.error("Could not read {}", f, e);
            }
            if (!QUARANTINED.isEmpty()) LOG.info("{} machine positions are quarantined and will not be ticked", QUARANTINED.size());
        }
    }

    static boolean isQuarantined(String dimension, long pos) {
        if (!loaded) load();
        return !QUARANTINED.isEmpty() && QUARANTINED.contains(key(dimension, pos));
    }

    /** Adds a position to the quarantine and to the file. Safe to call from any thread. */
    static void quarantine(String key, String typeId, String reason) {
        if (!QUARANTINED.add(key)) return;
        synchronized (FILE_LOCK) {
            Path f = file();
            try {
                if (!Files.exists(f)) {
                    Files.writeString(f, """
                            # Machine Chunk Loader quarantine. Machines at these positions are never kept loaded or ticked.
                            # Added automatically when a machine's tick hangs. Delete a line (or run
                            # /machineloader quarantine clear) to let that position be tracked again.
                            # dimension x y z  block entity  reason  time
                            """, StandardCharsets.UTF_8);
                }
                String line = key + "  " + (typeId == null ? "?" : typeId) + "  " + reason + "  " + LocalDateTime.now().format(TIME) + "\n";
                Files.writeString(f, line, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            } catch (IOException e) {
                LOG.error("Could not write {}", f, e);
            }
        }
    }

    static List<String> list() {
        List<String> out = new ArrayList<>(QUARANTINED);
        out.sort(null);
        return out;
    }

    /** Empties the quarantine and deletes the file. Returns how many entries were removed. */
    static int clear() {
        synchronized (FILE_LOCK) {
            int n = QUARANTINED.size();
            QUARANTINED.clear();
            try {
                Files.deleteIfExists(file());
            } catch (IOException e) {
                LOG.error("Could not delete {}", file(), e);
            }
            return n;
        }
    }

    // ------------------------------------------------------------------ hang watchdog

    /** Called around every tick this mod makes, so it allocates nothing. */
    static void begin(String dimension, long pos, String typeId, int hangSeconds) {
        currentDimension = dimension;
        currentPos = pos;
        currentType = typeId;
        currentThread = Thread.currentThread();
        currentLimitNanos = hangSeconds * 1_000_000_000L;
        startNanos = System.nanoTime();
        if (watchdog == null) startWatchdog();
    }

    static void end() {
        startNanos = 0;
    }

    private static synchronized void startWatchdog() {
        if (watchdog != null) return;
        Thread t = new Thread(TickGuard::watch, "Machine Chunk Loader watchdog");
        t.setDaemon(true);
        t.start();
        watchdog = t;
    }

    private static void watch() {
        while (true) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            long start = startNanos;
            if (start == 0 || start == lastFlaggedStart) continue;
            long limit = currentLimitNanos;
            String key = key(currentDimension, currentPos);
            String type = currentType;
            Thread thread = currentThread;
            long elapsed = System.nanoTime() - start;
            if (elapsed < limit || startNanos != start) continue;
            lastFlaggedStart = start;

            quarantine(key, type, "hung for over " + (limit / 1_000_000_000L) + "s");
            StringBuilder trace = new StringBuilder();
            if (thread != null) {
                for (StackTraceElement e : thread.getStackTrace()) trace.append("\n\tat ").append(e);
            }
            LOG.error("Machine {} at {} has been ticking for {} seconds and looks stuck. It is now quarantined in {} and will never "
                            + "be ticked by this mod again. If Minecraft's watchdog stops the server, restart it and the server will "
                            + "skip this block. Server thread is at:{}",
                    type, key, elapsed / 1_000_000_000L, file().getFileName(), trace);
        }
    }
}
