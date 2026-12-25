package me.justbecause.distantdecorations.client.render;

import com.mojang.blaze3d.vertex.PoseStack;
import me.justbecause.distantdecorations.api.client.ClientDecorationRegistry;
import me.justbecause.distantdecorations.api.client.DecorationClientRenderer;
import me.justbecause.distantdecorations.client.spatial.ClientDecoration;
import me.justbecause.distantdecorations.client.spatial.ClientDecorationRegion;
import me.justbecause.distantdecorations.client.spatial.ClientDecorationWorld;
import me.justbecause.distantdecorations.client.spatial.DecorationRenderCell;
import me.justbecause.distantdecorations.client.spatial.ProjectionMetrics;
import me.justbecause.distantdecorations.telemetry.TelemetryMetrics;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelSubmitContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class DecorationRenderManager {
    private static final DecorationRenderManager INSTANCE = new DecorationRenderManager();

    private final Map<ResourceKey<Level>, ClientDecorationWorld> clientWorlds = new ConcurrentHashMap<>();
    private final LiveHandoffTracker handoffTracker = new LiveHandoffTracker();
    private final RenderBudget budget = new RenderBudget();
    private final CandidateCollector candidateCollector = new CandidateCollector(2048);
    private final Set<DecorationClientRenderer<?>> activeRenderers = new HashSet<>();

    static final class CandidateCollector {
        private ClientDecoration[] decos;
        private double[] pixelSizes;
        private double[] distSqs;
        private int count;
        private boolean useHeap;
        private final PriorityQueue<RenderBudget.RenderCandidate> topKHeap;

        CandidateCollector(int initialCapacity) {
            this.decos = new ClientDecoration[initialCapacity];
            this.pixelSizes = new double[initialCapacity];
            this.distSqs = new double[initialCapacity];
            this.topKHeap = new PriorityQueue<>(initialCapacity, RenderBudget.MIN_HEAP_COMPARATOR);
        }

        void reset(int maxSubmissions) {
            clearReferences();
        }

        private void ensureCapacity(int minCapacity, int maxSubmissions) {
            if (minCapacity <= decos.length) {
                return;
            }
            int grown = decos.length + (decos.length >> 1);
            if (grown < minCapacity) {
                grown = minCapacity;
            }
            int newCapacity = Math.min(maxSubmissions, grown);
            decos = Arrays.copyOf(decos, newCapacity);
            pixelSizes = Arrays.copyOf(pixelSizes, newCapacity);
            distSqs = Arrays.copyOf(distSqs, newCapacity);
        }

        boolean offer(ClientDecoration deco, double projectedPixelSize, double distSq, int maxSubmissions, RenderBudget budget) {
            if (!useHeap) {
                if (count < maxSubmissions) {
                    ensureCapacity(count + 1, maxSubmissions);
                    decos[count] = deco;
                    pixelSizes[count] = projectedPixelSize;
                    distSqs[count] = distSq;
                    count++;
                    return false;
                }
                useHeap = true;
                for (int i = 0; i < count; i++) {
                    double score = budget.calculatePriority(pixelSizes[i], distSqs[i]);
                    topKHeap.add(new RenderBudget.RenderCandidate(decos[i], pixelSizes[i], distSqs[i], score));
                }
                Arrays.fill(decos, 0, count, null);
                count = 0;
            }

            double priority = budget.calculatePriority(projectedPixelSize, distSq);
            RenderBudget.RenderCandidate lowest = topKHeap.peek();
            if (lowest != null && priority > lowest.priorityScore()) {
                topKHeap.poll();
                topKHeap.add(new RenderBudget.RenderCandidate(deco, projectedPixelSize, distSq, priority));
            }
            return true;
        }

        boolean isEmpty() {
            return useHeap ? topKHeap.isEmpty() : count == 0;
        }

        boolean usedHeap() {
            return useHeap;
        }

        int size() {
            return useHeap ? topKHeap.size() : count;
        }

        ClientDecoration[] decos() {
            return decos;
        }

        double[] pixelSizes() {
            return pixelSizes;
        }

        PriorityQueue<RenderBudget.RenderCandidate> heap() {
            return topKHeap;
        }

        void clearReferences() {
            if (count > 0) {
                Arrays.fill(decos, 0, count, null);
                count = 0;
            }
            if (useHeap) {
                topKHeap.clear();
                useHeap = false;
            }
        }
    }

    private DecorationRenderManager() {}

    public static DecorationRenderManager getInstance() {
        return INSTANCE;
    }

    public ClientDecorationWorld getOrCreateWorld(ResourceKey<Level> dimension) {
        return clientWorlds.computeIfAbsent(dimension, ClientDecorationWorld::new);
    }

    public ClientDecorationWorld getWorld(ResourceKey<Level> dimension) {
        return clientWorlds.get(dimension);
    }

    public LiveHandoffTracker getHandoffTracker() {
        return handoffTracker;
    }

    public RenderBudget getBudget() {
        return budget;
    }

    public void clearAll() {
        clientWorlds.clear();
        handoffTracker.clear();
    }

    public void renderFrame(LevelSubmitContext context) {
        if (!me.justbecause.distantdecorations.config.DistantDecorationsConfig.isMasterEnabled()
                || !me.justbecause.distantdecorations.config.DistantDecorationsConfig.isClientRenderingEnabled()) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null || mc.gameRenderer == null) {
            return;
        }

        TelemetryMetrics.beginClientFrame();

        ClientDecorationWorld world = clientWorlds.get(level.dimension());
        if (world == null || world.getTotalDecorationsCount() == 0) {
            return;
        }

        Camera camera = mc.gameRenderer.mainCamera();
        if (camera == null) {
            return;
        }

        Vec3 cameraPos = camera.position();
        int viewportWidth = mc.getWindow().getWidth();
        int viewportHeight = mc.getWindow().getHeight();
        double fov = camera.getFov() > 0 ? camera.getFov() : (double) mc.options.fov().get();

        ProjectionMetrics metrics = ProjectionMetrics.of(cameraPos, viewportWidth, viewportHeight, fov);
        Frustum frustum = camera.getCullFrustum();
        SubmitNodeCollector submitNodeCollector = context.submitNodeCollector();
        PoseStack poseStack = context.poseStack();

        double maxDistSq = budget.getMaxRenderDistance() * budget.getMaxRenderDistance();
        double minPixelSize = budget.getMinProjectedPixelSize();
        int maxSubmissions = budget.getMaxSubmissionsPerFrame();

        candidateCollector.reset(maxSubmissions);
        activeRenderers.clear();

        try {
            // 1. Region & Cell Frustum Culling
            for (ClientDecorationRegion region : world.getRegionSnapshot()) {
                if (region.isEmpty()) {
                    continue;
                }

                AABB regionBounds = region.bounds();
                if (regionBounds == null) {
                    continue;
                }

                if (frustum != null && !frustum.isVisible(regionBounds)) {
                    continue;
                }

                for (DecorationRenderCell cell : region.getNonEmptyCells()) {
                    TelemetryMetrics.clientCellsChecked++;

                    if (frustum != null && !frustum.isVisible(cell.getBounds())) {
                        TelemetryMetrics.clientCellsFrustumRejected++;
                        continue;
                    }

                    // 2. Object Frustum Culling & Projected-Size Filtering
                    for (ClientDecoration deco : cell.getDecorationSnapshot()) {
                        if (!deco.isValid()) {
                            continue;
                        }
                        TelemetryMetrics.clientObjectsChecked++;

                        double distSq = metrics.getDistanceSq(deco.centerX(), deco.centerY(), deco.centerZ());
                        if (distSq > maxDistSq) {
                            TelemetryMetrics.clientDistanceRejected++;
                            continue;
                        }

                        if (frustum != null && !frustum.isVisible(deco.bounds())) {
                            TelemetryMetrics.clientObjectsFrustumRejected++;
                            continue;
                        }

                        DecorationClientRenderer<?> decoRenderer = deco.renderer();
                        double effectiveMinPixelSize = (decoRenderer != null) ? decoRenderer.cullBelowProjectedPixelSize() : minPixelSize;

                        double projectedPixelSize = metrics.calculateProjectedPixelSize(distSq, deco.diameter());
                        if (projectedPixelSize < effectiveMinPixelSize) {
                            TelemetryMetrics.clientSubpixelRejected++;
                            continue;
                        }

                        // 3. Live-BE Suppression Check
                        if (handoffTracker.isSuppressed(deco.id(), level, cameraPos)) {
                            TelemetryMetrics.clientLiveSuppressions++;
                            continue;
                        }

                        // 4. Bounded Top-K Selection (defers priority scoring until over budget; no per-frame sort)
                        if (candidateCollector.offer(deco, projectedPixelSize, distSq, maxSubmissions, budget)) {
                            TelemetryMetrics.clientBudgetRejected++;
                        }
                    }
                }
            }

            if (candidateCollector.isEmpty()) {
                return;
            }

            // 5. Notify renderers: beginFrame
            for (DecorationClientRenderer<?> renderer : ClientDecorationRegistry.getRendererSnapshot()) {
                renderer.beginFrame(camera, frustum, metrics);
            }

            // 6. Submit Render Calls (Zero payload deserialization!)
            if (!candidateCollector.usedHeap()) {
                ClientDecoration[] decos = candidateCollector.decos();
                double[] pixelSizes = candidateCollector.pixelSizes();
                int count = candidateCollector.size();
                for (int i = 0; i < count; i++) {
                    ClientDecoration deco = decos[i];
                    DecorationClientRenderer<Object> renderer = deco.renderer();
                    Object payload = deco.decodedPayload();
                    if (renderer != null && payload != null) {
                        activeRenderers.add(renderer);
                        renderer.render(deco.record(), payload, camera, poseStack, submitNodeCollector, metrics, pixelSizes[i]);
                        TelemetryMetrics.clientRenderedDecorations++;
                        TelemetryMetrics.CLIENT_TOTAL_RENDERED.incrementAndGet();
                    }
                }
            } else {
                for (RenderBudget.RenderCandidate candidate : candidateCollector.heap()) {
                    ClientDecoration deco = candidate.decoration();
                    DecorationClientRenderer<Object> renderer = deco.renderer();
                    Object payload = deco.decodedPayload();
                    if (renderer != null && payload != null) {
                        activeRenderers.add(renderer);
                        renderer.render(deco.record(), payload, camera, poseStack, submitNodeCollector, metrics, candidate.projectedPixelSize());
                        TelemetryMetrics.clientRenderedDecorations++;
                        TelemetryMetrics.CLIENT_TOTAL_RENDERED.incrementAndGet();
                    }
                }
            }

            // 7. Flush renderers
            for (DecorationClientRenderer<?> renderer : activeRenderers) {
                renderer.flush(camera, poseStack, submitNodeCollector);
            }
        } finally {
            candidateCollector.clearReferences();
            activeRenderers.clear();
        }
    }
}

