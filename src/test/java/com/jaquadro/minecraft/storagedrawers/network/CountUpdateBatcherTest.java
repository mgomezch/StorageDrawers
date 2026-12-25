package com.jaquadro.minecraft.storagedrawers.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.world.ChunkCoordIntPair;

import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

class CountUpdateBatcherTest {

    @Test
    void coalescesRepeatedUpdatesToSameSlotWithinTick() {
        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = new Long2ObjectOpenHashMap<>();

        CountUpdateBatcher.enqueueInto(chunks, 10, 64, 20, 1, 101);
        CountUpdateBatcher.enqueueInto(chunks, 10, 64, 20, 1, 110);
        CountUpdateBatcher.enqueueInto(chunks, 10, 64, 20, 1, 125);

        List<CountUpdateBatchMessage> batches = flushAll(chunks, CountUpdateBatchMessage.MAX_ENTRIES_PER_PACKET);
        assertEquals(1, batches.size());
        CountUpdateBatchMessage msg = batches.get(0);
        assertEquals(1, msg.getSize());
        assertEquals(10, msg.getX(0));
        assertEquals(64, msg.getY(0));
        assertEquals(20, msg.getZ(0));
        assertEquals(1, msg.getSlot(0));
        assertEquals(125, msg.getCount(0));
    }

    @Test
    void clearRemovesOnlyTargetedSlot() {
        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = new Long2ObjectOpenHashMap<>();

        CountUpdateBatcher.enqueueInto(chunks, -1, 64, -17, 0, 20);
        CountUpdateBatcher.enqueueInto(chunks, -1, 64, -17, 1, 40);
        CountUpdateBatcher.clearFrom(chunks, -1, 64, -17, 0);

        List<CountUpdateBatchMessage> batches = flushAll(chunks, CountUpdateBatchMessage.MAX_ENTRIES_PER_PACKET);
        assertEquals(1, batches.size());
        CountUpdateBatchMessage msg = batches.get(0);
        assertEquals(1, msg.getSize());
        assertEquals(-1, msg.getX(0));
        assertEquals(64, msg.getY(0));
        assertEquals(-17, msg.getZ(0));
        assertEquals(1, msg.getSlot(0));
        assertEquals(40, msg.getCount(0));
    }

    @Test
    void clearTileRemovesAllSlotsForDrawerWithoutAffectingNeighbors() {
        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = new Long2ObjectOpenHashMap<>();

        CountUpdateBatcher.enqueueInto(chunks, 3, 64, 4, 0, 10);
        CountUpdateBatcher.enqueueInto(chunks, 3, 64, 4, 1, 20);
        CountUpdateBatcher.enqueueInto(chunks, 3, 64, 4, 2, 30);
        CountUpdateBatcher.enqueueInto(chunks, 3, 64, 4, 3, 40);
        CountUpdateBatcher.enqueueInto(chunks, 4, 64, 4, 0, 99);

        CountUpdateBatcher.clearTileFrom(chunks, 3, 64, 4, 4);

        List<CountUpdateBatchMessage> batches = flushAll(chunks, CountUpdateBatchMessage.MAX_ENTRIES_PER_PACKET);
        assertEquals(1, batches.size());
        CountUpdateBatchMessage msg = batches.get(0);
        assertEquals(1, msg.getSize());
        assertEquals(4, msg.getX(0));
        assertEquals(64, msg.getY(0));
        assertEquals(4, msg.getZ(0));
        assertEquals(0, msg.getSlot(0));
        assertEquals(99, msg.getCount(0));
    }

    @Test
    void splitsLargeChunkUpdatesIntoBoundedBatches() {
        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = new Long2ObjectOpenHashMap<>();
        int totalEntries = 2500;
        Map<String, Integer> expected = new HashMap<>();

        for (int i = 0; i < totalEntries; i++) {
            int localX = i & 0xF;
            int localZ = (i >>> 4) & 0xF;
            int y = 10 + (i >>> 8);
            int slot = i & 3;
            int x = -16 + localX;
            int z = 32 + localZ;
            int count = i + 1;
            CountUpdateBatcher.enqueueInto(chunks, x, y, z, slot, count);
            expected.put(x + "," + y + "," + z + ":" + slot, count);
        }

        List<CountUpdateBatchMessage> batches = flushAll(chunks, CountUpdateBatchMessage.MAX_ENTRIES_PER_PACKET);
        assertEquals(3, batches.size());
        assertEquals(1024, batches.get(0).getSize());
        assertEquals(1024, batches.get(1).getSize());
        assertEquals(452, batches.get(2).getSize());

        Map<String, Integer> actual = new HashMap<>();
        for (CountUpdateBatchMessage batch : batches) {
            ByteBuf buf = Unpooled.buffer();
            try {
                batch.toBytes(buf);
                assertTrue(buf.readableBytes() < 32767);
                CountUpdateBatchMessage decoded = new CountUpdateBatchMessage();
                decoded.fromBytes(buf);
                for (int i = 0; i < decoded.getSize(); i++) {
                    String key = decoded.getX(
                            i) + "," + decoded.getY(i) + "," + decoded.getZ(i) + ":" + decoded.getSlot(i);
                    actual.put(key, decoded.getCount(i));
                }
            } finally {
                buf.release();
            }
        }

        assertEquals(expected, actual);
    }

    @Test
    void separatesDifferentChunksCorrectly() {
        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = new Long2ObjectOpenHashMap<>();

        CountUpdateBatcher.enqueueInto(chunks, 0, 64, 0, 0, 2);
        CountUpdateBatcher.enqueueInto(chunks, -1, 64, -1, 0, 3);
        CountUpdateBatcher.enqueueInto(chunks, 16, 64, 0, 0, 4);

        assertEquals(3, chunks.size());
        assertTrue(chunks.containsKey(ChunkCoordIntPair.chunkXZ2Int(0, 0)));
        assertTrue(chunks.containsKey(ChunkCoordIntPair.chunkXZ2Int(-1, -1)));
        assertTrue(chunks.containsKey(ChunkCoordIntPair.chunkXZ2Int(1, 0)));
    }

    @Test
    void nullWorldsAreIgnoredSafely() {
        CountUpdateBatcher.clearAll();
        CountUpdateBatcher.enqueue(null, 0, 64, 0, 0, 10);
        CountUpdateBatcher.clear(null, 0, 64, 0, 0);
        CountUpdateBatcher.clearTile(null, 0, 64, 0, 4);
        CountUpdateBatcher.clearWorld(null);
        assertEquals(0, CountUpdateBatcher.pendingWorldCount());
    }

    private static List<CountUpdateBatchMessage> flushAll(Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks,
            int maxPerPacket) {
        List<CountUpdateBatchMessage> out = new ArrayList<>();
        for (Long2ObjectMap.Entry<Int2IntOpenHashMap> entry : chunks.long2ObjectEntrySet()) {
            long chunkKey = entry.getLongKey();
            int chunkX = CountUpdateBatcher.unpackChunkX(chunkKey);
            int chunkZ = CountUpdateBatcher.unpackChunkZ(chunkKey);
            CountUpdateBatcher.buildBatches(chunkX, chunkZ, entry.getValue(), maxPerPacket, out::add);
        }
        return out;
    }
}
