package me.justbecause.distantdecorations.server;

import me.justbecause.distantdecorations.DistantDecorations;
import me.justbecause.distantdecorations.api.DecorationId;
import me.justbecause.distantdecorations.api.DecorationRecord;
import me.justbecause.distantdecorations.network.c2s.C2SClientHello;
import me.justbecause.distantdecorations.network.c2s.C2SSubscriptionUpdate;
import me.justbecause.distantdecorations.network.s2c.S2CRegionDelta;
import me.justbecause.distantdecorations.network.s2c.S2CRegionSnapshot;
import me.justbecause.distantdecorations.network.s2c.S2CRegionUnload;
import me.justbecause.distantdecorations.server.storage.ServerDecorationRegion;
import me.justbecause.distantdecorations.server.storage.ServerDecorationWorldIndex;
import me.justbecause.distantdecorations.telemetry.TelemetryMetrics;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public final class ServerNetworkManager {
    private static final ServerNetworkManager INSTANCE = new ServerNetworkManager();

    public static final int PROTOCOL_VERSION = 1;
    public static final int MIN_RADIUS_CHUNKS = 16;
    public static final int DEFAULT_MAX_RADIUS_CHUNKS = 512; // 16 regions (8192 blocks)
    public static final int ABSOLUTE_MAX_RADIUS_CHUNKS = 1024; // 32 regions (16384 blocks)
    public static final int MAX_RECORDS_PER_SNAPSHOT_PART = 400;
    public static final int MAX_BYTES_PER_SNAPSHOT_PART = 32768; // 32 KiB target part size
    public static final int DEFAULT_MAX_BYTES_PER_TICK = 131072; // 128 KiB per tick per player
    public static final int MAX_REGIONS_MATERIALIZED_PER_TICK = 2; // Progressive construction budget (regions)
    public static final int MAX_RECORDS_MATERIALIZED_PER_TICK = 2000; // Progressive construction budget (records)
    public static final int MAX_IN_FLIGHT_LOADS_PER_PLAYER = 4; // Bounded concurrent async disk reads per player
    public static final int MAX_REGION_JOB_RETRIES = 3;
    public static final long FAILED_JOB_RETRY_BACKOFF_MS = 3000L;

    private static final class PlayerSubscription {
        // Rebound on respawn: the server replaces the ServerPlayer object.
        ServerPlayer player;
        int centerChunkX;
        int centerChunkZ;
        int radiusChunks = 64;
        boolean helloAccepted = false;
        Set<Identifier> supportedTypes = null;
        ResourceKey<Level> dimension;

        final Set<Long> desiredRegions = ConcurrentHashMap.newKeySet();
        final Set<Long> streamingRegions = ConcurrentHashMap.newKeySet();
        final Set<Long> syncedRegions = ConcurrentHashMap.newKeySet();

        final List<Long> pendingRegionJobs = Collections.synchronizedList(new ArrayList<>());
        final Set<Long> loadingRegions = Collections.synchronizedSet(new LinkedHashSet<>());
        final Queue<S2CRegionSnapshot> pendingPackets = new ConcurrentLinkedQueue<>();
        final Map<Long, List<S2CRegionDelta>> bufferedDeltas = new ConcurrentHashMap<>();
        final Map<Long, Integer> failedJobRetries = new ConcurrentHashMap<>();
        final Map<Long, Long> retryAfterTimestamp = new ConcurrentHashMap<>();

        PlayerSubscription(@org.jetbrains.annotations.Nullable ServerPlayer player) {
            this.player = player;
            this.centerChunkX = player != null ? (player.getBlockX() >> 4) : 0;
            this.centerChunkZ = player != null ? (player.getBlockZ() >> 4) : 0;
            this.dimension = player != null && player.level() != null ? player.level().dimension() : null;
        }
    }

    private final Map<UUID, PlayerSubscription> subscriptions = new ConcurrentHashMap<>();
    private final Map<ResourceKey<Level>, Map<Long, Integer>> activeRegionRefCounts = new ConcurrentHashMap<>();

    private ServerNetworkManager() {}

    public static ServerNetworkManager getInstance() {
        return INSTANCE;
    }

    private void incrementActiveRegion(@org.jetbrains.annotations.Nullable ResourceKey<Level> dimension, long regionKey) {
        if (dimension == null) {
            return;
        }
        activeRegionRefCounts.compute(dimension, (dim, counts) -> {
            Map<Long, Integer> map = counts != null ? counts : new ConcurrentHashMap<>();
            map.merge(regionKey, 1, Integer::sum);
            return map;
        });
    }

    private void addAllActiveRegions(@org.jetbrains.annotations.Nullable ResourceKey<Level> dimension, Collection<Long> regionKeys) {
        if (dimension == null || regionKeys.isEmpty()) {
            return;
        }
        activeRegionRefCounts.compute(dimension, (dim, counts) -> {
            Map<Long, Integer> map = counts != null ? counts : new ConcurrentHashMap<>();
            for (long key : regionKeys) {
                map.merge(key, 1, Integer::sum);
            }
            return map;
        });
    }

    private void decrementActiveRegion(@org.jetbrains.annotations.Nullable ResourceKey<Level> dimension, long regionKey) {
        if (dimension == null) {
            return;
        }
        activeRegionRefCounts.computeIfPresent(dimension, (dim, counts) -> {
            counts.computeIfPresent(regionKey, (k, v) -> v > 1 ? v - 1 : null);
            return counts.isEmpty() ? null : counts;
        });
    }

    private void removeAllActiveRegions(@org.jetbrains.annotations.Nullable ResourceKey<Level> dimension, Collection<Long> regionKeys) {
        if (dimension == null || regionKeys.isEmpty()) {
            return;
        }
        activeRegionRefCounts.computeIfPresent(dimension, (dim, counts) -> {
            for (long key : regionKeys) {
                counts.computeIfPresent(key, (k, v) -> v > 1 ? v - 1 : null);
            }
            return counts.isEmpty() ? null : counts;
        });
    }

    private Set<Long> getActiveRegionsView(ResourceKey<Level> dimension) {
        Map<Long, Integer> counts = activeRegionRefCounts.get(dimension);
        return counts != null ? Collections.unmodifiableSet(counts.keySet()) : Collections.emptySet();
    }

    /** Releases the region references of any subscription this one replaces. */
    private void putSubscription(UUID playerId, PlayerSubscription sub) {
        PlayerSubscription previous = subscriptions.put(playerId, sub);
        if (previous != null && previous.helloAccepted) {
            removeAllActiveRegions(previous.dimension, previous.desiredRegions);
        }
    }

    public void onPlayerJoin(ServerPlayer player) {
        putSubscription(player.getUUID(), new PlayerSubscription(player));
    }

    public void onPlayerLeave(ServerPlayer player) {
        PlayerSubscription removed = subscriptions.remove(player.getUUID());
        if (removed != null && removed.helloAccepted) {
            removeAllActiveRegions(removed.dimension, removed.desiredRegions);
        }
    }

    /**
     * Points the subscription at the player's new ServerPlayer object after a respawn.
     * Subscription state is kept: the client keeps its synced regions across a respawn.
     */
    public void onPlayerRespawn(ServerPlayer newPlayer) {
        PlayerSubscription sub = subscriptions.get(newPlayer.getUUID());
        if (sub != null) {
            sub.player = newPlayer;
        }
    }

    public void handleClientHello(ServerPlayer player, C2SClientHello hello) {
        if (hello.protocolVersion() != PROTOCOL_VERSION) {
            me.justbecause.distantdecorations.DistantDecorations.LOGGER.warn(
                "Rejecting client {} with incompatible Distant Decorations protocol version: {} (expected {})",
                player.getName().getString(), hello.protocolVersion(), PROTOCOL_VERSION
            );
            return;
        }

        PlayerSubscription sub = subscriptions.computeIfAbsent(player.getUUID(), k -> new PlayerSubscription(player));
        sub.player = player;
        boolean wasAccepted = sub.helloAccepted;
        sub.helloAccepted = true;
        sub.supportedTypes = hello.supportedTypes() != null ? new HashSet<>(hello.supportedTypes()) : Collections.emptySet();
        int requested = hello.requestedRadiusChunks();
        sub.radiusChunks = Math.max(MIN_RADIUS_CHUNKS, Math.min(requested, ABSOLUTE_MAX_RADIUS_CHUNKS));
        resetSubscriptionState(sub, player.level().dimension(), wasAccepted);
        updateSubscriptions(player, player.getBlockX() >> 4, player.getBlockZ() >> 4, sub.radiusChunks);
    }

    public void handleSubscriptionUpdate(ServerPlayer player, C2SSubscriptionUpdate update) {
        PlayerSubscription sub = subscriptions.get(player.getUUID());
        if (sub == null || !sub.helloAccepted) {
            return;
        }
        sub.player = player;

        int requested = update.requestedRadiusChunks();
        sub.radiusChunks = Math.max(MIN_RADIUS_CHUNKS, Math.min(requested, ABSOLUTE_MAX_RADIUS_CHUNKS));
        // Server is strictly authoritative for player location
        int authorativeChunkX = player.getBlockX() >> 4;
        int authorativeChunkZ = player.getBlockZ() >> 4;
        updateSubscriptions(player, authorativeChunkX, authorativeChunkZ, sub.radiusChunks);
    }

    public void updateSubscriptions(ServerPlayer player, int centerChunkX, int centerChunkZ, int radiusChunks) {
        PlayerSubscription sub = subscriptions.get(player.getUUID());
        if (sub == null || !sub.helloAccepted) {
            return;
        }

        ResourceKey<Level> currentDimension = player.level().dimension();
        if (!currentDimension.equals(sub.dimension)) {
            resetSubscriptionState(sub, currentDimension, true);
        }

        sub.centerChunkX = centerChunkX;
        sub.centerChunkZ = centerChunkZ;
        sub.radiusChunks = radiusChunks;

        int centerRegionX = ServerDecorationWorldIndex.chunkToRegionCoord(centerChunkX);
        int centerRegionZ = ServerDecorationWorldIndex.chunkToRegionCoord(centerChunkZ);
        int regionRadius = Math.max(1, (radiusChunks + 31) / 32);

        Set<Long> newDesired = new HashSet<>();
        for (int rx = centerRegionX - regionRadius; rx <= centerRegionX + regionRadius; rx++) {
            for (int rz = centerRegionZ - regionRadius; rz <= centerRegionZ + regionRadius; rz++) {
                newDesired.add(ServerDecorationWorldIndex.packRegionKey(rx, rz));
            }
        }

        // 1. Unload out-of-range regions
        List<Long> removedRegions = new ArrayList<>();
        try {
            Iterator<Long> desiredIter = sub.desiredRegions.iterator();
            while (desiredIter.hasNext()) {
                long key = desiredIter.next();
                if (!newDesired.contains(key)) {
                    desiredIter.remove();
                    removedRegions.add(key);
                    sub.syncedRegions.remove(key);
                    sub.streamingRegions.remove(key);
                    sub.loadingRegions.remove(key);
                    sub.bufferedDeltas.remove(key);
                    sub.failedJobRetries.remove(key);
                    sub.retryAfterTimestamp.remove(key);
                    synchronized (sub.pendingRegionJobs) {
                        sub.pendingRegionJobs.remove(key);
                    }
                    sub.pendingPackets.removeIf(pkt -> ServerDecorationWorldIndex.packRegionKey(pkt.regionX(), pkt.regionZ()) == key);

                    int rx = (int) (key >> 32);
                    int rz = (int) key;
                    if (ServerPlayNetworking.canSend(player, S2CRegionUnload.TYPE)) {
                        ServerPlayNetworking.send(player, new S2CRegionUnload(rx, rz));
                    }
                }
            }
        } finally {
            // Keys already left desiredRegions, so release their references even if a send throws.
            removeAllActiveRegions(sub.dimension, removedRegions);
        }

        // 2. Identify newly desired regions
        List<Long> newlyAdded = new ArrayList<>();
        for (long key : newDesired) {
            if (sub.desiredRegions.add(key)) {
                newlyAdded.add(key);
            }
        }
        addAllActiveRegions(sub.dimension, newlyAdded);

        // 3. Sort newly added regions nearest-first
        newlyAdded.sort(Comparator.comparingDouble(key -> {
            int rx = (int) (key >> 32);
            int rz = (int) (long) key;
            int dx = rx - centerRegionX;
            int dz = rz - centerRegionZ;
            return dx * dx + dz * dz;
        }));

        // 4. Append newly added regions to pending jobs (preserving active streaming & existing jobs)
        sub.pendingRegionJobs.addAll(newlyAdded);
    }

    private void resetSubscriptionState(PlayerSubscription sub, ResourceKey<Level> dimension, boolean wasAccepted) {
        if (wasAccepted) {
            removeAllActiveRegions(sub.dimension, sub.desiredRegions);
        }
        sub.dimension = dimension;
        sub.desiredRegions.clear();
        sub.streamingRegions.clear();
        sub.loadingRegions.clear();
        sub.syncedRegions.clear();
        sub.bufferedDeltas.clear();
        sub.failedJobRetries.clear();
        sub.retryAfterTimestamp.clear();
        synchronized (sub.pendingRegionJobs) {
            sub.pendingRegionJobs.clear();
        }
        sub.pendingPackets.clear();
    }

    public void tick(ServerLevel level) {
        ServerDecorationWorldIndex index = ServerDecorationManager.getInstance().getIndex(level);
        if (index == null) {
            return;
        }
        tickInternal(level.dimension(), index, level);
    }

    public void tick(ResourceKey<Level> dimension) {
        ServerDecorationWorldIndex index = ServerDecorationManager.getInstance().getIndex(dimension);
        if (index == null) {
            return;
        }
        tickInternal(dimension, index, null);
    }

    private void tickInternal(ResourceKey<Level> dimension, ServerDecorationWorldIndex index, @org.jetbrains.annotations.Nullable ServerLevel level) {
        if (level != null) {
            for (PlayerSubscription sub : subscriptions.values()) {
                if (sub.helloAccepted && sub.player != null) {
                    boolean enteredThisLevel = sub.player.level() == level && !dimension.equals(sub.dimension);
                    boolean leftThisLevel = dimension.equals(sub.dimension) && sub.player.level() != level;
                    if (enteredThisLevel || leftThisLevel) {
                        updateSubscriptions(
                            sub.player,
                            sub.player.getBlockX() >> 4,
                            sub.player.getBlockZ() >> 4,
                            sub.radiusChunks
                        );
                    }
                }
            }
        }

        // Run index tick for dirty region flushing and eviction
        index.tick(getActiveRegionsView(dimension));

        // Process progressive snapshot materialization and byte-budgeted streaming
        for (PlayerSubscription sub : subscriptions.values()) {
            if (!sub.helloAccepted) {
                continue;
            }
            if (level != null && sub.player != null && (sub.player.level() != level || !sub.player.isAlive())) {
                continue;
            }
            if (sub.player == null && !dimension.equals(sub.dimension)) {
                continue;
            }

            // A. Progressive snapshot construction (bounded CPU/record budget, non-blocking disk I/O)
            int materializedRegions = 0;
            int materializedRecords = 0;
            long now = System.currentTimeMillis();

            // A1. Check regions already loading asynchronously; materialize any that finished
            List<Long> loadingSnapshot;
            synchronized (sub.loadingRegions) {
                loadingSnapshot = sub.loadingRegions.isEmpty() ? Collections.emptyList() : new ArrayList<>(sub.loadingRegions);
            }
            for (Long loadingKey : loadingSnapshot) {
                if (materializedRegions >= MAX_REGIONS_MATERIALIZED_PER_TICK
                        || materializedRecords >= MAX_RECORDS_MATERIALIZED_PER_TICK
                        || sub.pendingPackets.size() >= 16) {
                    break;
                }
                if (!sub.desiredRegions.contains(loadingKey) || sub.syncedRegions.contains(loadingKey)) {
                    sub.loadingRegions.remove(loadingKey);
                    continue;
                }

                int rx = (int) (loadingKey >> 32);
                int rz = (int) (long) loadingKey;
                ServerDecorationWorldIndex.RegionAccessResult access = index.tryGetOrStartRegionLoad(rx, rz);
                switch (access.status()) {
                    case LOADING -> {
                        // Still loading on background I/O executor; never block Server thread.
                    }
                    case READY -> {
                        sub.loadingRegions.remove(loadingKey);
                        materializedRecords += materializeRegionSnapshot(sub, rx, rz, loadingKey, access.region());
                        materializedRegions++;
                    }
                    case FAILED -> {
                        sub.loadingRegions.remove(loadingKey);
                        materializedRegions++; // Consumes work budget!
                        handleFailedRegionJob(sub, rx, rz, loadingKey, now, access.error());
                    }
                }
            }

            // A2. Process pending jobs: resident/known-missing regions materialize immediately,
            // cold regions kick off deduplicated async loads up to MAX_IN_FLIGHT_LOADS_PER_PLAYER.
            int asyncLoadsStarted = 0;
            while (materializedRegions < MAX_REGIONS_MATERIALIZED_PER_TICK
                    && materializedRecords < MAX_RECORDS_MATERIALIZED_PER_TICK
                    && !sub.pendingRegionJobs.isEmpty()
                    && sub.pendingPackets.size() < 16) {
                if (sub.loadingRegions.size() >= MAX_IN_FLIGHT_LOADS_PER_PLAYER
                        || asyncLoadsStarted >= MAX_IN_FLIGHT_LOADS_PER_PLAYER) {
                    break;
                }

                Long nextKey;
                synchronized (sub.pendingRegionJobs) {
                    if (sub.pendingRegionJobs.isEmpty()) {
                        break;
                    }
                    int readyIndex = -1;
                    for (int i = 0; i < sub.pendingRegionJobs.size(); i++) {
                        long k = sub.pendingRegionJobs.get(i);
                        long cooldown = sub.retryAfterTimestamp.getOrDefault(k, 0L);
                        if (now >= cooldown) {
                            readyIndex = i;
                            break;
                        }
                    }
                    if (readyIndex == -1) {
                        break;
                    }
                    nextKey = sub.pendingRegionJobs.remove(readyIndex);
                }

                if (!sub.desiredRegions.contains(nextKey)
                        || sub.syncedRegions.contains(nextKey)
                        || sub.loadingRegions.contains(nextKey)) {
                    continue;
                }

                int rx = (int) (nextKey >> 32);
                int rz = (int) (long) nextKey;

                ServerDecorationWorldIndex.RegionAccessResult access = index.tryGetOrStartRegionLoad(rx, rz);
                switch (access.status()) {
                    case READY -> {
                        materializedRecords += materializeRegionSnapshot(sub, rx, rz, nextKey, access.region());
                        materializedRegions++;
                    }
                    case LOADING -> {
                        synchronized (sub.loadingRegions) {
                            if (sub.desiredRegions.contains(nextKey) && !sub.syncedRegions.contains(nextKey)) {
                                sub.loadingRegions.add(nextKey);
                            }
                        }
                        asyncLoadsStarted++;
                    }
                    case FAILED -> {
                        materializedRegions++; // Consumes work budget!
                        handleFailedRegionJob(sub, rx, rz, nextKey, now, access.error());
                    }
                }
            }

            // B. Byte-budgeted packet transmission
            int bytesSentThisTick = 0;
            while (!sub.pendingPackets.isEmpty()) {
                S2CRegionSnapshot packet = sub.pendingPackets.peek();
                if (packet == null) {
                    break;
                }

                int estimatedBytes = estimatePacketBytes(packet);
                if (bytesSentThisTick > 0 && bytesSentThisTick + estimatedBytes > DEFAULT_MAX_BYTES_PER_TICK) {
                    // Hard byte budget reached for this tick
                    break;
                }

                sub.pendingPackets.poll();
                if (sub.player != null && ServerPlayNetworking.canSend(sub.player, S2CRegionSnapshot.TYPE)) {
                    ServerPlayNetworking.send(sub.player, packet);
                    TelemetryMetrics.SERVER_SNAPSHOTS_SENT.incrementAndGet();
                    TelemetryMetrics.SERVER_METADATA_BYTES_SENT.addAndGet(estimatedBytes);
                    bytesSentThisTick += estimatedBytes;
                } else if (sub.player == null) {
                    bytesSentThisTick += estimatedBytes;
                }

                // If this packet completes the snapshot for a region
                if (packet.partIndex() == packet.partCount() - 1) {
                    long key = ServerDecorationWorldIndex.packRegionKey(packet.regionX(), packet.regionZ());
                    sub.streamingRegions.remove(key);
                    sub.syncedRegions.add(key);

                    // Replay any buffered deltas that arrived while this snapshot was streaming
                    List<S2CRegionDelta> buffered = sub.bufferedDeltas.remove(key);
                    if (buffered != null) {
                        for (S2CRegionDelta delta : buffered) {
                            if (sub.player != null && ServerPlayNetworking.canSend(sub.player, S2CRegionDelta.TYPE)) {
                                ServerPlayNetworking.send(sub.player, delta);
                                TelemetryMetrics.SERVER_DELTAS_SENT.incrementAndGet();
                            }
                        }
                    }
                }
            }
        }
    }

    private int materializeRegionSnapshot(PlayerSubscription sub, int rx, int rz, long regionKey, ServerDecorationRegion region) {
        sub.streamingRegions.add(regionKey);
        sub.failedJobRetries.remove(regionKey);
        sub.retryAfterTimestamp.remove(regionKey);

        Collection<DecorationRecord> allRecords = region.getAllRecords();
        List<DecorationRecord> filteredRecords = new ArrayList<>();
        for (DecorationRecord rec : allRecords) {
            if (rec.payload() != null && rec.payload().length > DecorationRecord.MAX_PAYLOAD_BYTES) {
                continue; // skip oversized provider payloads
            }
            if (!me.justbecause.distantdecorations.config.DistantDecorationsConfig.isProviderEnabled(rec.id().type())) {
                continue;
            }
            if (sub.supportedTypes == null || sub.supportedTypes.contains(rec.id().type())) {
                filteredRecords.add(rec);
            }
        }

        List<S2CRegionSnapshot> parts = chunkSnapshot(rx, rz, region.revision(), filteredRecords);
        sub.pendingPackets.addAll(parts);
        return filteredRecords.size();
    }

    private void handleFailedRegionJob(PlayerSubscription sub, int rx, int rz, long regionKey, long now, @org.jetbrains.annotations.Nullable Throwable error) {
        int retries = sub.failedJobRetries.merge(regionKey, 1, Integer::sum);
        String playerName = sub.player != null ? sub.player.getName().getString() : "test-player";
        String message = error != null ? error.getMessage() : "unknown storage error";
        if (retries <= MAX_REGION_JOB_RETRIES) {
            sub.retryAfterTimestamp.put(regionKey, now + FAILED_JOB_RETRY_BACKOFF_MS);
            synchronized (sub.pendingRegionJobs) {
                sub.pendingRegionJobs.add(regionKey);
            }
            DistantDecorations.LOGGER.warn("Region [{}, {}] snapshot deferred for player {} (attempt {}/{}): {}",
                rx, rz, playerName, retries, MAX_REGION_JOB_RETRIES, message);
        } else {
            DistantDecorations.LOGGER.error("Region [{}, {}] snapshot abandoned for player {} after {} failed attempts: {}",
                rx, rz, playerName, retries, message);
        }
    }

    private List<S2CRegionSnapshot> chunkSnapshot(int rx, int rz, long revision, List<DecorationRecord> records) {
        if (records.isEmpty()) {
            return List.of(new S2CRegionSnapshot(rx, rz, revision, 0, 1, Collections.emptyList()));
        }

        List<List<DecorationRecord>> parts = new ArrayList<>();
        List<DecorationRecord> currentPart = new ArrayList<>();
        int currentBytes = 0;

        for (DecorationRecord r : records) {
            int recordBytes = 64 + (r.payload() != null ? r.payload().length : 0);
            if (!currentPart.isEmpty() && (currentPart.size() >= MAX_RECORDS_PER_SNAPSHOT_PART || currentBytes + recordBytes > MAX_BYTES_PER_SNAPSHOT_PART)) {
                parts.add(currentPart);
                currentPart = new ArrayList<>();
                currentBytes = 0;
            }
            currentPart.add(r);
            currentBytes += recordBytes;
        }
        if (!currentPart.isEmpty()) {
            parts.add(currentPart);
        }

        int partCount = parts.size();
        List<S2CRegionSnapshot> packets = new ArrayList<>(partCount);
        for (int p = 0; p < partCount; p++) {
            packets.add(new S2CRegionSnapshot(rx, rz, revision, p, partCount, parts.get(p)));
        }
        return packets;
    }

    private static int estimatePacketBytes(S2CRegionSnapshot packet) {
        int bytes = 32; // base header (rx, rz, revision, partIndex, partCount, list size)
        for (DecorationRecord r : packet.records()) {
            bytes += 64 + (r.payload() != null ? r.payload().length : 0);
        }
        return bytes;
    }

    public void broadcastDelta(ResourceKey<Level> dim, int regionX, int regionZ, long revision, List<DecorationRecord> additions, List<DecorationId> removals) {
        long regionKey = ServerDecorationWorldIndex.packRegionKey(regionX, regionZ);

        for (PlayerSubscription sub : subscriptions.values()) {
            if (sub.player == null
                    || !sub.player.level().dimension().equals(dim)
                    || !sub.dimension.equals(dim)
                    || !sub.helloAccepted
                    || !sub.desiredRegions.contains(regionKey)) {
                continue;
            }

            List<DecorationRecord> filteredAdditions = new ArrayList<>();
            for (DecorationRecord add : additions) {
                if (add.payload() != null && add.payload().length > DecorationRecord.MAX_PAYLOAD_BYTES) {
                    continue;
                }
                if (!me.justbecause.distantdecorations.config.DistantDecorationsConfig.isProviderEnabled(add.id().type())) {
                    continue;
                }
                if (sub.supportedTypes == null || sub.supportedTypes.contains(add.id().type())) {
                    filteredAdditions.add(add);
                }
            }

            if (filteredAdditions.isEmpty() && removals.isEmpty()) {
                continue;
            }

            S2CRegionDelta deltaPacket = new S2CRegionDelta(regionX, regionZ, revision, filteredAdditions, removals);

            if (sub.syncedRegions.contains(regionKey)) {
                // Region snapshot is fully synced on client, transmit delta immediately
                if (ServerPlayNetworking.canSend(sub.player, S2CRegionDelta.TYPE)) {
                    ServerPlayNetworking.send(sub.player, deltaPacket);
                    TelemetryMetrics.SERVER_DELTAS_SENT.incrementAndGet();
                }
            } else if (sub.streamingRegions.contains(regionKey)) {
                // Snapshot is in-flight! Buffer delta to transmit immediately after final snapshot part
                sub.bufferedDeltas.computeIfAbsent(regionKey, k -> Collections.synchronizedList(new ArrayList<>())).add(deltaPacket);
            }
            // If region is in pendingRegionJobs, it will be materialized with the latest revision when it runs
        }
    }

    public void registerSubscriptionForTesting(ServerPlayer player, boolean helloAccepted) {
        PlayerSubscription sub = new PlayerSubscription(player);
        sub.helloAccepted = helloAccepted;
        putSubscription(player.getUUID(), sub);
    }

    public void registerTestSubscription(UUID playerId, ResourceKey<Level> dim, boolean helloAccepted) {
        PlayerSubscription sub = new PlayerSubscription(null);
        sub.dimension = dim;
        sub.helloAccepted = helloAccepted;
        putSubscription(playerId, sub);
    }

    public int getPendingPacketsCountForTesting(UUID playerId) {
        PlayerSubscription sub = subscriptions.get(playerId);
        return sub != null ? sub.pendingPackets.size() : 0;
    }

    public void clearRetryCooldownForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        if (sub != null) {
            sub.retryAfterTimestamp.remove(regionKey);
        }
    }

    public void enqueuePendingJobForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        if (sub != null) {
            if (sub.desiredRegions.add(regionKey) && sub.helloAccepted) {
                incrementActiveRegion(sub.dimension, regionKey);
            }
            synchronized (sub.pendingRegionJobs) {
                sub.pendingRegionJobs.add(regionKey);
            }
        }
    }

    public void removeTestSubscription(UUID playerId) {
        PlayerSubscription removed = subscriptions.remove(playerId);
        if (removed != null && removed.helloAccepted) {
            removeAllActiveRegions(removed.dimension, removed.desiredRegions);
        }
    }

    public void unsubscribeRegionForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        if (sub != null && sub.desiredRegions.remove(regionKey) && sub.helloAccepted) {
            sub.loadingRegions.remove(regionKey);
            decrementActiveRegion(sub.dimension, regionKey);
        }
    }

    public boolean isRegionLoadingForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        return sub != null && sub.loadingRegions.contains(regionKey);
    }

    public boolean isRegionSyncedForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        return sub != null && sub.syncedRegions.contains(regionKey);
    }

    public boolean isRegionStreamingForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        return sub != null && sub.streamingRegions.contains(regionKey);
    }

    public boolean isRegionPendingForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        if (sub == null) return false;
        synchronized (sub.pendingRegionJobs) {
            return sub.pendingRegionJobs.contains(regionKey);
        }
    }

    public int getFailedAttemptsForTesting(UUID playerId, long regionKey) {
        PlayerSubscription sub = subscriptions.get(playerId);
        return sub != null ? sub.failedJobRetries.getOrDefault(regionKey, 0) : 0;
    }

    public void clearForTesting() {
        subscriptions.clear();
        activeRegionRefCounts.clear();
    }
}


