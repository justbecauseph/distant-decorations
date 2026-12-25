package me.justbecause.distantdecorations.client.spatial;

import me.justbecause.distantdecorations.api.DecorationId;
import me.justbecause.distantdecorations.api.DecorationRecord;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class ClientDecorationWorld {
    private static final ClientDecorationRegion[] EMPTY_REGIONS = new ClientDecorationRegion[0];

    private final ResourceKey<Level> dimension;
    private final Object regionLock = new Object();
    private final Map<Long, ClientDecorationRegion> regions = new ConcurrentHashMap<>();
    private final Map<Long, PendingSnapshot> pendingSnapshots = new ConcurrentHashMap<>();
    private final AtomicInteger totalDecorationsCount = new AtomicInteger();
    private volatile ClientDecorationRegion[] regionSnapshot = EMPTY_REGIONS;

    private record PendingDelta(long revision, List<DecorationRecord> additions, List<DecorationId> removals) {}

    private static final class PendingSnapshot {
        final int regionX;
        final int regionZ;
        final long revision;
        final int partCount;
        final Map<Integer, List<DecorationRecord>> parts = new ConcurrentHashMap<>();
        final List<PendingDelta> bufferedDeltas = Collections.synchronizedList(new ArrayList<>());

        PendingSnapshot(int regionX, int regionZ, long revision, int partCount) {
            this.regionX = regionX;
            this.regionZ = regionZ;
            this.revision = revision;
            this.partCount = partCount;
        }

        boolean isComplete() {
            return parts.size() == partCount;
        }
    }

    public ClientDecorationWorld(ResourceKey<Level> dimension) {
        this.dimension = dimension;
    }

    public ResourceKey<Level> dimension() {
        return dimension;
    }

    public static long packRegionKey(int regionX, int regionZ) {
        return (((long) regionX) << 32) | (regionZ & 0xFFFFFFFFL);
    }

    @Nullable
    public ClientDecorationRegion getRegion(int regionX, int regionZ) {
        return regions.get(packRegionKey(regionX, regionZ));
    }

    public ClientDecorationRegion getOrCreateRegion(int regionX, int regionZ, long revision) {
        long key = packRegionKey(regionX, regionZ);
        ClientDecorationRegion existing = regions.get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (regionLock) {
            existing = regions.get(key);
            if (existing != null) {
                return existing;
            }
            ClientDecorationRegion created = new ClientDecorationRegion(regionX, regionZ, revision);
            int added = created.attachOwner(this);
            regions.put(key, created);
            if (added != 0) {
                totalDecorationsCount.addAndGet(added);
            }
            regionSnapshot = regions.values().toArray(EMPTY_REGIONS);
            return created;
        }
    }

    void adjustTotalDecorationsCount(int delta) {
        totalDecorationsCount.addAndGet(delta);
    }

    private void installRegion(long key, ClientDecorationRegion region) {
        synchronized (regionLock) {
            if (regions.get(key) == region) {
                return;
            }
            int added = region.attachOwner(this);
            if (added != 0) {
                totalDecorationsCount.addAndGet(added);
            }
            ClientDecorationRegion previous = regions.put(key, region);
            if (previous != null) {
                int removed = previous.detachOwner(this);
                if (removed != 0) {
                    totalDecorationsCount.addAndGet(-removed);
                }
            }
            regionSnapshot = regions.values().toArray(EMPTY_REGIONS);
        }
    }

    public Collection<ClientDecorationRegion> getLoadedRegions() {
        return Collections.unmodifiableCollection(regions.values());
    }

    public void putSnapshotPart(int regionX, int regionZ, long revision, int partIndex, int partCount, List<DecorationRecord> records) {
        long key = packRegionKey(regionX, regionZ);
        ClientDecorationRegion currentRegion = regions.get(key);
        if (currentRegion != null && currentRegion.revision() > revision) {
            // Outdated snapshot, ignore
            return;
        }

        if (partCount <= 1) {
            ClientDecorationRegion region = new ClientDecorationRegion(regionX, regionZ, revision);
            region.putBulk(records);

            PendingSnapshot oldPending = pendingSnapshots.remove(key);
            if (oldPending != null) {
                synchronized (oldPending.bufferedDeltas) {
                    oldPending.bufferedDeltas.sort(Comparator.comparingLong(PendingDelta::revision));
                    for (PendingDelta d : oldPending.bufferedDeltas) {
                        if (d.revision() > region.revision()) {
                            region.setRevision(d.revision());
                            for (DecorationRecord add : d.additions()) region.addOrUpdate(add);
                            for (DecorationId rem : d.removals()) region.remove(rem);
                        }
                    }
                }
            }

            installRegion(key, region);
            return;
        }

        PendingSnapshot pending = pendingSnapshots.compute(key, (k, existing) -> {
            if (existing == null || existing.revision < revision) {
                existing = new PendingSnapshot(regionX, regionZ, revision, partCount);
            }
            if (existing.revision == revision) {
                existing.parts.put(partIndex, records);
            }
            return existing;
        });

        if (pending != null && pending.isComplete() && pending.revision == revision) {
            List<DecorationRecord> allRecords = new ArrayList<>();
            for (int i = 0; i < pending.partCount; i++) {
                List<DecorationRecord> partRecords = pending.parts.get(i);
                if (partRecords != null) {
                    allRecords.addAll(partRecords);
                }
            }

            ClientDecorationRegion region = new ClientDecorationRegion(regionX, regionZ, revision);
            region.putBulk(allRecords);

            // Replay any buffered deltas that arrived while assembling parts
            synchronized (pending.bufferedDeltas) {
                pending.bufferedDeltas.sort(Comparator.comparingLong(PendingDelta::revision));
                for (PendingDelta d : pending.bufferedDeltas) {
                    if (d.revision() > region.revision()) {
                        region.setRevision(d.revision());
                        for (DecorationRecord add : d.additions()) region.addOrUpdate(add);
                        for (DecorationId rem : d.removals()) region.remove(rem);
                    }
                }
            }

            installRegion(key, region);
            pendingSnapshots.remove(key);
        }
    }

    public void putSnapshot(int regionX, int regionZ, long revision, List<DecorationRecord> records) {
        putSnapshotPart(regionX, regionZ, revision, 0, 1, records);
    }

    public void applyDelta(int regionX, int regionZ, long revision, List<DecorationRecord> additions, List<DecorationId> removals) {
        long key = packRegionKey(regionX, regionZ);
        PendingSnapshot pending = pendingSnapshots.get(key);
        if (pending != null && pending.revision <= revision) {
            // Snapshot assembly in progress! Buffer delta to apply after snapshot is complete.
            pending.bufferedDeltas.add(new PendingDelta(revision, additions, removals));
            return;
        }

        ClientDecorationRegion region = regions.get(key);
        if (region == null) {
            // Region is not yet loaded / no snapshot received yet.
            // Do not synthesize an empty region with missing baseline.
            return;
        }

        if (revision <= region.revision()) {
            // Stale delta, ignore
            return;
        }

        region.setRevision(revision);
        for (DecorationRecord record : additions) {
            region.addOrUpdate(record);
        }
        for (DecorationId id : removals) {
            region.remove(id);
        }
    }

    public void unloadRegion(int regionX, int regionZ) {
        long key = packRegionKey(regionX, regionZ);
        synchronized (regionLock) {
            ClientDecorationRegion removed = regions.remove(key);
            if (removed != null) {
                int count = removed.detachOwner(this);
                if (count != 0) {
                    totalDecorationsCount.addAndGet(-count);
                }
                regionSnapshot = regions.values().toArray(EMPTY_REGIONS);
            }
            pendingSnapshots.remove(key);
        }
    }

    public void clear() {
        synchronized (regionLock) {
            for (ClientDecorationRegion region : regions.values()) {
                region.detachOwner(this);
            }
            regions.clear();
            pendingSnapshots.clear();
            totalDecorationsCount.set(0);
            regionSnapshot = EMPTY_REGIONS;
        }
    }

    public Collection<ClientDecorationRegion> getAllRegions() {
        return Collections.unmodifiableCollection(regions.values());
    }

    public ClientDecorationRegion[] getRegionSnapshot() {
        return regionSnapshot;
    }

    public int getTotalDecorationsCount() {
        return totalDecorationsCount.get();
    }
}


