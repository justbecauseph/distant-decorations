package me.justbecause.distantdecorations.gametest;

import me.justbecause.distantdecorations.DistantDecorations;
import me.justbecause.distantdecorations.api.DecorationId;
import me.justbecause.distantdecorations.api.DecorationProvider;
import me.justbecause.distantdecorations.api.DecorationRecord;
import me.justbecause.distantdecorations.api.DecorationRegistry;
import me.justbecause.distantdecorations.api.DecorationType;
import me.justbecause.distantdecorations.server.ServerDecorationManager;
import me.justbecause.distantdecorations.server.storage.ServerDecorationRegion;
import me.justbecause.distantdecorations.server.storage.ServerDecorationWorldIndex;
import me.justbecause.distantdecorations.telemetry.TelemetryMetrics;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.popcraft.chunky.platform.FabricWorld;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Runs only when the optional Chunky GameTest runtime and entrypoint are enabled. */
public class ChunkyIntegrationGameTest {
    private static final Identifier TYPE_ID = DistantDecorations.id("chunky_callback_test");
    private static final DecorationType<String> TYPE = new DecorationType<>(
        TYPE_ID,
        (data, buf) -> buf.writeUtf(data),
        buf -> buf.readUtf()
    );
    private static final AtomicBoolean EXISTING_CHUNK_VERIFIED = new AtomicBoolean();
    // The GameTest server ticks unthrottled, so a tick budget cannot bound Chunky's real-time chunk work.
    private static final int UNBOUNDED_TICKS = 100_000_000;
    private static final long ASYNC_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(120);

    /**
     * Reschedules itself every tick. GameTestHelper.onEachTick registers one callback per tick up to
     * maxTicks, which is too slow for UNBOUNDED_TICKS.
     */
    private static void failAfterWallClockTimeout(GameTestHelper helper, long startNanos, String message) {
        helper.runAfterDelay(1, () -> {
            if (System.nanoTime() - startNanos > ASYNC_TIMEOUT_NANOS) {
                helper.fail(message);
            }
            failAfterWallClockTimeout(helper, startNanos, message);
        });
    }

    @GameTest(maxTicks = UNBOUNDED_TICKS)
    public void testChunkyAsyncCallbackReindexesExistingBlockEntity(GameTestHelper helper) {
        EXISTING_CHUNK_VERIFIED.set(false);
        BlockPos relativePos = new BlockPos(3, 2, 3);
        helper.setBlock(relativePos, Blocks.HOPPER);

        ServerLevel level = helper.getLevel();
        BlockPos absolutePos = helper.absolutePos(relativePos);
        BlockEntity blockEntity = level.getBlockEntity(absolutePos);
        helper.assertTrue(blockEntity != null, "Hopper block entity was not created");

        DecorationRegistry.registerProvider(new DecorationProvider<String>() {
            @Override
            public DecorationType<String> type() {
                return TYPE;
            }

            @Override
            public boolean matches(BlockEntity candidate) {
                return candidate.getBlockPos().equals(absolutePos) && candidate.getBlockState().is(Blocks.HOPPER);
            }

            @Override
            public String capture(ServerLevel serverLevel, BlockPos pos, BlockEntity candidate) {
                return "chunky-callback";
            }

            @Override
            public AABB calculateBounds(ServerLevel serverLevel, BlockPos pos, String data) {
                return new AABB(pos);
            }
        });

        ServerDecorationWorldIndex index = ServerDecorationManager.getInstance().getIndex(level);
        helper.assertTrue(index != null, "Distant Decorations world index was not initialized");

        // Remove a known record so only a later reconciliation can restore it.
        DecorationRecord initial = index.publish(absolutePos, blockEntity);
        helper.assertTrue(initial != null, "Fixture decoration was not published");
        helper.assertTrue(index.remove(absolutePos), "Fixture decoration was not removed");
        int regionX = ServerDecorationWorldIndex.chunkToRegionCoord(absolutePos.getX() >> 4);
        int regionZ = ServerDecorationWorldIndex.chunkToRegionCoord(absolutePos.getZ() >> 4);
        ServerDecorationRegion region = index.getRegion(regionX, regionZ);
        DecorationId id = new DecorationId(TYPE_ID, level.dimension(), absolutePos);
        helper.assertTrue(region != null && region.getRecord(id) == null, "Fixture decoration remained indexed");

        long chunkyScansBefore = TelemetryMetrics.SERVER_CHUNKY_SCANS.get();
        long reconcilesBefore = TelemetryMetrics.SERVER_CHUNK_RECON_SCANS.get();
        ChunkPos chunkPos = new ChunkPos(absolutePos.getX() >> 4, absolutePos.getZ() >> 4);
        CompletableFuture<Void> load = new FabricWorld(level).getChunkAtAsync(chunkPos.x(), chunkPos.z());
        failAfterWallClockTimeout(helper, System.nanoTime(),
            "Chunky did not reindex the existing chunk within the wall-clock timeout");

        helper.succeedWhen(() -> {
            helper.assertTrue(load.isDone(), "Chunky async chunk request is still pending");
            helper.assertTrue(!load.isCompletedExceptionally(), "Chunky async chunk request failed");
            helper.assertTrue(TelemetryMetrics.SERVER_CHUNKY_SCANS.get() > chunkyScansBefore,
                "Distant Decorations did not receive Chunky's chunk completion callback");
            helper.assertTrue(TelemetryMetrics.SERVER_CHUNK_RECON_SCANS.get() > reconcilesBefore,
                "Chunky completion did not reconcile the world index");
            DecorationRecord restored = region.getRecord(id);
            helper.assertTrue(restored != null, "Chunky completion did not restore the hopper decoration");
            helper.assertTrue("chunky-callback".equals(TYPE.fromBytes(restored.payload())),
                "Restored decoration payload is wrong");
            DecorationRegistry.unregisterProvider(TYPE_ID);
            EXISTING_CHUNK_VERIFIED.set(true);
        });
    }

