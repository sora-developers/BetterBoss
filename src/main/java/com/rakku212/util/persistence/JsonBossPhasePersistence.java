package com.rakku212.util.persistence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

public final class JsonBossPhasePersistence {

    public record BossPhaseDiskState(String phaseName, double originalMaxHealth) {
    }

    private static final class FileRoot {
        List<String> activeWorldUuids = new ArrayList<>();
        Map<String, BossPhaseDiskState> worlds = new LinkedHashMap<>();
    }

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5L;

    private final Plugin plugin;
    private final Path jsonPath;
    private final Path legacyBossOnlyPath;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "betterboss-dragon-fight-json-io");
        t.setDaemon(true);
        return t;
    });

    private final ConcurrentHashMap<UUID, Boolean> mergedActiveWorlds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, BossPhaseDiskState> mergedByWorld = new ConcurrentHashMap<>();
    private final Set<UUID> touchedBeforeLoad = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean initialLoadFinished = new AtomicBoolean(false);
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final Object writeLock = new Object();

    public JsonBossPhasePersistence(Plugin plugin, Path jsonPath) {
        this.plugin = plugin;
        this.jsonPath = jsonPath;
        this.legacyBossOnlyPath = plugin.getDataFolder().toPath().resolve("enhanced_dragon_boss_phases.json");
    }

    public static Path defaultJsonPath(Plugin plugin) {
        return plugin.getDataFolder().toPath().resolve("enhanced_dragon_fight.json");
    }

    public void loadAllAsync(BiConsumer<Set<UUID>, Map<UUID, BossPhaseDiskState>> onMainThread) {
        ioExecutor.execute(() -> {
            try {
                loadFromDiskIntoMerged();
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Unexpected error while loading the enhanced dragon fight JSON: " + e);
            } finally {
                if (plugin.isEnabled()) {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        initialLoadFinished.set(true);
                        touchedBeforeLoad.clear();
                        if (dirty.get()) {
                            scheduleFlush();
                        }
                        onMainThread.accept(
                                Set.copyOf(new HashSet<>(mergedActiveWorlds.keySet())),
                                Map.copyOf(mergedByWorld)
                        );
                    });
                }
            }
        });
    }

    public void saveBossPhaseAsync(UUID worldId, String phaseName, double originalMaxHealth) {
        if (worldId == null || phaseName == null || phaseName.isBlank()) {
            return;
        }
        double sanitized = Double.isFinite(originalMaxHealth) ? Math.max(0d, originalMaxHealth) : 0d;
        mergedByWorld.put(worldId, new BossPhaseDiskState(phaseName, sanitized));
        markChanged(worldId);
    }

    public void setActiveWorldAsync(UUID worldId, boolean active) {
        if (worldId == null) {
            return;
        }
        if (active) {
            mergedActiveWorlds.put(worldId, Boolean.TRUE);
        } else {
            mergedActiveWorlds.remove(worldId);
            mergedByWorld.remove(worldId);
        }
        markChanged(worldId);
    }

    private void markChanged(UUID worldId) {
        if (!initialLoadFinished.get()) {
            touchedBeforeLoad.add(worldId);
            dirty.set(true);
            return;
        }
        scheduleFlush();
    }

    private void scheduleFlush() {
        dirty.set(true);
        if (!flushScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            ioExecutor.execute(this::flushLoop);
        } catch (RejectedExecutionException e) {
            flushScheduled.set(false);
        }
    }

    private void flushLoop() {
        try {
            while (dirty.getAndSet(false)) {
                writeSafely();
            }
        } finally {
            flushScheduled.set(false);
            if (dirty.get()) {
                scheduleFlush();
            }
        }
    }

    private void writeSafely() {
        try {
            writeMergedSnapshot();
        } catch (IOException | RuntimeException e) {
            plugin.getLogger().warning("Failed to save the enhanced dragon fight JSON: " + e.getMessage());
        }
    }

    private void loadFromDiskIntoMerged() {
        Path readPath = null;
        if (Files.isRegularFile(jsonPath)) {
            readPath = jsonPath;
        } else if (Files.isRegularFile(legacyBossOnlyPath)) {
            readPath = legacyBossOnlyPath;
        }
        if (readPath == null) {
            return;
        }
        FileRoot root;
        try (Reader reader = Files.newBufferedReader(readPath, StandardCharsets.UTF_8)) {
            root = gson.fromJson(reader, FileRoot.class);
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to read the enhanced dragon fight JSON: " + e.getMessage());
            return;
        } catch (RuntimeException e) {
            plugin.getLogger().warning("The enhanced dragon fight JSON is corrupted and will be ignored: " + e.getMessage());
            backupCorruptedFile(readPath);
            return;
        }
        if (root == null) {
            return;
        }
        if (root.activeWorldUuids != null) {
            for (String s : root.activeWorldUuids) {
                UUID id = parseUuid(s);
                if (id != null && !touchedBeforeLoad.contains(id)) {
                    mergedActiveWorlds.putIfAbsent(id, Boolean.TRUE);
                }
            }
        }
        if (root.worlds != null) {
            for (Map.Entry<String, BossPhaseDiskState> e : root.worlds.entrySet()) {
                if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) {
                    continue;
                }
                UUID id = parseUuid(e.getKey());
                if (id == null || touchedBeforeLoad.contains(id)) {
                    continue;
                }
                BossPhaseDiskState v = e.getValue();
                double health = Double.isFinite(v.originalMaxHealth()) ? Math.max(0d, v.originalMaxHealth()) : 0d;
                mergedByWorld.putIfAbsent(id, new BossPhaseDiskState(v.phaseName(), health));
            }
        }
    }

    private void backupCorruptedFile(Path path) {
        Path backup = path.resolveSibling(path.getFileName() + ".corrupt-" + System.currentTimeMillis() + ".bak");
        try {
            Files.move(path, backup, StandardCopyOption.REPLACE_EXISTING);
            plugin.getLogger().warning("Moved the corrupted file to " + backup);
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to back up the corrupted JSON: " + e.getMessage());
        }
    }

    private @Nullable UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            plugin.getLogger().warning("Invalid UUID in the enhanced dragon fight JSON: " + raw);
            return null;
        }
    }

    private void writeMergedSnapshot() throws IOException {
        synchronized (writeLock) {
            Path dir = jsonPath.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            FileRoot root = new FileRoot();
            List<String> actives = new ArrayList<>();
            for (UUID id : mergedActiveWorlds.keySet()) {
                actives.add(id.toString());
            }
            Collections.sort(actives);
            root.activeWorldUuids = actives;
            root.worlds = new LinkedHashMap<>();
            for (Map.Entry<UUID, BossPhaseDiskState> e : mergedByWorld.entrySet()) {
                root.worlds.put(e.getKey().toString(), e.getValue());
            }
            Path parent = dir != null ? dir : jsonPath.toAbsolutePath().getParent();
            if (parent == null) {
                throw new IOException("JSON path has no parent directory: " + jsonPath);
            }
            Path tmp = Files.createTempFile(parent, "dragon-fight-", ".json.tmp");
            try {
                try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    gson.toJson(root, w);
                }
                try {
                    Files.move(tmp, jsonPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, jsonPath, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public void shutdown() {
        ioExecutor.shutdown();
        try {
            if (!ioExecutor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                plugin.getLogger().warning("Timed out waiting for the enhanced dragon fight JSON writer to finish");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (initialLoadFinished.get() && dirty.getAndSet(false)) {
            writeSafely();
        }
    }
}
