package me.justbecause.distantdecorations.client.render;

import me.justbecause.distantdecorations.api.DecorationId;
import me.justbecause.distantdecorations.api.DecorationRecord;
import me.justbecause.distantdecorations.client.spatial.ClientDecoration;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

public class CandidateCollectorTest {

    private static ClientDecoration makeDeco(int x) {
        ResourceKey<Level> dim = ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("minecraft", "overworld"));
        Identifier type = Identifier.fromNamespaceAndPath("test", "banner");
        DecorationId id = new DecorationId(type, dim, new BlockPos(x, 64, 0));
        return new ClientDecoration(new DecorationRecord(id, new AABB(x, 64, 0, x + 1, 66, 1), 1L, new byte[]{}));
    }

    @Test
    public void testUnderBudgetKeepsAllWithoutHeapOrSort() {
        DecorationRenderManager.CandidateCollector collector = new DecorationRenderManager.CandidateCollector(4);
        RenderBudget budget = new RenderBudget();
        collector.reset(4);

        ClientDecoration d1 = makeDeco(1);
        ClientDecoration d2 = makeDeco(2);
        ClientDecoration d3 = makeDeco(3);

        assertFalse(collector.offer(d1, 2.0, 400.0, 4, budget));
        assertFalse(collector.offer(d2, 10.0, 100.0, 4, budget));
        assertFalse(collector.offer(d3, 5.0, 225.0, 4, budget));

        assertFalse(collector.usedHeap());
        assertEquals(3, collector.size());
        assertSame(d1, collector.decos()[0]);
        assertSame(d2, collector.decos()[1]);
        assertSame(d3, collector.decos()[2]);
        assertEquals(2.0, collector.pixelSizes()[0]);
        assertEquals(10.0, collector.pixelSizes()[1]);
        assertEquals(5.0, collector.pixelSizes()[2]);

        collector.clearReferences();
        assertTrue(collector.isEmpty());
        assertNull(collector.decos()[0]);
        assertNull(collector.decos()[1]);
        assertNull(collector.decos()[2]);
    }

    @Test
    public void testOverBudgetSelectsExactTopK() {
        DecorationRenderManager.CandidateCollector collector = new DecorationRenderManager.CandidateCollector(2);
        RenderBudget budget = new RenderBudget();
        collector.reset(3);

        ClientDecoration dLow1 = makeDeco(1);
        ClientDecoration dHigh1 = makeDeco(2);
        ClientDecoration dMid = makeDeco(3);
        ClientDecoration dLow2 = makeDeco(4);
        ClientDecoration dHigh2 = makeDeco(5);
        ClientDecoration dHigh3 = makeDeco(6);

        assertFalse(collector.offer(dLow1, 1.0, 10000.0, 3, budget));
        assertFalse(collector.offer(dHigh1, 50.0, 100.0, 3, budget));
        assertFalse(collector.offer(dMid, 10.0, 400.0, 3, budget));
        assertFalse(collector.usedHeap());

        assertTrue(collector.offer(dLow2, 0.5, 20000.0, 3, budget));
        assertTrue(collector.usedHeap());
        assertTrue(collector.offer(dHigh2, 30.0, 200.0, 3, budget));
        assertTrue(collector.offer(dHigh3, 20.0, 300.0, 3, budget));

        assertEquals(3, collector.size());
        Set<ClientDecoration> selected = new HashSet<>();
        for (RenderBudget.RenderCandidate c : collector.heap()) {
            selected.add(c.decoration());
        }
        assertEquals(Set.of(dHigh1, dHigh2, dHigh3), selected);

        collector.clearReferences();
        assertTrue(collector.isEmpty());
        assertFalse(collector.usedHeap());
    }

    @Test
    public void testBudgetOfOneRetainsHighestPriority() {
        DecorationRenderManager.CandidateCollector collector = new DecorationRenderManager.CandidateCollector(1);
        RenderBudget budget = new RenderBudget();
        collector.reset(1);

        ClientDecoration weaker = makeDeco(10);
        ClientDecoration stronger = makeDeco(20);

        assertFalse(collector.offer(weaker, 4.0, 100.0, 1, budget));
        assertTrue(collector.offer(stronger, 12.0, 100.0, 1, budget));

        assertTrue(collector.usedHeap());
        assertEquals(1, collector.size());
        assertSame(stronger, collector.heap().peek().decoration());
    }

    @Test
    public void testLargeBudgetGrowsLazilyAndMultiFrameReuseClearsRefs() {
        DecorationRenderManager.CandidateCollector collector = new DecorationRenderManager.CandidateCollector(2);
        RenderBudget budget = new RenderBudget();

        // Huge maxSubmissions must not eagerly allocate maxSubmissions slots
        collector.reset(Integer.MAX_VALUE);
        ClientDecoration d1 = makeDeco(1);
        ClientDecoration d2 = makeDeco(2);
        ClientDecoration d3 = makeDeco(3);
        assertFalse(collector.offer(d1, 5.0, 100.0, Integer.MAX_VALUE, budget));
        assertFalse(collector.offer(d2, 6.0, 100.0, Integer.MAX_VALUE, budget));
        assertFalse(collector.offer(d3, 7.0, 100.0, Integer.MAX_VALUE, budget));
        assertFalse(collector.usedHeap());
        assertEquals(3, collector.size());

        // Next frame spills to heap, clearing buffered array slots on transition
        collector.reset(2);
        assertFalse(collector.offer(d1, 1.0, 100.0, 2, budget));
        assertFalse(collector.offer(d2, 2.0, 100.0, 2, budget));
        assertTrue(collector.offer(d3, 3.0, 100.0, 2, budget));
        assertTrue(collector.usedHeap());
        assertNull(collector.decos()[0]);
        assertNull(collector.decos()[1]);

        // Subsequent under-budget frame resets cleanly out of heap mode
        collector.reset(2);
        assertFalse(collector.usedHeap());
        assertTrue(collector.isEmpty());
        assertFalse(collector.offer(d1, 5.0, 100.0, 2, budget));
        assertFalse(collector.usedHeap());
        assertEquals(1, collector.size());
    }
}