    @GameTest(maxTicks = UNBOUNDED_TICKS)
    public void testChunkyAsyncCallbackGeneratesFreshChunk(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos testOrigin = helper.absolutePos(new BlockPos(0, 0, 0));
        ChunkPos testChunk = new ChunkPos(testOrigin.getX() >> 4, testOrigin.getZ() >> 4);
        int freshX = testChunk.x() + 64;
        int freshZ = testChunk.z() + 64;
        ServerDecorationWorldIndex index = ServerDecorationManager.getInstance().getIndex(level);
        helper.assertTrue(index != null, "Distant Decorations world index was not initialized");
        int regionX = ServerDecorationWorldIndex.chunkToRegionCoord(freshX);
        int regionZ = ServerDecorationWorldIndex.chunkToRegionCoord(freshZ);
        helper.assertTrue(index.getRegion(regionX, regionZ) == null,
            "Fresh chunk's decoration region was already resident");
        FabricWorld chunkyWorld = new FabricWorld(level);
        CompletableFuture<Boolean> generatedBefore = chunkyWorld.isChunkGenerated(freshX, freshZ);
        AtomicReference<CompletableFuture<Void>> load = new AtomicReference<>();
        AtomicLong chunkyScansBefore = new AtomicLong();
        AtomicLong reconcilesBefore = new AtomicLong();
        failAfterWallClockTimeout(helper, System.nanoTime(),
            "Chunky did not generate the fresh chunk within the wall-clock timeout");

        helper.succeedWhen(() -> {
            helper.assertTrue(EXISTING_CHUNK_VERIFIED.get(), "Existing chunk callback test is still pending");
            helper.assertTrue(generatedBefore.isDone(), "Fresh chunk status lookup is still pending");
            helper.assertTrue(!generatedBefore.isCompletedExceptionally(), "Fresh chunk status lookup failed");
            helper.assertTrue(!generatedBefore.join(), "The chosen chunk was generated before this test");

            CompletableFuture<Void> request = load.get();
            if (request == null) {
                chunkyScansBefore.set(TelemetryMetrics.SERVER_CHUNKY_SCANS.get());
                reconcilesBefore.set(TelemetryMetrics.SERVER_CHUNK_RECON_SCANS.get());
                request = chunkyWorld.getChunkAtAsync(freshX, freshZ);
                load.set(request);
            }
            helper.assertTrue(request.isDone(), "Chunky fresh chunk request is still pending");
            helper.assertTrue(!request.isCompletedExceptionally(), "Chunky fresh chunk request failed");
            helper.assertTrue(TelemetryMetrics.SERVER_CHUNKY_SCANS.get() > chunkyScansBefore.get(),
                "Distant Decorations did not receive the fresh chunk completion callback");
            helper.assertTrue(TelemetryMetrics.SERVER_CHUNK_RECON_SCANS.get() > reconcilesBefore.get(),
                "Fresh chunk completion did not reconcile the world index");
            // Chunky releases its ticket on completion, so the chunk can unload before this tick.
            helper.assertTrue(index.getRegion(regionX, regionZ) != null,
                "Fresh chunk completion did not initialize its decoration region");
        });
    }
}
