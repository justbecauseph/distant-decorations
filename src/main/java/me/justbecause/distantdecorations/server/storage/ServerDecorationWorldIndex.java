package me.justbecause.distantdecorations.server.storage;

import me.justbecause.distantdecorations.DistantDecorations;
import me.justbecause.distantdecorations.api.DecorationId;
import me.justbecause.distantdecorations.api.DecorationProvider;
import me.justbecause.distantdecorations.api.DecorationRecord;
import me.justbecause.distantdecorations.api.DecorationRegistry;
import me.justbecause.distantdecorations.server.ServerNetworkManager;
import me.justbecause.distantdecorations.telemetry.TelemetryMetrics;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.IdentifierException;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class ServerDecorationWorldIndex {
    public static final int CHUNKS_PER_REGION_AXIS = 32;
    public static final long RESIDENCY_TIMEOUT_MS = 60_000L; // 60 seconds
    public static final int MAX_DIRTY_FLUSH_PER_CYCLE = 10;

    private static final int LOCK_STRIPE_COUNT = 64;
    private static final int DEFAULT_IO_THREADS = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    private static final AtomicInteger IO_THREAD_COUNTER = new AtomicInteger(1);
    private static final ExecutorService SHARED_IO_EXECUTOR = createDefaultIoExecutor();

    private static ExecutorService createDefaultIoExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            DEFAULT_IO_THREADS,
            DEFAULT_IO_THREADS,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            runnable -> {
                Thread thread = new Thread(runnable, "distantdecorations-region-io-" + IO_THREAD_COUNTER.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public enum RegionLoadStatus {
        SUCCESS,
        MISSING,
        QUARANTINED,
        QUARANTINE_FAILED,
        READ_ERROR
    }

    public record RegionLoadResult(RegionLoadStatus status, @Nullable ServerDecorationRegion region, @Nullable Throwable cause) {
        public static RegionLoadResult success(ServerDecorationRegion region) {
            return new RegionLoadResult(RegionLoadStatus.SUCCESS, region, null);
        }

        public static RegionLoadResult missing() {
            return new RegionLoadResult(RegionLoadStatus.MISSING, null, null);
        }

        public static RegionLoadResult quarantined(Throwable cause) {
            return new RegionLoadResult(RegionLoadStatus.QUARANTINED, null, cause);
        }

        public static RegionLoadResult quarantineFailed(Throwable cause) {
            return new RegionLoadResult(RegionLoadStatus.QUARANTINE_FAILED, null, cause);
        }

        public static RegionLoadResult readError(Throwable cause) {
            return new RegionLoadResult(RegionLoadStatus.READ_ERROR, null, cause);
        }
    }

    public enum RegionAccessStatus {
        READY,
        LOADING,
        FAILED
    }

    public record RegionAccessResult(
        RegionAccessStatus status,
        @Nullable ServerDecorationRegion region,
        @Nullable RuntimeException error
    ) {
        public static RegionAccessResult ready(ServerDecorationRegion region) {
            return new RegionAccessResult(RegionAccessStatus.READY, region, null);
        }

        public static RegionAccessResult loading() {
            return new RegionAccessResult(RegionAccessStatus.LOADING, null, null);
        }

        public static RegionAccessResult failed(RuntimeException error) {
            return new RegionAccessResult(RegionAccessStatus.FAILED, null, error);
        }
    }

    public static class RegionStorageException extends RuntimeException {
        public RegionStorageException(String message) {
            super(message);
        }

        public RegionStorageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private sealed interface PendingMutation permits PendingPut, PendingRemoveAtPos, PendingReconcileChunk {}

    private record PendingPut(DecorationId id, AABB bounds, byte[] payload) implements PendingMutation {}

    private record PendingRemoveAtPos(int chunkX, int chunkZ, BlockPos pos) implements PendingMutation {}

    private record PendingReconcileChunk(
        int chunkX,
        int chunkZ,
        Set<BlockPos> presentSupportedPositions,
        List<PendingPut> captured
    ) implements PendingMutation {}

    private record PendingDeltaBroadcast(
        int regionX,
        int regionZ,
        long revision,
        List<DecorationRecord> additions,
        List<DecorationId> removals
    ) {}

    private static final class InFlightLoad {
        final long key;
        final int regionX;
        final int regionZ;
        final CompletableFuture<RegionLoadResult> future = new CompletableFuture<>();
        // Guarded by lockFor(key)
        final List<PendingMutation> pendingMutations = new ArrayList<>();
        boolean finalized = false;
        RegionAccessResult finalizedResult = null;

        InFlightLoad(long key, int regionX, int regionZ) {
            this.key = key;
            this.regionX = regionX;
            this.regionZ = regionZ;
        }
    }

    private final ServerLevel level;
    private final Path storageDir;
    private final Executor ioExecutor;
    private final Object[] regionLocks = new Object[LOCK_STRIPE_COUNT];
    private final Map<Long, ServerDecorationRegion> loadedRegions = new ConcurrentHashMap<>();
    private final Set<Long> blockedRegions = ConcurrentHashMap.newKeySet();
    private final Set<Long> knownMissingOnDisk = ConcurrentHashMap.newKeySet();
    private final Map<Long, InFlightLoad> inFlightLoads = new ConcurrentHashMap<>();
    private final Queue<InFlightLoad> completedLoads = new ConcurrentLinkedQueue<>();
    private volatile boolean closing = false;

    public ServerDecorationWorldIndex(ServerLevel level, Path storageDir) {
        this(level, storageDir, SHARED_IO_EXECUTOR);
    }

    public ServerDecorationWorldIndex(ServerLevel level, Path storageDir, Executor ioExecutor) {
        this.level = level;
        this.storageDir = storageDir;
        this.ioExecutor = Objects.requireNonNull(ioExecutor, "ioExecutor");
        for (int i = 0; i < LOCK_STRIPE_COUNT; i++) {
            this.regionLocks[i] = new Object();
        }
        try {
            Files.createDirectories(storageDir);
        } catch (IOException e) {
            DistantDecorations.LOGGER.error("Failed to create storage directory for {}", level != null ? level.dimension().identifier() : "test", e);
        }
    }

    private Object lockFor(long key) {
        return regionLocks[Long.hashCode(key) & (LOCK_STRIPE_COUNT - 1)];
    }

    public static long packRegionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xFFFFFFFFL);
    }

    public static int chunkToRegionCoord(int chunkCoord) {
        return chunkCoord >> 5; // divide by 32
    }

    public static final int MAX_PAYLOAD_BYTES = DecorationRecord.MAX_PAYLOAD_BYTES;
    private final AtomicLong indexedDecorationCount = new AtomicLong(0);

    public ServerLevel getLevel() {
        return level;
    }

    public Path getStorageDir() {
        return storageDir;
    }

    private String getLevelIdentifier() {
        return level != null ? level.dimension().identifier().toString() : "test";
    }

    public boolean isRegionBlocked(int regionX, int regionZ) {
        return blockedRegions.contains(packRegionKey(regionX, regionZ));
    }

    public void blockRegionForTesting(int regionX, int regionZ) {
        blockedRegions.add(packRegionKey(regionX, regionZ));
    }

    public void unblockRegion(int regionX, int regionZ) {
        long key = packRegionKey(regionX, regionZ);
        synchronized (lockFor(key)) {
            blockedRegions.remove(key);
            knownMissingOnDisk.remove(key);
        }
    }

    public boolean isRegionLoading(int regionX, int regionZ) {
        return inFlightLoads.containsKey(packRegionKey(regionX, regionZ));
    }

    public boolean isKnownMissingOnDisk(int regionX, int regionZ) {
        return knownMissingOnDisk.contains(packRegionKey(regionX, regionZ));
    }

    public int getInFlightLoadCount() {
        return inFlightLoads.size();
    }

    private void submitAsyncLoad(InFlightLoad inFlight) {
        try {
            ioExecutor.execute(() -> {
                RegionLoadResult result;
                try {
                    result = loadRegionFromFileWithResult(inFlight.regionX, inFlight.regionZ);
                } catch (Throwable t) {
                    DistantDecorations.LOGGER.error("Unexpected error during async region load [{}, {}] for {}",
                        inFlight.regionX, inFlight.regionZ, getLevelIdentifier(), t);
                    result = RegionLoadResult.readError(t);
                }
                inFlight.future.complete(result);
                completedLoads.add(inFlight);
            });
        } catch (RuntimeException e) {
            DistantDecorations.LOGGER.error("Failed to schedule async region load [{}, {}] for {}",
                inFlight.regionX, inFlight.regionZ, getLevelIdentifier(), e);
            inFlight.future.complete(RegionLoadResult.readError(e));
            completedLoads.add(inFlight);
        }
    }

    private RegionAccessResult finalizeInFlightLocked(
        InFlightLoad inFlight,
        RegionLoadResult result,
        List<PendingDeltaBroadcast> deltasOut
    ) {
        if (inFlight.finalized) {
            return inFlight.finalizedResult;
        }
        inFlight.finalized = true;

        long key = inFlight.key;
        switch (result.status()) {
            case SUCCESS -> {
                ServerDecorationRegion loaded = result.region();
                applyPendingMutations(loaded, inFlight.pendingMutations, deltasOut);
                inFlight.pendingMutations.clear();
                knownMissingOnDisk.remove(key);

                ServerDecorationRegion existing = loadedRegions.putIfAbsent(key, loaded);
                if (existing == null) {
                    TelemetryMetrics.SERVER_REGIONS.incrementAndGet();
                    indexedDecorationCount.addAndGet(loaded.size());
                    TelemetryMetrics.SERVER_INDEXED_DECORATIONS.set(indexedDecorationCount.get());
                } else {
                    loaded = existing;
                }
                inFlightLoads.remove(key, inFlight);
                inFlight.finalizedResult = RegionAccessResult.ready(loaded);
            }
            case MISSING, QUARANTINED -> {
                ServerDecorationRegion newRegion = new ServerDecorationRegion(inFlight.regionX, inFlight.regionZ);
                applyPendingMutations(newRegion, inFlight.pendingMutations, deltasOut);
                inFlight.pendingMutations.clear();

                if (!newRegion.isDirty() && newRegion.isEmpty()) {
                    knownMissingOnDisk.add(key);
                } else {
                    knownMissingOnDisk.remove(key);
                }

                ServerDecorationRegion existing = loadedRegions.putIfAbsent(key, newRegion);
                if (existing == null) {
                    TelemetryMetrics.SERVER_REGIONS.incrementAndGet();
                    indexedDecorationCount.addAndGet(newRegion.size());
                    TelemetryMetrics.SERVER_INDEXED_DECORATIONS.set(indexedDecorationCount.get());
                } else {
                    newRegion = existing;
                }
                inFlightLoads.remove(key, inFlight);
                inFlight.finalizedResult = RegionAccessResult.ready(newRegion);
            }
            case QUARANTINE_FAILED -> {
                blockedRegions.add(key);
                knownMissingOnDisk.remove(key);
                if (!inFlight.pendingMutations.isEmpty()) {
                    DistantDecorations.LOGGER.error(
                        "Discarding {} staged mutation(s) for region [{}, {}] because quarantine failed and region is blocked",
                        inFlight.pendingMutations.size(), inFlight.regionX, inFlight.regionZ
                    );
                    inFlight.pendingMutations.clear();
                }
                inFlightLoads.remove(key, inFlight);
                inFlight.finalizedResult = RegionAccessResult.failed(new RegionStorageException(
                    "Cannot initialize or replace region [" + inFlight.regionX + ", " + inFlight.regionZ + "]: corrupt file remains on disk because quarantine failed",
                    result.cause()
                ));
            }
            case READ_ERROR -> {
                blockedRegions.add(key);
                knownMissingOnDisk.remove(key);
                if (!inFlight.pendingMutations.isEmpty()) {
                    DistantDecorations.LOGGER.error(
                        "Discarding {} staged mutation(s) for region [{}, {}] because read failed and region is blocked",
                        inFlight.pendingMutations.size(), inFlight.regionX, inFlight.regionZ
                    );
                    inFlight.pendingMutations.clear();
                }
                inFlightLoads.remove(key, inFlight);
                inFlight.finalizedResult = RegionAccessResult.failed(new RegionStorageException(
                    "Cannot load region [" + inFlight.regionX + ", " + inFlight.regionZ + "]: read or access error",
                    result.cause()
                ));
            }
            default -> {
                inFlightLoads.remove(key, inFlight);
                inFlight.finalizedResult = RegionAccessResult.failed(
                    new IllegalStateException("Unhandled region load status: " + result.status())
                );
            }
        }
        return inFlight.finalizedResult;
    }

    private void applyPendingMutations(
        ServerDecorationRegion region,
        List<PendingMutation> mutations,
        List<PendingDeltaBroadcast> deltasOut
    ) {
        for (PendingMutation mutation : mutations) {
            if (mutation instanceof PendingPut put) {
                applyPutToRegion(region, put.id(), put.bounds(), put.payload(), false, deltasOut);
            } else if (mutation instanceof PendingRemoveAtPos remove) {
                applyRemoveToRegion(region, remove.chunkX(), remove.chunkZ(), remove.pos(), false, deltasOut);
            } else if (mutation instanceof PendingReconcileChunk recon) {
                applyReconcileToRegion(region, recon.chunkX(), recon.chunkZ(), recon.presentSupportedPositions(), recon.captured(), false, deltasOut);
            }
        }
    }

    private DecorationRecord applyPutToRegion(
        ServerDecorationRegion region,
        DecorationId id,
        AABB bounds,
        byte[] payload,
        boolean updateIndexedCount,
        List<PendingDeltaBroadcast> deltasOut
    ) {
        DecorationRecord existing = region.getRecord(id);
        if (existing != null && existing.bounds().equals(bounds) && Arrays.equals(existing.payload(), payload)) {
            return existing;
        }

        long revision = region.incrementRevision();
        DecorationRecord record = new DecorationRecord(id, bounds, revision, payload);
        region.addOrUpdate(record);

        if (updateIndexedCount) {
            if (existing == null) {
                indexedDecorationCount.incrementAndGet();
            }
            TelemetryMetrics.SERVER_INDEXED_DECORATIONS.set(indexedDecorationCount.get());
        }
        TelemetryMetrics.SERVER_ADDS.incrementAndGet();

        if (level != null) {
            deltasOut.add(new PendingDeltaBroadcast(
                region.regionX(), region.regionZ(), revision, List.of(record), Collections.emptyList()
            ));
        }
        return record;
    }

    private boolean applyRemoveToRegion(
        ServerDecorationRegion region,
        int chunkX,
        int chunkZ,
        BlockPos pos,
        boolean updateIndexedCount,
        List<PendingDeltaBroadcast> deltasOut
    ) {
        List<DecorationRecord> inChunk = region.getDecorationsInChunk(chunkX, chunkZ);
        List<DecorationId> toRemove = new ArrayList<>();
        for (DecorationRecord record : inChunk) {
            if (record.id().anchor().equals(pos)) {
                toRemove.add(record.id());
            }
        }

        if (toRemove.isEmpty()) {
            return false;
        }

        long revision = region.incrementRevision();
        for (DecorationId id : toRemove) {
            region.remove(id);
            TelemetryMetrics.SERVER_REMOVES.incrementAndGet();
        }
        if (updateIndexedCount) {
            indexedDecorationCount.addAndGet(-toRemove.size());
            TelemetryMetrics.SERVER_INDEXED_DECORATIONS.set(indexedDecorationCount.get());
        }

        if (level != null) {
            deltasOut.add(new PendingDeltaBroadcast(
                region.regionX(), region.regionZ(), revision, Collections.emptyList(), toRemove
            ));
        }
        return true;
    }

    private void applyReconcileToRegion(
        ServerDecorationRegion region,
        int chunkX,
        int chunkZ,
        Set<BlockPos> presentSupportedPositions,
        List<PendingPut> captured,
        boolean updateIndexedCount,
        List<PendingDeltaBroadcast> deltasOut
    ) {
        for (PendingPut put : captured) {
            applyPutToRegion(region, put.id(), put.bounds(), put.payload(), updateIndexedCount, deltasOut);
        }

        List<DecorationRecord> existingInChunk = region.getDecorationsInChunk(chunkX, chunkZ);
        List<DecorationId> removed = new ArrayList<>();
        for (DecorationRecord existing : existingInChunk) {
            if (!presentSupportedPositions.contains(existing.id().anchor())) {
                removed.add(existing.id());
            }
        }

        if (!removed.isEmpty()) {
            long revision = region.incrementRevision();
            for (DecorationId id : removed) {
                region.remove(id);
                TelemetryMetrics.SERVER_REMOVES.incrementAndGet();
            }
            if (updateIndexedCount) {
                indexedDecorationCount.addAndGet(-removed.size());
                TelemetryMetrics.SERVER_INDEXED_DECORATIONS.set(indexedDecorationCount.get());
            }
            if (level != null) {
                deltasOut.add(new PendingDeltaBroadcast(
                    region.regionX(), region.regionZ(), revision, Collections.emptyList(), removed
                ));
            }
        }
    }

    private void broadcastDeltas(List<PendingDeltaBroadcast> deltas) {
        if (level == null || deltas == null || deltas.isEmpty()) {
            return;
        }
        for (PendingDeltaBroadcast delta : deltas) {
            ServerNetworkManager.getInstance().broadcastDelta(
                level.dimension(),
                delta.regionX(),
                delta.regionZ(),
                delta.revision(),
                delta.additions(),
                delta.removals()
            );
        }
    }

    private static ServerDecorationRegion unwrapRegionOrThrow(RegionAccessResult result) {
        if (result.status() == RegionAccessStatus.READY && result.region() != null) {
            return result.region();
        }
        if (result.error() != null) {
            throw result.error();
        }
        throw new IllegalStateException("Unexpected region access result: " + result.status());
    }

    /**
     * Non-blocking region lookup for the server tick / network streaming hot path.
     * Never performs disk I/O on the calling thread: cold regions are loaded on the
     * background I/O executor and deduplicated per region key.
     */
    public RegionAccessResult tryGetOrStartRegionLoad(int regionX, int regionZ) {
        long key = packRegionKey(regionX, regionZ);
        ServerDecorationRegion existing = loadedRegions.get(key);
        if (existing != null) {
            return RegionAccessResult.ready(existing);
        }

        InFlightLoad toSubmit = null;
        RegionAccessResult immediateResult = null;
        List<PendingDeltaBroadcast> deltas = null;

        synchronized (lockFor(key)) {
            existing = loadedRegions.get(key);
            if (existing != null) {
                return RegionAccessResult.ready(existing);
            }

            InFlightLoad inFlight = inFlightLoads.get(key);
            if (inFlight != null) {
                if (inFlight.future.isDone()) {
                    deltas = new ArrayList<>();
                    immediateResult = finalizeInFlightLocked(inFlight, inFlight.future.join(), deltas);
                } else {
                    return RegionAccessResult.loading();
                }
            } else if (blockedRegions.contains(key)) {
                return RegionAccessResult.failed(new RegionStorageException(
                    "Region [" + regionX + ", " + regionZ + "] is blocked due to prior quarantine/read failure"
                ));
            } else if (knownMissingOnDisk.contains(key)) {
                ServerDecorationRegion newRegion = new ServerDecorationRegion(regionX, regionZ);
                loadedRegions.put(key, newRegion);
                TelemetryMetrics.SERVER_REGIONS.incrementAndGet();
                return RegionAccessResult.ready(newRegion);
            } else if (closing) {
                return RegionAccessResult.loading();
            } else {
                toSubmit = new InFlightLoad(key, regionX, regionZ);
                inFlightLoads.put(key, toSubmit);
            }
        }

        if (deltas != null && !closing) {
            broadcastDeltas(deltas);
        }
        if (immediateResult != null) {
            return immediateResult;
        }

        submitAsyncLoad(toSubmit);
        return RegionAccessResult.loading();
    }

    public void drainCompletedLoads() {
        drainCompletedLoadsInternal(!closing);
    }

    private void drainCompletedLoadsInternal(boolean broadcast) {
        InFlightLoad inFlight;
        while ((inFlight = completedLoads.poll()) != null) {
            if (!inFlight.future.isDone()) {
                continue;
            }
            List<PendingDeltaBroadcast> deltas = new ArrayList<>();
            synchronized (lockFor(inFlight.key)) {
                if (!inFlight.finalized) {
                    finalizeInFlightLocked(inFlight, inFlight.future.join(), deltas);
                }
            }
            if (broadcast) {
                broadcastDeltas(deltas);
            }
        }
    }

    private void awaitAndDrainInFlightLoads(boolean broadcast) {
        while (true) {
            drainCompletedLoadsInternal(broadcast);
            List<InFlightLoad> remaining = new ArrayList<>(inFlightLoads.values());
            if (remaining.isEmpty()) {
                drainCompletedLoadsInternal(broadcast);
                if (inFlightLoads.isEmpty() && completedLoads.isEmpty()) {
                    return;
                }
                continue;
            }
            for (InFlightLoad inFlight : remaining) {
                RegionLoadResult result = inFlight.future.join();
                List<PendingDeltaBroadcast> deltas = new ArrayList<>();
                synchronized (lockFor(inFlight.key)) {
                    if (!inFlight.finalized) {
                        finalizeInFlightLocked(inFlight, result, deltas);
                    }
                }
                if (broadcast) {
                    broadcastDeltas(deltas);
                }
            }
        }
    }

    public ServerDecorationRegion getOrCreateRegion(int regionX, int regionZ) {
        long key = packRegionKey(regionX, regionZ);
        ServerDecorationRegion existing = loadedRegions.get(key);
        if (existing != null) {
            return existing;
        }

        InFlightLoad waitLoad = null;
        InFlightLoad syncLoad = null;
        RegionAccessResult immediate = null;
        List<PendingDeltaBroadcast> deltas = null;

        synchronized (lockFor(key)) {
            existing = loadedRegions.get(key);
            if (existing != null) {
                return existing;
            }

            InFlightLoad inFlight = inFlightLoads.get(key);
            if (inFlight != null) {
                if (inFlight.future.isDone()) {
                    deltas = new ArrayList<>();
                    immediate = finalizeInFlightLocked(inFlight, inFlight.future.join(), deltas);
                } else {
                    waitLoad = inFlight;
                }
            } else if (blockedRegions.contains(key)) {
                throw new RegionStorageException("Region [" + regionX + ", " + regionZ + "] is blocked due to prior quarantine/read failure");
            } else if (knownMissingOnDisk.contains(key)) {
                ServerDecorationRegion newRegion = new ServerDecorationRegion(regionX, regionZ);
                loadedRegions.put(key, newRegion);
                TelemetryMetrics.SERVER_REGIONS.incrementAndGet();
                return newRegion;
            } else {
                syncLoad = new InFlightLoad(key, regionX, regionZ);
                inFlightLoads.put(key, syncLoad);
            }
        }

        if (deltas != null && !closing) {
            broadcastDeltas(deltas);
        }
        if (immediate != null) {
            return unwrapRegionOrThrow(immediate);
        }

        if (waitLoad != null) {
            RegionLoadResult result = waitLoad.future.join();
            List<PendingDeltaBroadcast> waitDeltas = new ArrayList<>();
            RegionAccessResult finalized;
            synchronized (lockFor(key)) {
                finalized = finalizeInFlightLocked(waitLoad, result, waitDeltas);
            }
            if (!closing) {
                broadcastDeltas(waitDeltas);
            }
            return unwrapRegionOrThrow(finalized);
        }

        RegionLoadResult result;
        try {
            result = loadRegionFromFileWithResult(regionX, regionZ);
        } catch (Throwable t) {
            result = RegionLoadResult.readError(t);
        }
        syncLoad.future.complete(result);

        List<PendingDeltaBroadcast> syncDeltas = new ArrayList<>();
        RegionAccessResult finalized;
        synchronized (lockFor(key)) {
            finalized = finalizeInFlightLocked(syncLoad, result, syncDeltas);
        }
        if (!closing) {
            broadcastDeltas(syncDeltas);
        }
        return unwrapRegionOrThrow(finalized);
    }

    @Nullable
    public ServerDecorationRegion getRegion(int regionX, int regionZ) {
        return loadedRegions.get(packRegionKey(regionX, regionZ));
    }

    public Collection<ServerDecorationRegion> getLoadedRegions() {
        return Collections.unmodifiableCollection(loadedRegions.values());
    }

    @Nullable
    public DecorationRecord publish(BlockPos pos, @Nullable BlockEntity blockEntity) {
        return publishInternal(pos, blockEntity, true);
    }

    /**
     * Non-blocking publish path for chunk/block-entity lifecycle hooks on the Server thread.
     * Stages the captured record onto an async region load when the target region is cold.
     */
    @Nullable
    public DecorationRecord publishAsync(BlockPos pos, @Nullable BlockEntity blockEntity) {
        return publishInternal(pos, blockEntity, false);
    }

    @Nullable
    private DecorationRecord publishInternal(BlockPos pos, @Nullable BlockEntity blockEntity, boolean blockOnColdLoad) {
        if (blockEntity == null) {
            blockEntity = level.getBlockEntity(pos);
        }
        if (blockEntity == null) {
            return null;
        }

        DecorationProvider<?> provider = DecorationRegistry.findProvider(blockEntity);
        if (provider == null) {
            return null;
        }

        return publishTyped(provider, pos, blockEntity, blockOnColdLoad);
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private <T> PendingPut captureTyped(DecorationProvider<T> provider, BlockPos pos, BlockEntity be) {
        T data = provider.capture(level, pos, be);
        if (data == null) {
            return null;
        }

        AABB bounds = provider.calculateBounds(level, pos, data);
        byte[] payload = provider.type().toBytes(data);

        if (payload != null && payload.length > MAX_PAYLOAD_BYTES) {
            DistantDecorations.LOGGER.warn("Rejected oversized decoration payload ({} bytes > {} max) for type {} at {}", payload.length, MAX_PAYLOAD_BYTES, provider.type().id(), pos);
            return null;
        }

        DecorationId id = new DecorationId(provider.type().id(), level.dimension(), pos);
        return new PendingPut(id, bounds, payload);
    }

    private <T> DecorationRecord publishTyped(DecorationProvider<T> provider, BlockPos pos, BlockEntity be, boolean blockOnColdLoad) {
        PendingPut captured = captureTyped(provider, pos, be);
        if (captured == null) {
            return null;
        }
        return putRecordInternal(captured.id(), captured.bounds(), captured.payload(), blockOnColdLoad);
    }

    /**
     * Inserts or updates a decoration record. If the target region is currently loading
     * asynchronously, stages the mutation onto the in-flight load without blocking so
     * it is merged in order when the disk read completes. Cold regions not yet loading
     * are loaded synchronously to preserve the direct API contract.
     */
    @Nullable
    public DecorationRecord putRecord(DecorationId id, AABB bounds, byte[] payload) {
        return putRecordInternal(id, bounds, payload, true);
    }

    /**
     * Non-blocking variant of {@link #putRecord(DecorationId, AABB, byte[])}: if the target
     * region is cold on disk, starts a deduplicated async load and stages the mutation onto
     * it so the calling thread never performs synchronous disk I/O.
     */
    @Nullable
    public DecorationRecord putRecordAsync(DecorationId id, AABB bounds, byte[] payload) {
        return putRecordInternal(id, bounds, payload, false);
    }

    @Nullable
    private DecorationRecord putRecordInternal(DecorationId id, AABB bounds, byte[] payload, boolean blockOnColdLoad) {
        if (payload != null && payload.length > MAX_PAYLOAD_BYTES) {
            DistantDecorations.LOGGER.warn("Rejected oversized decoration payload ({} bytes > {} max) for type {} at {}", payload.length, MAX_PAYLOAD_BYTES, id.type(), id.anchor());
            return null;
        }

        BlockPos pos = id.anchor();
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        int rx = chunkToRegionCoord(chunkX);
        int rz = chunkToRegionCoord(chunkZ);
        long key = packRegionKey(rx, rz);

        for (int attempt = 0; attempt < 2; attempt++) {
            List<PendingDeltaBroadcast> deltas = new ArrayList<>();
            DecorationRecord result = null;
            InFlightLoad toSubmit = null;
            boolean needColdLoad = false;

            synchronized (lockFor(key)) {
                ServerDecorationRegion region = loadedRegions.get(key);
                if (region != null) {
                    result = applyPutToRegion(region, id, bounds, payload, true, deltas);
                    if (region.isDirty()) {
                        knownMissingOnDisk.remove(key);
                    }
                } else {
                    InFlightLoad inFlight = inFlightLoads.get(key);
                    if (inFlight != null) {
                        if (inFlight.future.isDone()) {
                            RegionAccessResult finalized = finalizeInFlightLocked(inFlight, inFlight.future.join(), deltas);
                            if (finalized.status() == RegionAccessStatus.READY && finalized.region() != null) {
                                result = applyPutToRegion(finalized.region(), id, bounds, payload, true, deltas);
                                if (finalized.region().isDirty()) {
                                    knownMissingOnDisk.remove(key);
                                }
                            } else {
                                DistantDecorations.LOGGER.error("Cannot publish decoration at {} because region [{}, {}] is blocked: {}",
                                    pos, rx, rz, finalized.error() != null ? finalized.error().getMessage() : "unknown error");
                                return null;
                            }
                        } else {
                            inFlight.pendingMutations.add(new PendingPut(id, bounds, payload));
                            return new DecorationRecord(id, bounds, 0L, payload);
                        }
                    } else if (blockedRegions.contains(key)) {
                        DistantDecorations.LOGGER.error("Cannot publish decoration at {} because region [{}, {}] is blocked", pos, rx, rz);
                        return null;
                    } else if (knownMissingOnDisk.contains(key)) {
                        ServerDecorationRegion newRegion = new ServerDecorationRegion(rx, rz);
                        loadedRegions.put(key, newRegion);
                        TelemetryMetrics.SERVER_REGIONS.incrementAndGet();
                        knownMissingOnDisk.remove(key);
                        result = applyPutToRegion(newRegion, id, bounds, payload, true, deltas);
                    } else if (closing) {
                        return null;
                    } else if (!blockOnColdLoad) {
                        toSubmit = new InFlightLoad(key, rx, rz);
                        toSubmit.pendingMutations.add(new PendingPut(id, bounds, payload));
                        inFlightLoads.put(key, toSubmit);
                        result = new DecorationRecord(id, bounds, 0L, payload);
                    } else {
                        needColdLoad = true;
                    }
                }
            }

            if (!deltas.isEmpty() && !closing) {
                broadcastDeltas(deltas);
            }
            if (toSubmit != null) {
                submitAsyncLoad(toSubmit);
                return result;
            }
            if (!needColdLoad) {
                return result;
            }

            try {
                getOrCreateRegion(rx, rz);
            } catch (RegionStorageException e) {
                DistantDecorations.LOGGER.error("Cannot publish decoration at {} because region [{}, {}] is blocked: {}", pos, rx, rz, e.getMessage());
                return null;
            }
        }

        return null;
    }

    public boolean remove(BlockPos pos) {
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        int rx = chunkToRegionCoord(chunkX);
        int rz = chunkToRegionCoord(chunkZ);
        long key = packRegionKey(rx, rz);

        InFlightLoad toSubmit = null;
        List<PendingDeltaBroadcast> deltas = new ArrayList<>();
        boolean removedResult = false;

        synchronized (lockFor(key)) {
            ServerDecorationRegion region = loadedRegions.get(key);
            if (region != null) {
                removedResult = applyRemoveToRegion(region, chunkX, chunkZ, pos, true, deltas);
            } else {
                InFlightLoad inFlight = inFlightLoads.get(key);
                if (inFlight != null) {
                    if (inFlight.future.isDone()) {
                        RegionAccessResult finalized = finalizeInFlightLocked(inFlight, inFlight.future.join(), deltas);
                        if (finalized.status() == RegionAccessStatus.READY && finalized.region() != null) {
                            removedResult = applyRemoveToRegion(finalized.region(), chunkX, chunkZ, pos, true, deltas);
                        }
                    } else {
                        inFlight.pendingMutations.add(new PendingRemoveAtPos(chunkX, chunkZ, pos));
                        removedResult = true;
                    }
                } else if (!blockedRegions.contains(key) && !knownMissingOnDisk.contains(key) && !closing) {
                    // Cold region whose on-disk state is unknown: stage removal on an async load
                    // so a block break in an evicted/unloaded region never resurrects on reload.
                    toSubmit = new InFlightLoad(key, rx, rz);
                    toSubmit.pendingMutations.add(new PendingRemoveAtPos(chunkX, chunkZ, pos));
                    inFlightLoads.put(key, toSubmit);
                    removedResult = true;
                }
            }
        }

        if (!deltas.isEmpty() && !closing) {
            broadcastDeltas(deltas);
        }
        if (toSubmit != null) {
            submitAsyncLoad(toSubmit);
        }
        return removedResult;
    }

    public void reconcileChunk(LevelChunk chunk) {
        TelemetryMetrics.SERVER_CHUNK_RECON_SCANS.incrementAndGet();

        ChunkPos chunkPos = chunk.getPos();
        int rx = chunkToRegionCoord(chunkPos.x());
        int rz = chunkToRegionCoord(chunkPos.z());
        long key = packRegionKey(rx, rz);

        if (blockedRegions.contains(key)) {
            DistantDecorations.LOGGER.error("Cannot reconcile chunk {} because region [{}, {}] is blocked", chunkPos, rx, rz);
            return;
        }

        Map<BlockPos, BlockEntity> blockEntities = chunk.getBlockEntities();
        Set<BlockPos> presentSupportedPositions = new HashSet<>();
        List<PendingPut> captured = new ArrayList<>();

        for (Map.Entry<BlockPos, BlockEntity> entry : blockEntities.entrySet()) {
            BlockPos pos = entry.getKey();
            BlockEntity be = entry.getValue();
            DecorationProvider<?> provider = DecorationRegistry.findProvider(be);
            if (provider != null) {
                presentSupportedPositions.add(pos);
                PendingPut put = captureTyped(provider, pos, be);
                if (put != null) {
                    captured.add(put);
                }
            }
        }

        InFlightLoad toSubmit = null;
        List<PendingDeltaBroadcast> deltas = new ArrayList<>();

        synchronized (lockFor(key)) {
            ServerDecorationRegion region = loadedRegions.get(key);
            if (region != null) {
                applyReconcileToRegion(region, chunkPos.x(), chunkPos.z(), presentSupportedPositions, captured, true, deltas);
                if (region.isDirty()) {
                    knownMissingOnDisk.remove(key);
                }
            } else {
                InFlightLoad inFlight = inFlightLoads.get(key);
                if (inFlight != null) {
                    if (inFlight.future.isDone()) {
                        RegionAccessResult finalized = finalizeInFlightLocked(inFlight, inFlight.future.join(), deltas);
                        if (finalized.status() == RegionAccessStatus.READY && finalized.region() != null) {
                            applyReconcileToRegion(finalized.region(), chunkPos.x(), chunkPos.z(), presentSupportedPositions, captured, true, deltas);
                            if (finalized.region().isDirty()) {
                                knownMissingOnDisk.remove(key);
                            }
                        } else {
                            DistantDecorations.LOGGER.error("Cannot reconcile chunk {} because region [{}, {}] is blocked", chunkPos, rx, rz);
                        }
                    } else {
                        inFlight.pendingMutations.add(new PendingReconcileChunk(chunkPos.x(), chunkPos.z(), presentSupportedPositions, captured));
                    }
                } else if (blockedRegions.contains(key)) {
                    DistantDecorations.LOGGER.error("Cannot reconcile chunk {} because region [{}, {}] is blocked", chunkPos, rx, rz);
                } else if (knownMissingOnDisk.contains(key)) {
                    ServerDecorationRegion newRegion = new ServerDecorationRegion(rx, rz);
                    loadedRegions.put(key, newRegion);
                    TelemetryMetrics.SERVER_REGIONS.incrementAndGet();
                    applyReconcileToRegion(newRegion, chunkPos.x(), chunkPos.z(), presentSupportedPositions, captured, true, deltas);
                    if (newRegion.isDirty()) {
                        knownMissingOnDisk.remove(key);
                    }
                } else if (!closing) {
                    toSubmit = new InFlightLoad(key, rx, rz);
                    toSubmit.pendingMutations.add(new PendingReconcileChunk(chunkPos.x(), chunkPos.z(), presentSupportedPositions, captured));
                    inFlightLoads.put(key, toSubmit);
                }
            }
        }

        if (!deltas.isEmpty() && !closing) {
            broadcastDeltas(deltas);
        }
        if (toSubmit != null) {
            submitAsyncLoad(toSubmit);
        }
    }

    public static final int MAINTENANCE_INTERVAL_TICKS = 100; // 5.0 seconds at 20 TPS
    private int maintenanceTicks = 0;

    public void tick(Set<Long> activeSubscribedRegions) {
        drainCompletedLoads();
        if (++maintenanceTicks < MAINTENANCE_INTERVAL_TICKS) {
            return;
        }
        maintenanceTicks = 0;
        performMaintenance(activeSubscribedRegions);
    }

    public void performMaintenance(Set<Long> activeSubscribedRegions) {
        drainCompletedLoads();
        long now = System.currentTimeMillis();
        int flushedCount = 0;

        for (Map.Entry<Long, ServerDecorationRegion> entry : new ArrayList<>(loadedRegions.entrySet())) {
            long key = entry.getKey();
            ServerDecorationRegion region = entry.getValue();

            // 1. Periodic dirty flushing
            if (region.isDirty() && flushedCount < MAX_DIRTY_FLUSH_PER_CYCLE) {
                saveRegionToFile(region);
                flushedCount++;
            }

            // 2. Region residency eviction
            boolean isSubscribed = activeSubscribedRegions.contains(key);
            if (!isSubscribed && (now - region.getLastAccessTime()) > RESIDENCY_TIMEOUT_MS) {
                if (region.isDirty()) {
                    boolean saved = saveRegionToFile(region);
                    if (!saved) {
                        DistantDecorations.LOGGER.warn("Retaining dirty region [{}, {}] in memory because save failed during maintenance eviction", region.regionX(), region.regionZ());
                        continue;
                    }
                }
                synchronized (lockFor(key)) {
                    if (loadedRegions.get(key) == region
                            && !region.isDirty()
                            && !activeSubscribedRegions.contains(key)
                            && (now - region.getLastAccessTime()) > RESIDENCY_TIMEOUT_MS) {
                        loadedRegions.remove(key, region);
                        indexedDecorationCount.addAndGet(-region.size());
                        TelemetryMetrics.SERVER_REGIONS.decrementAndGet();
                        TelemetryMetrics.SERVER_INDEXED_DECORATIONS.set(indexedDecorationCount.get());
                    }
                }
            }
        }
    }

    public int getTotalIndexedDecorations() {
        return (int) indexedDecorationCount.get();
    }

    private Path getRegionFilePath(int rx, int rz) {
        return storageDir.resolve("r." + rx + "." + rz + ".dat");
    }

    protected InputStream openInputStream(Path path) throws IOException {
        return Files.newInputStream(path);
    }

    protected void moveFileToQuarantine(Path source, Path target) throws IOException {
        Files.move(source, target);
    }

    public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
        Path path = getRegionFilePath(rx, rz);
        InputStream in;
        try {
            in = openInputStream(path);
        } catch (NoSuchFileException e) {
            return RegionLoadResult.missing();
        } catch (AccessDeniedException e) {
            DistantDecorations.LOGGER.error("Access denied opening region file {} for {}: {}", path, getLevelIdentifier(), e.getMessage());
            blockedRegions.add(packRegionKey(rx, rz));
            return RegionLoadResult.readError(e);
        } catch (IOException e) {
            if (Files.notExists(path)) {
                return RegionLoadResult.missing();
            }
            DistantDecorations.LOGGER.error("I/O error opening region file {} for {}: {}", path, getLevelIdentifier(), e.getMessage());
            blockedRegions.add(packRegionKey(rx, rz));
            return RegionLoadResult.readError(e);
        } catch (SecurityException e) {
            DistantDecorations.LOGGER.error("Security exception opening region file {} for {}: {}", path, getLevelIdentifier(), e.getMessage());
            blockedRegions.add(packRegionKey(rx, rz));
            return RegionLoadResult.readError(e);
        }

        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(in))) {
            ServerDecorationRegion loaded = ServerDecorationRegion.readFromStream(dis);
            return RegionLoadResult.success(loaded);
        } catch (EOFException | UTFDataFormatException | IdentifierException e) {
            return handleDiagnosedCorruption(rx, rz, path, e);
        } catch (IOException e) {
            if (isDiagnosedCorruption(e)) {
                return handleDiagnosedCorruption(rx, rz, path, e);
            } else {
                DistantDecorations.LOGGER.error("Read/I/O error parsing region file {} for {}: {}", path, getLevelIdentifier(), e.getMessage());
                blockedRegions.add(packRegionKey(rx, rz));
                return RegionLoadResult.readError(e);
            }
        }
    }

    private boolean isDiagnosedCorruption(IOException e) {
        if (e.getCause() instanceof IdentifierException) {
            return true;
        }
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        return msg.contains("Invalid region file magic")
            || msg.contains("Unsupported region format version")
            || msg.contains("Invalid or corrupted decoration payload length")
            || msg.contains("Malformed stored");
    }

    private RegionLoadResult handleDiagnosedCorruption(int rx, int rz, Path path, Throwable cause) {
        DistantDecorations.LOGGER.error("Diagnosed corrupt region file {} for {}: {}", path, getLevelIdentifier(), cause.getMessage());
        Path corruptPath = storageDir.resolve("r." + rx + "." + rz + ".dat.corrupt." + System.currentTimeMillis() + "." + UUID.randomUUID());
        try {
            moveFileToQuarantine(path, corruptPath);
            DistantDecorations.LOGGER.warn("Quarantined corrupt region file {} to {}", path, corruptPath);
            return RegionLoadResult.quarantined(cause);
        } catch (IOException moveEx) {
            DistantDecorations.LOGGER.error("Failed to quarantine corrupt region file {}: cannot move to {}", path, corruptPath, moveEx);
            blockedRegions.add(packRegionKey(rx, rz));
            return RegionLoadResult.quarantineFailed(moveEx);
        }
    }

    @Nullable
    public ServerDecorationRegion loadRegionFromFile(int rx, int rz) {
        RegionLoadResult result = loadRegionFromFileWithResult(rx, rz);
        switch (result.status()) {
            case SUCCESS -> {
                return result.region();
            }
            case MISSING, QUARANTINED -> {
                return null;
            }
            case READ_ERROR, QUARANTINE_FAILED -> {
                blockedRegions.add(packRegionKey(rx, rz));
                throw new RegionStorageException("Cannot load region [" + rx + ", " + rz + "]: " + result.status(), result.cause());
            }
            default -> throw new IllegalStateException("Unhandled load status: " + result.status());
        }
    }

    public boolean saveRegionToFile(ServerDecorationRegion region) {
        if (!region.isDirty()) {
            return true;
        }
        long key = packRegionKey(region.regionX(), region.regionZ());
        if (blockedRegions.contains(key)) {
            DistantDecorations.LOGGER.error("Refusing to save region [{}, {}]: region is blocked due to load/quarantine failure",
                region.regionX(), region.regionZ());
            return false;
        }
        Path path = getRegionFilePath(region.regionX(), region.regionZ());
        Path tempPath = storageDir.resolve("r." + region.regionX() + "." + region.regionZ() + ".dat.tmp");
        try {
            try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tempPath)))) {
                region.writeToStream(dos);
            }
            try {
                Files.move(tempPath, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException moveEx) {
                Files.move(tempPath, path, StandardCopyOption.REPLACE_EXISTING);
            }
            knownMissingOnDisk.remove(key);
            region.markClean();
            return true;
        } catch (Exception e) {
            DistantDecorations.LOGGER.error("Failed to save region file {} for {}", path, level != null ? level.dimension().identifier() : "test", e);
            try {
                Files.deleteIfExists(tempPath);
            } catch (IOException ignored) {}
            return false;
        }
    }

    public boolean saveAll() {
        awaitAndDrainInFlightLoads(!closing);
        boolean allSuccess = true;
        for (ServerDecorationRegion region : loadedRegions.values()) {
            if (!saveRegionToFile(region)) {
                allSuccess = false;
            }
        }
        return allSuccess;
    }

    public boolean close() {
        closing = true;
        awaitAndDrainInFlightLoads(false);
        boolean saved = saveAll();
        if (saved) {
            loadedRegions.clear();
            knownMissingOnDisk.clear();
        } else {
            DistantDecorations.LOGGER.error("close() failed to persist all regions cleanly for {}", level != null ? level.dimension().identifier() : "test");
        }
        return saved;
    }
}

