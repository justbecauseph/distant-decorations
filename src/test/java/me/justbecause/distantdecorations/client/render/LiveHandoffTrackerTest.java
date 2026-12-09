package me.justbecause.distantdecorations.client.render;

import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live handoff range. No Minecraft client exists in these tests, so the range cannot come from the client options
 * (the Entity Distance option used to scale it, which block entity rendering ignores).
 */
public class LiveHandoffTrackerTest {

    private static final BlockPos POS = new BlockPos(0, 64, 0);

    private static BlockEntity banner;

    @BeforeAll
    public static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        banner = new BannerBlockEntity(POS, Blocks.BANNER.white().defaultBlockState());
    }

    /** A renderer test double with the given view distance; every other default method is vanilla's. */
    @SuppressWarnings("unchecked")
    private static BlockEntityRenderer<BlockEntity, ?> rendererWithViewDistance(int viewDistance) {
        return (BlockEntityRenderer<BlockEntity, ?>) Proxy.newProxyInstance(
            BlockEntityRenderer.class.getClassLoader(),
            new Class<?>[] {BlockEntityRenderer.class},
            (proxy, method, args) -> method.getName().equals("getViewDistance")
                ? Integer.valueOf(viewDistance)
                : InvocationHandler.invokeDefault(proxy, method, args)
        );
    }

    private static Vec3 cameraAt(double blocksAway) {
        return Vec3.atCenterOf(POS).add(blocksAway, 0.0, 0.0);
    }

    @Test
    public void defaultRendererIsLiveWithinSixtyFourBlocks() {
        BlockEntityRenderer<BlockEntity, ?> renderer = rendererWithViewDistance(64);

        assertTrue(LiveHandoffTracker.isLiveRendered(banner, renderer, cameraAt(60.0)));
        assertFalse(LiveHandoffTracker.isLiveRendered(banner, renderer, cameraAt(70.0)));
    }

    @Test
    public void extendedRangeRendererStaysLiveBeyondSixtyFourBlocks() {
        BlockEntityRenderer<BlockEntity, ?> renderer = rendererWithViewDistance(256);

        assertTrue(LiveHandoffTracker.isLiveRendered(banner, renderer, cameraAt(200.0)));
        assertFalse(LiveHandoffTracker.isLiveRendered(banner, renderer, cameraAt(300.0)));
    }

    @Test
    public void blockEntityWithoutRendererUsesVanillaDefaultRange() {
        assertTrue(LiveHandoffTracker.isLiveRendered(banner, null, cameraAt(60.0)));
        assertFalse(LiveHandoffTracker.isLiveRendered(banner, null, cameraAt(70.0)));
    }
}
