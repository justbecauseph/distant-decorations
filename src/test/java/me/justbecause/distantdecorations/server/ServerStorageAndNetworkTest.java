package me.justbecause.distantdecorations.server;

import io.netty.buffer.Unpooled;
import me.justbecause.distantdecorations.api.DecorationId;
import me.justbecause.distantdecorations.api.DecorationRecord;
import me.justbecause.distantdecorations.network.c2s.C2SClientHello;
import me.justbecause.distantdecorations.network.c2s.C2SSubscriptionUpdate;
import me.justbecause.distantdecorations.network.s2c.S2CRegionDelta;
import me.justbecause.distantdecorations.network.s2c.S2CRegionSnapshot;
import me.justbecause.distantdecorations.network.s2c.S2CRegionUnload;
import me.justbecause.distantdecorations.server.storage.ServerDecorationRegion;
import me.justbecause.distantdecorations.server.storage.ServerDecorationWorldIndex;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class ServerStorageAndNetworkTest {

    @Test
    public void testServerDecorationRegionStreamRoundTrip() throws Exception {
        ServerDecorationRegion region = new ServerDecorationRegion(2, -3);

        Identifier type = Identifier.fromNamespaceAndPath("test", "painting");
        ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("minecraft", "overworld"));
        BlockPos pos = new BlockPos(2 * 512 + 10, 64, -3 * 512 + 20);

        DecorationId id = new DecorationId(type, dim, pos);
        AABB bounds = new AABB(pos.getX(), 64.0, pos.getZ(), pos.getX() + 2, 66.0, pos.getZ() + 0.1);
        DecorationRecord record = new DecorationRecord(id, bounds, 100L, new byte[]{1, 2, 3});

        region.addOrUpdate(record);
        assertEquals(1, region.size());
        assertTrue(region.isDirty());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        region.writeToStream(dos);

        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()));
        ServerDecorationRegion deserialized = ServerDecorationRegion.readFromStream(dis);

        assertEquals(region.regionX(), deserialized.regionX());
        assertEquals(region.regionZ(), deserialized.regionZ());
        assertEquals(region.revision(), deserialized.revision());
        assertEquals(1, deserialized.size());

        List<DecorationRecord> inChunk = deserialized.getDecorationsInChunk(pos.getX() >> 4, pos.getZ() >> 4);
        assertEquals(1, inChunk.size());
        assertEquals(record, inChunk.get(0));
    }

    @Test
    public void testC2SClientHelloPacketRoundTrip() {
        C2SClientHello hello = new C2SClientHello(
            1,
            List.of(Identifier.fromNamespaceAndPath("test", "type1"), Identifier.fromNamespaceAndPath("test", "type2")),
            128
        );

        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), null);
        C2SClientHello.CODEC.encode(buf, hello);

        C2SClientHello decoded = C2SClientHello.CODEC.decode(buf);
        buf.release();

        assertEquals(hello.protocolVersion(), decoded.protocolVersion());
        assertEquals(hello.supportedTypes(), decoded.supportedTypes());
        assertEquals(hello.requestedRadiusChunks(), decoded.requestedRadiusChunks());
    }

    @Test
    public void testC2SSubscriptionUpdatePacketRoundTrip() {
        C2SSubscriptionUpdate update = new C2SSubscriptionUpdate(50, -100, 64);

        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), null);
        C2SSubscriptionUpdate.CODEC.encode(buf, update);

        C2SSubscriptionUpdate decoded = C2SSubscriptionUpdate.CODEC.decode(buf);
        buf.release();

        assertEquals(update.centerChunkX(), decoded.centerChunkX());
        assertEquals(update.centerChunkZ(), decoded.centerChunkZ());
        assertEquals(update.requestedRadiusChunks(), decoded.requestedRadiusChunks());
    }

    @Test
    public void testS2CRegionSnapshotPacketRoundTrip() {
        Identifier type = Identifier.fromNamespaceAndPath("test", "frame");
        ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("minecraft", "overworld"));
        DecorationId id = new DecorationId(type, dim, new BlockPos(100, 64, 200));
        DecorationRecord record = new DecorationRecord(id, new AABB(100, 64, 200, 102, 66, 200.1), 5L, new byte[]{9, 8, 7});

        S2CRegionSnapshot snapshot = new S2CRegionSnapshot(1, 2, 5L, 0, 1, List.of(record));

        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), null);
        S2CRegionSnapshot.CODEC.encode(buf, snapshot);

        S2CRegionSnapshot decoded = S2CRegionSnapshot.CODEC.decode(buf);
        buf.release();

        assertEquals(snapshot.regionX(), decoded.regionX());
        assertEquals(snapshot.regionZ(), decoded.regionZ());
        assertEquals(snapshot.revision(), decoded.revision());
        assertEquals(snapshot.partIndex(), decoded.partIndex());
        assertEquals(snapshot.partCount(), decoded.partCount());
        assertEquals(snapshot.records(), decoded.records());
    }

    @Test
    public void testS2CRegionDeltaPacketRoundTrip() {
        Identifier type = Identifier.fromNamespaceAndPath("test", "frame");
        ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("minecraft", "overworld"));
        DecorationId id1 = new DecorationId(type, dim, new BlockPos(100, 64, 200));
        DecorationRecord record = new DecorationRecord(id1, new AABB(100, 64, 200, 102, 66, 200.1), 10L, new byte[]{4, 5});
        DecorationId id2 = new DecorationId(type, dim, new BlockPos(200, 64, 300));

        S2CRegionDelta delta = new S2CRegionDelta(1, 2, 10L, List.of(record), List.of(id2));

        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), null);
        S2CRegionDelta.CODEC.encode(buf, delta);

        S2CRegionDelta decoded = S2CRegionDelta.CODEC.decode(buf);
        buf.release();

        assertEquals(delta.regionX(), decoded.regionX());
        assertEquals(delta.regionZ(), decoded.regionZ());
        assertEquals(delta.revision(), decoded.revision());
        assertEquals(delta.additionsAndUpdates(), decoded.additionsAndUpdates());
        assertEquals(delta.removals(), decoded.removals());
    }

    @Test
    public void testS2CRegionUnloadPacketRoundTrip() {
        S2CRegionUnload unload = new S2CRegionUnload(-4, 8);

        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), null);
        S2CRegionUnload.CODEC.encode(buf, unload);

        S2CRegionUnload decoded = S2CRegionUnload.CODEC.decode(buf);
        buf.release();

        assertEquals(unload.regionX(), decoded.regionX());
        assertEquals(unload.regionZ(), decoded.regionZ());
    }

    @Test
    public void testMaintenanceIntervalDoesNotFlushEveryTick() throws Exception {
        Path tempDir = Files.createTempDirectory("dd_test_maintenance");
        try {
            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir);
            ServerDecorationRegion r = index.getOrCreateRegion(0, 0);

            Identifier type = Identifier.fromNamespaceAndPath("test", "painting");
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("minecraft", "overworld"));
            DecorationRecord rec = new DecorationRecord(
                new DecorationId(type, dim, new BlockPos(10, 64, 10)),
                new AABB(10, 64, 10, 11, 65, 10.1),
                1L,
                new byte[]{1, 2}
            );
            r.addOrUpdate(rec);
            assertTrue(r.isDirty(), "Region must be dirty after record insertion");

            Path regionFile = tempDir.resolve("r.0.0.dat");
            assertFalse(Files.exists(regionFile), "Region file must not exist before flush");

            // Ticks 1 to 99: Periodic maintenance must NOT run
            for (int t = 1; t <= 99; t++) {
                index.tick(Collections.emptySet());
                assertTrue(r.isDirty(), "Region must remain dirty on tick " + t);
                assertFalse(Files.exists(regionFile), "File must not be written on tick " + t);
            }

            // Tick 100: Maintenance interval fires, dirty region is flushed to disk!
            index.tick(Collections.emptySet());
            assertFalse(r.isDirty(), "Region must be clean after tick 100 flush");
            assertTrue(Files.exists(regionFile), "Region file must now exist on disk");

            // Verify disk content round-trip
            ServerDecorationWorldIndex reloadedIndex = new ServerDecorationWorldIndex(null, tempDir);
            ServerDecorationRegion reloadedRegion = reloadedIndex.getOrCreateRegion(0, 0);
            assertEquals(1, reloadedRegion.size());
            assertEquals(1, reloadedIndex.getTotalIndexedDecorations());
        } finally {
            // Clean up temp directory
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testBlockedRegionDoesNotThrowDuringNetworkTickAndPermitsHealthyJobs() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_network_containment");
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "network_containment_dim"));
            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir);
            manager.registerIndexForTesting(dim, index);

            // Region (1, 1) is blocked (simulate prior quarantine or read error)
            index.blockRegionForTesting(1, 1);
            long blockedKeyA = ServerDecorationWorldIndex.packRegionKey(1, 1);

            // Region (2, 2) is healthy region B
            long healthyKeyB = ServerDecorationWorldIndex.packRegionKey(2, 2);
            ServerDecorationRegion healthyRegionB = index.getOrCreateRegion(2, 2);
            Identifier type = Identifier.fromNamespaceAndPath("test", "painting");
            BlockPos posB = new BlockPos(2 * 512 + 10, 64, 2 * 512 + 10);
            DecorationId idB = new DecorationId(type, dim, posB);
            AABB boundsB = new AABB(posB.getX(), 64.0, posB.getZ(), posB.getX() + 1, 65.0, posB.getZ() + 0.1);
            healthyRegionB.addOrUpdate(new DecorationRecord(idB, boundsB, 1L, new byte[]{1, 2, 3}));

            // Region (3, 3) is healthy region C
            long healthyKeyC = ServerDecorationWorldIndex.packRegionKey(3, 3);
            ServerDecorationRegion healthyRegionC = index.getOrCreateRegion(3, 3);
            BlockPos posC = new BlockPos(3 * 512 + 10, 64, 3 * 512 + 10);
            DecorationId idC = new DecorationId(type, dim, posC);
            AABB boundsC = new AABB(posC.getX(), 64.0, posC.getZ(), posC.getX() + 1, 65.0, posC.getZ() + 0.1);
            healthyRegionC.addOrUpdate(new DecorationRecord(idC, boundsC, 1L, new byte[]{4, 5, 6}));

            UUID playerId = UUID.randomUUID();
            netManager.registerTestSubscription(playerId, dim, true);

            // Enqueue: blocked A, healthy B, healthy C (budget limit is 2 regions per tick)
            netManager.enqueuePendingJobForTesting(playerId, blockedKeyA);
            netManager.enqueuePendingJobForTesting(playerId, healthyKeyB);
            netManager.enqueuePendingJobForTesting(playerId, healthyKeyC);

            // Tick 1: Network tick MUST NOT throw RegionStorageException!
            assertDoesNotThrow(() -> netManager.tick(dim), "Network tick must contain RegionStorageException");

            // Assertions after Tick 1:
            // - Blocked A consumed 1 budget, failed, and is deferred
            assertFalse(netManager.isRegionSyncedForTesting(playerId, blockedKeyA), "Blocked region A must NOT be marked synced");
            assertFalse(netManager.isRegionStreamingForTesting(playerId, blockedKeyA), "Blocked region A must NOT be marked streaming");
            assertEquals(1, netManager.getFailedAttemptsForTesting(playerId, blockedKeyA), "Blocked region A should have 1 failed attempt recorded");
            assertTrue(netManager.isRegionPendingForTesting(playerId, blockedKeyA), "Blocked region A should be deferred back to pending jobs");

            // - Healthy B consumed 2nd budget slot, succeeded, and progressed to synced
            assertTrue(netManager.isRegionSyncedForTesting(playerId, healthyKeyB), "Healthy region B should progress to synced in tick 1");
            assertFalse(netManager.isRegionPendingForTesting(playerId, healthyKeyB), "Healthy region B should no longer be pending");

            // - Healthy C could NOT be attempted in Tick 1 because budget (2) was consumed by A + B!
            assertFalse(netManager.isRegionSyncedForTesting(playerId, healthyKeyC), "Healthy region C must NOT be synced after tick 1 (budget exhausted by A+B)");
            assertFalse(netManager.isRegionStreamingForTesting(playerId, healthyKeyC), "Healthy region C must NOT be streaming after tick 1");
            assertTrue(netManager.isRegionPendingForTesting(playerId, healthyKeyC), "Healthy region C must remain pending after tick 1 proves budget consumption");

            // Tick 2: Blocked A is in retry cooldown (3000ms), so healthy C can now be processed within budget
            netManager.tick(dim);
            assertEquals(1, netManager.getFailedAttemptsForTesting(playerId, blockedKeyA), "Cooldown must prevent premature retry of A");
            assertTrue(netManager.isRegionSyncedForTesting(playerId, healthyKeyC), "Healthy region C should complete and be synced in tick 2");
            assertFalse(netManager.isRegionPendingForTesting(playerId, healthyKeyC), "Healthy region C should no longer be pending after tick 2");

            // Clear cooldown to simulate backoff expiration and tick 2nd attempt for A
            netManager.clearRetryCooldownForTesting(playerId, blockedKeyA);
            netManager.tick(dim);
            assertEquals(2, netManager.getFailedAttemptsForTesting(playerId, blockedKeyA), "Attempt 2 should be recorded");
            assertTrue(netManager.isRegionPendingForTesting(playerId, blockedKeyA));

            // Clear cooldown and tick 3rd attempt for A
            netManager.clearRetryCooldownForTesting(playerId, blockedKeyA);
            netManager.tick(dim);
            assertEquals(3, netManager.getFailedAttemptsForTesting(playerId, blockedKeyA), "Attempt 3 should be recorded");
            assertTrue(netManager.isRegionPendingForTesting(playerId, blockedKeyA));

            // Clear cooldown and tick 4th attempt for A: exceeds MAX_REGION_JOB_RETRIES (3) -> job is abandoned and not re-enqueued
            netManager.clearRetryCooldownForTesting(playerId, blockedKeyA);
            netManager.tick(dim);
            assertEquals(4, netManager.getFailedAttemptsForTesting(playerId, blockedKeyA), "Attempt 4 should record failure");
            assertFalse(netManager.isRegionPendingForTesting(playerId, blockedKeyA), "Abandoned job must not be re-enqueued after exceeding max retries");
        } finally {
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testActiveRegionRefCountingProtectsSharedRegionUntilLastSubscriberLeaves() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_refcount_eviction");
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "refcount_dim"));
            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir);
            manager.registerIndexForTesting(dim, index);

            long key = ServerDecorationWorldIndex.packRegionKey(4, 4);
            ServerDecorationRegion region = index.getOrCreateRegion(4, 4);
            Identifier type = Identifier.fromNamespaceAndPath("test", "painting");
            BlockPos pos = new BlockPos(4 * 512 + 10, 64, 4 * 512 + 10);
            region.addOrUpdate(new DecorationRecord(
                new DecorationId(type, dim, pos),
                new AABB(pos.getX(), 64.0, pos.getZ(), pos.getX() + 1, 65.0, pos.getZ() + 0.1),
                1L,
                new byte[]{1, 2, 3}
            ));
            assertTrue(index.saveRegionToFile(region));

            Field lastAccessField = ServerDecorationRegion.class.getDeclaredField("lastAccessTime");
            lastAccessField.setAccessible(true);
            lastAccessField.set(region, System.currentTimeMillis() - (ServerDecorationWorldIndex.RESIDENCY_TIMEOUT_MS + 10_000L));

            UUID player1 = UUID.randomUUID();
            UUID player2 = UUID.randomUUID();
            netManager.registerTestSubscription(player1, dim, true);
            netManager.registerTestSubscription(player2, dim, true);
            netManager.enqueuePendingJobForTesting(player1, key);
            netManager.enqueuePendingJobForTesting(player1, key);
            netManager.enqueuePendingJobForTesting(player2, key);

            // Drain initial snapshot materialization so getAllRecords() does not refresh lastAccessTime afterward
            netManager.tick(dim);
            lastAccessField.set(region, System.currentTimeMillis() - (ServerDecorationWorldIndex.RESIDENCY_TIMEOUT_MS + 10_000L));

            for (int t = 0; t < ServerDecorationWorldIndex.MAINTENANCE_INTERVAL_TICKS; t++) {
                netManager.tick(dim);
            }
            assertNotNull(index.getRegion(4, 4), "Region must stay resident while two subscribers hold references");

            netManager.removeTestSubscription(player1);
            for (int t = 0; t < ServerDecorationWorldIndex.MAINTENANCE_INTERVAL_TICKS; t++) {
                netManager.tick(dim);
            }
            assertNotNull(index.getRegion(4, 4), "Region must stay resident while second subscriber still holds a reference");

            netManager.unsubscribeRegionForTesting(player2, key);
            for (int t = 0; t < ServerDecorationWorldIndex.MAINTENANCE_INTERVAL_TICKS; t++) {
                netManager.tick(dim);
            }
            assertNull(index.getRegion(4, 4), "Region must be evicted once the last subscriber releases it");
        } finally {
            manager.clearForTesting();
            netManager.clearForTesting();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testReplacedSubscriptionReleasesItsRegionReferences() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_replaced_subscription");
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "replaced_dim"));
            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir);
            manager.registerIndexForTesting(dim, index);

            long key = ServerDecorationWorldIndex.packRegionKey(6, 6);
            ServerDecorationRegion region = index.getOrCreateRegion(6, 6);
            Field lastAccessField = ServerDecorationRegion.class.getDeclaredField("lastAccessTime");
            lastAccessField.setAccessible(true);

            UUID player = UUID.randomUUID();
            netManager.registerTestSubscription(player, dim, true);
            netManager.enqueuePendingJobForTesting(player, key);

            // Drain snapshot materialization so it does not refresh lastAccessTime afterward
            netManager.tick(dim);

            // Same player id subscribes again without a leave in between
            netManager.registerTestSubscription(player, dim, true);

            lastAccessField.set(region, System.currentTimeMillis() - (ServerDecorationWorldIndex.RESIDENCY_TIMEOUT_MS + 10_000L));
            for (int t = 0; t < ServerDecorationWorldIndex.MAINTENANCE_INTERVAL_TICKS; t++) {
                netManager.tick(dim);
            }
            assertNull(index.getRegion(6, 6), "A replaced subscription must not keep its regions pinned");
        } finally {
            manager.clearForTesting();
            netManager.clearForTesting();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testUnacceptedSubscriptionDoesNotPinRegionFromEviction() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_unaccepted_eviction");
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "unaccepted_dim"));
            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir);
            manager.registerIndexForTesting(dim, index);

            long key = ServerDecorationWorldIndex.packRegionKey(5, 5);
            ServerDecorationRegion region = index.getOrCreateRegion(5, 5);
            Identifier type = Identifier.fromNamespaceAndPath("test", "painting");
            BlockPos pos = new BlockPos(5 * 512 + 10, 64, 5 * 512 + 10);
            region.addOrUpdate(new DecorationRecord(
                new DecorationId(type, dim, pos),
                new AABB(pos.getX(), 64.0, pos.getZ(), pos.getX() + 1, 65.0, pos.getZ() + 0.1),
                1L,
                new byte[]{1, 2, 3}
            ));
            assertTrue(index.saveRegionToFile(region));

            Field lastAccessField = ServerDecorationRegion.class.getDeclaredField("lastAccessTime");
            lastAccessField.setAccessible(true);
            lastAccessField.set(region, System.currentTimeMillis() - (ServerDecorationWorldIndex.RESIDENCY_TIMEOUT_MS + 10_000L));

            UUID player = UUID.randomUUID();
            netManager.registerTestSubscription(player, dim, false);
            netManager.enqueuePendingJobForTesting(player, key);

            for (int t = 0; t < ServerDecorationWorldIndex.MAINTENANCE_INTERVAL_TICKS; t++) {
                netManager.tick(dim);
            }
            assertNull(index.getRegion(5, 5), "Unaccepted subscription must not pin region from eviction");
        } finally {
            manager.clearForTesting();
            netManager.clearForTesting();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static void saveTestRegionToDisk(Path tempDir, ServerDecorationRegion region) throws Exception {
        ServerDecorationWorldIndex writer = new ServerDecorationWorldIndex(null, tempDir);
        assertTrue(writer.saveRegionToFile(region), "Failed to seed region file on disk");
    }

    private static DecorationRecord makeRecord(ResourceKey<Level> dim, String typePath, BlockPos pos, long revision, byte[] payload) {
        Identifier type = Identifier.fromNamespaceAndPath("test", typePath);
        DecorationId id = new DecorationId(type, dim, pos);
        AABB bounds = new AABB(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1, pos.getY() + 1, pos.getZ() + 0.1);
        return new DecorationRecord(id, bounds, revision, payload);
    }

    @Test
    public void testAsyncRegionLoadDoesNotBlockNetworkTickAndStreamsAfterCompletion() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_async_stream");
        ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-region-io");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "async_stream_dim"));
            BlockPos pos = new BlockPos(7 * 512 + 10, 64, 7 * 512 + 20);
            DecorationRecord diskRec = makeRecord(dim, "painting", pos, 4L, new byte[]{7, 8, 9});
            ServerDecorationRegion seed = new ServerDecorationRegion(7, 7);
            seed.setRevision(4L);
            seed.addOrUpdate(diskRec);
            saveTestRegionToDisk(tempDir, seed);

            CountDownLatch loadStarted = new CountDownLatch(1);
            CountDownLatch allowFinish = new CountDownLatch(1);
            CountDownLatch loadFinished = new CountDownLatch(1);
            AtomicReference<Thread> ioThreadRef = new AtomicReference<>();

            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
                    ioThreadRef.set(Thread.currentThread());
                    loadStarted.countDown();
                    try {
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS), "Timed out waiting for allowFinish latch");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    try {
                        return super.loadRegionFromFileWithResult(rx, rz);
                    } finally {
                        loadFinished.countDown();
                    }
                }
            };
            manager.registerIndexForTesting(dim, index);

            long key = ServerDecorationWorldIndex.packRegionKey(7, 7);
            UUID playerId = UUID.randomUUID();
            netManager.registerTestSubscription(playerId, dim, true);
            netManager.enqueuePendingJobForTesting(playerId, key);

            // Tick 1 MUST return immediately without blocking on the paused disk read!
            netManager.tick(dim);
            assertTrue(loadStarted.await(5, TimeUnit.SECONDS), "Async disk read must start on background I/O thread");
            assertNotSame(Thread.currentThread(), ioThreadRef.get(), "Disk read must run off the server/calling thread");
            assertTrue(netManager.isRegionLoadingForTesting(playerId, key), "Region must be in loading state while disk I/O runs");
            assertFalse(netManager.isRegionSyncedForTesting(playerId, key), "Region must not be synced before disk read completes");
            assertNull(index.getRegion(7, 7), "Region must not be visible in loadedRegions before load completes");

            // Allow background I/O to finish and wait for task completion
            allowFinish.countDown();
            assertTrue(loadFinished.await(5, TimeUnit.SECONDS), "Background disk read must complete");
            // Wait briefly for CompletableFuture completion & completedLoads enqueue right after finally block
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (index.isRegionLoading(7, 7) && System.nanoTime() < deadline) {
                index.drainCompletedLoads();
                if (index.isRegionLoading(7, 7)) {
                    Thread.sleep(5);
                }
            }

            // Tick 2 materializes and streams the now-loaded region
            netManager.tick(dim);
            assertFalse(netManager.isRegionLoadingForTesting(playerId, key), "Region must leave loading state after completion");
            assertTrue(netManager.isRegionSyncedForTesting(playerId, key), "Region must be synced after async load finishes");
            ServerDecorationRegion loaded = index.getRegion(7, 7);
            assertNotNull(loaded, "Loaded region must be resident");
            assertEquals(diskRec, loaded.getRecord(diskRec.id()), "Loaded region must contain on-disk decoration");
        } finally {
            ioExec.shutdownNow();
            manager.clearForTesting();
            netManager.clearForTesting();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testInFlightRegionLoadsAreDeduplicatedAcrossPlayersAndSyncCallers() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_async_dedup");
        ExecutorService ioExec = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "test-dedup-io");
            t.setDaemon(true);
            return t;
        });
        ExecutorService callerExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-sync-caller");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "async_dedup_dim"));
            BlockPos pos = new BlockPos(8 * 512 + 5, 64, 8 * 512 + 5);
            DecorationRecord diskRec = makeRecord(dim, "painting", pos, 2L, new byte[]{4, 2});
            ServerDecorationRegion seed = new ServerDecorationRegion(8, 8);
            seed.setRevision(2L);
            seed.addOrUpdate(diskRec);
            saveTestRegionToDisk(tempDir, seed);

            AtomicInteger diskReadCalls = new AtomicInteger(0);
            CountDownLatch loadStarted = new CountDownLatch(1);
            CountDownLatch allowFinish = new CountDownLatch(1);

            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
                    diskReadCalls.incrementAndGet();
                    loadStarted.countDown();
                    try {
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS), "Timed out waiting for allowFinish");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return super.loadRegionFromFileWithResult(rx, rz);
                }
            };
            manager.registerIndexForTesting(dim, index);

            long key = ServerDecorationWorldIndex.packRegionKey(8, 8);
            UUID player1 = UUID.randomUUID();
            UUID player2 = UUID.randomUUID();
            netManager.registerTestSubscription(player1, dim, true);
            netManager.registerTestSubscription(player2, dim, true);
            netManager.enqueuePendingJobForTesting(player1, key);
            netManager.enqueuePendingJobForTesting(player2, key);

            netManager.tick(dim);
            assertTrue(loadStarted.await(5, TimeUnit.SECONDS));
            assertTrue(netManager.isRegionLoadingForTesting(player1, key));
            assertTrue(netManager.isRegionLoadingForTesting(player2, key));

            // Extra async request and a concurrent sync getOrCreateRegion must all share the single in-flight read
            assertEquals(ServerDecorationWorldIndex.RegionAccessStatus.LOADING, index.tryGetOrStartRegionLoad(8, 8).status());
            Future<ServerDecorationRegion> syncFuture = callerExec.submit(() -> index.getOrCreateRegion(8, 8));
            Thread.sleep(50);
            assertFalse(syncFuture.isDone(), "Sync caller must wait on the existing in-flight load");
            assertEquals(1, diskReadCalls.get(), "In-flight loads for the same region must be deduplicated to a single disk read");

            allowFinish.countDown();
            ServerDecorationRegion resolved = syncFuture.get(5, TimeUnit.SECONDS);
            assertNotNull(resolved);
            assertEquals(1, resolved.size());
            assertEquals(1, diskReadCalls.get(), "No duplicate disk read may occur after completion");

            netManager.tick(dim);
            assertTrue(netManager.isRegionSyncedForTesting(player1, key));
            assertTrue(netManager.isRegionSyncedForTesting(player2, key));
            assertEquals(1, diskReadCalls.get());
        } finally {
            callerExec.shutdownNow();
            ioExec.shutdownNow();
            manager.clearForTesting();
            netManager.clearForTesting();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testConcurrentMutationsDuringAsyncLoadMergeInOrderWithoutDataLoss() throws Exception {
        Path tempDir = Files.createTempDirectory("dd_test_async_merge");
        ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-merge-io");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "async_merge_dim"));
            int baseX = 9 * 512;
            int baseZ = 9 * 512;
            BlockPos keepPos = new BlockPos(baseX + 1, 64, baseZ + 1);
            BlockPos removePos = new BlockPos(baseX + 2, 64, baseZ + 2);
            BlockPos updatePos = new BlockPos(baseX + 3, 64, baseZ + 3);
            BlockPos addedPos = new BlockPos(baseX + 4, 64, baseZ + 4);
            BlockPos transientPos = new BlockPos(baseX + 5, 64, baseZ + 5);

            DecorationRecord diskKeep = makeRecord(dim, "painting", keepPos, 10L, new byte[]{1});
            DecorationRecord diskRemove = makeRecord(dim, "painting", removePos, 10L, new byte[]{2});
            DecorationRecord diskUpdateOld = makeRecord(dim, "painting", updatePos, 10L, new byte[]{3});

            ServerDecorationRegion seed = new ServerDecorationRegion(9, 9);
            seed.setRevision(10L);
            seed.addOrUpdate(diskKeep);
            seed.addOrUpdate(diskRemove);
            seed.addOrUpdate(diskUpdateOld);
            saveTestRegionToDisk(tempDir, seed);

            CountDownLatch loadStarted = new CountDownLatch(1);
            CountDownLatch allowFinish = new CountDownLatch(1);

            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
                    loadStarted.countDown();
                    try {
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return super.loadRegionFromFileWithResult(rx, rz);
                }
            };

            assertEquals(ServerDecorationWorldIndex.RegionAccessStatus.LOADING, index.tryGetOrStartRegionLoad(9, 9).status());
            assertTrue(loadStarted.await(5, TimeUnit.SECONDS));

            // Perform concurrent mutations while disk load is paused mid-flight (must not block!)
            DecorationRecord addedRec = makeRecord(dim, "painting", addedPos, 0L, new byte[]{4, 5});
            DecorationRecord transientRec = makeRecord(dim, "painting", transientPos, 0L, new byte[]{6});
            byte[] updatedPayload = new byte[]{9, 9, 9};

            assertNotNull(index.putRecord(addedRec.id(), addedRec.bounds(), addedRec.payload()));
            assertTrue(index.remove(removePos), "Removal during in-flight load must be staged");
            assertNotNull(index.putRecord(diskUpdateOld.id(), diskUpdateOld.bounds(), updatedPayload));
            assertNotNull(index.putRecord(transientRec.id(), transientRec.bounds(), transientRec.payload()));
            assertTrue(index.remove(transientPos), "Removal of staged addition must be recorded in chronological order");

            allowFinish.countDown();
            ServerDecorationRegion merged = index.getOrCreateRegion(9, 9);

            assertEquals(3, merged.size(), "Merged region must contain keep + updated + added only");
            assertEquals(3, index.getTotalIndexedDecorations(), "Indexed decoration counter must match merged size");
            assertTrue(merged.isDirty(), "Merged region with mutations must be dirty for persistence");
            assertTrue(merged.revision() > 10L, "Merged mutations must advance revision past on-disk revision");

            assertNotNull(merged.getRecord(diskKeep.id()), "Unchanged on-disk decoration must be preserved");
            assertNull(merged.getRecord(diskRemove.id()), "Broken decoration must not be resurrected by stale disk load");
            assertNotNull(merged.getRecord(addedRec.id()), "Newly placed decoration must not be lost");
            assertNull(merged.getRecord(transientRec.id()), "Placed-then-broken decoration must remain removed");
            assertArrayEquals(updatedPayload, merged.getRecord(diskUpdateOld.id()).payload(),
                "Updated decoration must retain newer payload over stale disk bytes");

            // Verify merged state persists cleanly to disk
            assertTrue(index.saveAll());
            ServerDecorationWorldIndex reloaded = new ServerDecorationWorldIndex(null, tempDir);
            ServerDecorationRegion fromDisk = reloaded.getOrCreateRegion(9, 9);
            assertEquals(3, fromDisk.size());
            assertNull(fromDisk.getRecord(diskRemove.id()));
            assertNotNull(fromDisk.getRecord(addedRec.id()));
            assertArrayEquals(updatedPayload, fromDisk.getRecord(diskUpdateOld.id()).payload());
        } finally {
            ioExec.shutdownNow();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testMissingRegionFileIsCachedWithoutRepeatedDiskReadsAcrossEviction() throws Exception {
        Path tempDir = Files.createTempDirectory("dd_test_missing_cache");
        ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-missing-io");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "missing_cache_dim"));
            AtomicInteger diskReadCalls = new AtomicInteger(0);

            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
                    diskReadCalls.incrementAndGet();
                    return super.loadRegionFromFileWithResult(rx, rz);
                }
            };

            // First access for cold missing region performs exactly one async disk check
            assertEquals(ServerDecorationWorldIndex.RegionAccessStatus.LOADING, index.tryGetOrStartRegionLoad(11, 11).status());
            ServerDecorationRegion region = index.getOrCreateRegion(11, 11);
            assertNotNull(region);
            assertTrue(region.isEmpty());
            assertEquals(1, diskReadCalls.get());
            assertTrue(index.isKnownMissingOnDisk(11, 11), "Confirmed missing region must be remembered");

            // Evict the clean empty region after residency timeout
            Field lastAccessField = ServerDecorationRegion.class.getDeclaredField("lastAccessTime");
            lastAccessField.setAccessible(true);
            lastAccessField.set(region, System.currentTimeMillis() - (ServerDecorationWorldIndex.RESIDENCY_TIMEOUT_MS + 5_000L));
            index.performMaintenance(Collections.emptySet());
            assertNull(index.getRegion(11, 11), "Clean empty region should be evicted");
            assertTrue(index.isKnownMissingOnDisk(11, 11), "Missing status should persist across eviction");

            // Re-requesting the evicted missing region must return READY immediately with ZERO disk reads
            ServerDecorationWorldIndex.RegionAccessResult second = index.tryGetOrStartRegionLoad(11, 11);
            assertEquals(ServerDecorationWorldIndex.RegionAccessStatus.READY, second.status());
            assertNotNull(second.region());
            assertEquals(1, diskReadCalls.get(), "Missing region must not be re-read from disk repeatedly");

            // Adding a decoration clears missing cache, saves to disk, and allows reloading after eviction
            BlockPos pos = new BlockPos(11 * 512 + 4, 64, 11 * 512 + 4);
            DecorationRecord rec = makeRecord(dim, "painting", pos, 0L, new byte[]{5, 6});
            assertNotNull(index.putRecord(rec.id(), rec.bounds(), rec.payload()));
            assertFalse(index.isKnownMissingOnDisk(11, 11), "Mutating region must clear known-missing status");

            lastAccessField.set(second.region(), System.currentTimeMillis() - (ServerDecorationWorldIndex.RESIDENCY_TIMEOUT_MS + 5_000L));
            index.performMaintenance(Collections.emptySet());
            assertNull(index.getRegion(11, 11));
            assertTrue(Files.exists(tempDir.resolve("r.11.11.dat")));

            ServerDecorationRegion reloaded = index.getOrCreateRegion(11, 11);
            assertEquals(2, diskReadCalls.get(), "Saved region must be read from disk after eviction");
            assertEquals(1, reloaded.size());
        } finally {
            ioExec.shutdownNow();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testCloseAwaitsInFlightLoadAndPersistsMergedMutations() throws Exception {
        Path tempDir = Files.createTempDirectory("dd_test_close_inflight");
        ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-close-io");
            t.setDaemon(true);
            return t;
        });
        ExecutorService closeExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-close-caller");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "close_inflight_dim"));
            BlockPos diskPos = new BlockPos(12 * 512 + 1, 64, 12 * 512 + 1);
            BlockPos newPos = new BlockPos(12 * 512 + 2, 64, 12 * 512 + 2);
            DecorationRecord diskRec = makeRecord(dim, "painting", diskPos, 3L, new byte[]{1, 1});
            DecorationRecord newRec = makeRecord(dim, "painting", newPos, 0L, new byte[]{2, 2});

            ServerDecorationRegion seed = new ServerDecorationRegion(12, 12);
            seed.setRevision(3L);
            seed.addOrUpdate(diskRec);
            saveTestRegionToDisk(tempDir, seed);

            CountDownLatch loadStarted = new CountDownLatch(1);
            CountDownLatch allowFinish = new CountDownLatch(1);

            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
                    loadStarted.countDown();
                    try {
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return super.loadRegionFromFileWithResult(rx, rz);
                }
            };

            assertEquals(ServerDecorationWorldIndex.RegionAccessStatus.LOADING, index.tryGetOrStartRegionLoad(12, 12).status());
            assertTrue(loadStarted.await(5, TimeUnit.SECONDS));

            // Stage a new decoration while region is loading, then trigger shutdown/unload
            assertNotNull(index.putRecord(newRec.id(), newRec.bounds(), newRec.payload()));

            Future<Boolean> closeFuture = closeExec.submit(index::close);
            Thread.sleep(50);
            assertFalse(closeFuture.isDone(), "close() must wait for in-flight region loads before flushing");

            allowFinish.countDown();
            assertTrue(closeFuture.get(5, TimeUnit.SECONDS), "close() must succeed after in-flight load completes and flushes");
            assertEquals(0, index.getInFlightLoadCount(), "No in-flight loads may remain after close()");
            assertNull(index.getRegion(12, 12), "loadedRegions must be cleared after clean close()");

            // Reload on a fresh index to verify BOTH disk and concurrent mutations survived shutdown
            ServerDecorationWorldIndex reopened = new ServerDecorationWorldIndex(null, tempDir);
            ServerDecorationRegion reloaded = reopened.getOrCreateRegion(12, 12);
            assertEquals(2, reloaded.size());
            assertNotNull(reloaded.getRecord(diskRec.id()), "Pre-existing disk record must survive shutdown");
            assertNotNull(reloaded.getRecord(newRec.id()), "Staged mutation during in-flight load must be flushed on shutdown");
        } finally {
            closeExec.shutdownNow();
            ioExec.shutdownNow();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testAsyncLoadReadErrorBlocksRegionAndFollowsNetworkRetryPolicy() throws Exception {
        ServerDecorationManager manager = ServerDecorationManager.getInstance();
        ServerNetworkManager netManager = ServerNetworkManager.getInstance();
        manager.clearForTesting();
        netManager.clearForTesting();

        Path tempDir = Files.createTempDirectory("dd_test_async_error");
        ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-error-io");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "async_error_dim"));
            Files.write(tempDir.resolve("r.13.13.dat"), new byte[]{1, 2, 3, 4});

            CountDownLatch errorCompleted = new CountDownLatch(1);
            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                protected InputStream openInputStream(Path path) throws IOException {
                    try {
                        throw new AccessDeniedException(path.toString(), null, "Simulated async access denied");
                    } finally {
                        errorCompleted.countDown();
                    }
                }
            };
            manager.registerIndexForTesting(dim, index);

            long key = ServerDecorationWorldIndex.packRegionKey(13, 13);
            UUID playerId = UUID.randomUUID();
            netManager.registerTestSubscription(playerId, dim, true);
            netManager.enqueuePendingJobForTesting(playerId, key);

            // Tick 1 schedules async read without throwing
            assertDoesNotThrow(() -> netManager.tick(dim));
            assertTrue(errorCompleted.await(5, TimeUnit.SECONDS));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (index.isRegionLoading(13, 13) && System.nanoTime() < deadline) {
                index.drainCompletedLoads();
                if (index.isRegionLoading(13, 13)) {
                    Thread.sleep(5);
                }
            }

            // Tick 2 observes failed load, records retry with backoff, and removes from loading set
            assertDoesNotThrow(() -> netManager.tick(dim));
            assertTrue(index.isRegionBlocked(13, 13), "Failed async read must block the region");
            assertFalse(netManager.isRegionLoadingForTesting(playerId, key));
            assertFalse(netManager.isRegionSyncedForTesting(playerId, key));
            assertEquals(1, netManager.getFailedAttemptsForTesting(playerId, key));
            assertTrue(netManager.isRegionPendingForTesting(playerId, key), "Failed job should be deferred back to pending queue");
        } finally {
            ioExec.shutdownNow();
            manager.clearForTesting();
            netManager.clearForTesting();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testPutRecordAsyncOnColdRegionDoesNotBlockAndMergesWithDiskState() throws Exception {
        Path tempDir = Files.createTempDirectory("dd_test_async_cold_put");
        ExecutorService ioExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-cold-put-io");
            t.setDaemon(true);
            return t;
        });
        try {
            ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("test", "async_cold_put_dim"));
            BlockPos diskPos = new BlockPos(14 * 512 + 3, 64, 14 * 512 + 3);
            BlockPos newPos = new BlockPos(14 * 512 + 6, 64, 14 * 512 + 6);
            DecorationRecord diskRec = makeRecord(dim, "painting", diskPos, 5L, new byte[]{1, 2});
            DecorationRecord newRec = makeRecord(dim, "painting", newPos, 0L, new byte[]{8, 9});

            ServerDecorationRegion seed = new ServerDecorationRegion(14, 14);
            seed.setRevision(5L);
            seed.addOrUpdate(diskRec);
            saveTestRegionToDisk(tempDir, seed);

            CountDownLatch loadStarted = new CountDownLatch(1);
            CountDownLatch allowFinish = new CountDownLatch(1);
            AtomicReference<Thread> ioThreadRef = new AtomicReference<>();

            ServerDecorationWorldIndex index = new ServerDecorationWorldIndex(null, tempDir, ioExec) {
                @Override
                public RegionLoadResult loadRegionFromFileWithResult(int rx, int rz) {
                    ioThreadRef.set(Thread.currentThread());
                    loadStarted.countDown();
                    try {
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    return super.loadRegionFromFileWithResult(rx, rz);
                }
            };

            // Cold region putRecordAsync must return immediately without blocking on disk read
            DecorationRecord staged = index.putRecordAsync(newRec.id(), newRec.bounds(), newRec.payload());
            assertNotNull(staged, "Cold putRecordAsync must return provisional record");
            assertTrue(loadStarted.await(5, TimeUnit.SECONDS), "Cold putRecordAsync must start async disk read");
            assertNotSame(Thread.currentThread(), ioThreadRef.get(), "Cold putRecordAsync must not read disk on calling thread");
            assertTrue(index.isRegionLoading(14, 14), "Cold region must be tracked as in-flight loading");
            assertNull(index.getRegion(14, 14), "Region must not be resident before disk read completes");

            // Allow disk read to complete and verify merged result
            allowFinish.countDown();
            ServerDecorationRegion merged = index.getOrCreateRegion(14, 14);
            assertEquals(2, merged.size(), "Merged region must contain both pre-existing disk record and staged cold put");
            assertEquals(2, index.getTotalIndexedDecorations(), "Indexed count must match merged region size");
            assertTrue(merged.isDirty(), "Merged region must be marked dirty");
            assertTrue(merged.revision() > 5L, "Merged region revision must advance past disk revision");
            assertNotNull(merged.getRecord(diskRec.id()), "Pre-existing disk record must be preserved");
            assertNotNull(merged.getRecord(newRec.id()), "Cold async put must not be lost");
        } finally {
            ioExec.shutdownNow();
            try (var paths = Files.walk(tempDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }
}

