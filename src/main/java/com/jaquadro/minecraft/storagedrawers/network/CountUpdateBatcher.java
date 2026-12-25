package com.jaquadro.minecraft.storagedrawers.network;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.Packet;
import net.minecraft.server.management.PlayerManager;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.world.WorldEvent;

import com.jaquadro.minecraft.storagedrawers.StorageDrawers;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.relauncher.Side;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

/**
 * Coalesces drawer count changes per (world, chunk, block position, slot) and flushes them at the end of each server
 * tick as bounded {@link CountUpdateBatchMessage} packets sent only to players actively watching each chunk.
 */
public final class CountUpdateBatcher {

    public static final CountUpdateBatcher INSTANCE = new CountUpdateBatcher();

    private static final int RETAINED_CHUNK_MAP_CAPACITY = 64;

    private static final Map<WorldServer, Long2ObjectOpenHashMap<Int2IntOpenHashMap>> pendingByWorld = new IdentityHashMap<>();
    private static final List<EntityPlayerMP> watcherScratch = new ArrayList<>();

    private CountUpdateBatcher() {}

    /**
     * Records a pending count update for the given drawer slot, skipping immediately if no players are watching the
     * chunk.
     */
    public static void enqueue(World world, int x, int y, int z, int slot, int newCount) {
        if (!(world instanceof WorldServer) || world.isRemote) return;
        WorldServer worldServer = (WorldServer) world;
        if (worldServer.playerEntities.isEmpty()) return;

        PlayerManager playerManager = worldServer.getPlayerManager();
        if (playerManager == null || !playerManager.func_152621_a(x >> 4, z >> 4)) return;

        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = pendingByWorld.get(worldServer);
        if (chunks == null) {
            chunks = new Long2ObjectOpenHashMap<>();
            pendingByWorld.put(worldServer, chunks);
        }

        enqueueInto(chunks, x, y, z, slot, newCount);
    }

    /**
     * Clears a pending count update for a single slot when a full tile-entity sync supersedes it.
     */
    public static void clear(World world, int x, int y, int z, int slot) {
        if (!(world instanceof WorldServer) || world.isRemote) return;

        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = pendingByWorld.get(world);
        if (chunks == null || chunks.isEmpty()) return;

        clearFrom(chunks, x, y, z, slot);
    }

    /**
     * Clears all pending count updates for a drawer tile entity (e.g. on {@code invalidate()}).
     */
    public static void clearTile(World world, int x, int y, int z, int slotCount) {
        if (!(world instanceof WorldServer) || world.isRemote) return;

        Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = pendingByWorld.get(world);
        if (chunks == null || chunks.isEmpty()) return;

        clearTileFrom(chunks, x, y, z, slotCount);
    }

    public static void clearWorld(World world) {
        if (!(world instanceof WorldServer) || world.isRemote) return;
        pendingByWorld.remove(world);
    }

    public static void clearAll() {
        pendingByWorld.clear();
        watcherScratch.clear();
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.side != Side.SERVER || event.phase != TickEvent.Phase.END) return;

        flushAll();
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        clearWorld(event.world);
    }

    public static void flushAll() {
        if (pendingByWorld.isEmpty()) return;

        for (Map.Entry<WorldServer, Long2ObjectOpenHashMap<Int2IntOpenHashMap>> worldEntry : pendingByWorld
                .entrySet()) {
            Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks = worldEntry.getValue();
            if (!chunks.isEmpty()) {
                flush(worldEntry.getKey(), chunks);
            }
        }
    }

    private static void flush(WorldServer world, Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks) {
        try {
            if (world.playerEntities.isEmpty()) return;

            PlayerManager playerManager = world.getPlayerManager();
            if (playerManager == null) return;

            ObjectIterator<Long2ObjectMap.Entry<Int2IntOpenHashMap>> chunkIter = chunks.long2ObjectEntrySet()
                    .fastIterator();
            while (chunkIter.hasNext()) {
                Long2ObjectMap.Entry<Int2IntOpenHashMap> chunkEntry = chunkIter.next();
                Int2IntOpenHashMap entries = chunkEntry.getValue();
                if (entries.isEmpty()) continue;

                long chunkKey = chunkEntry.getLongKey();
                int chunkX = unpackChunkX(chunkKey);
                int chunkZ = unpackChunkZ(chunkKey);
                if (!playerManager.func_152621_a(chunkX, chunkZ)) continue;

                watcherScratch.clear();
                List players = world.playerEntities;
                for (int i = 0, n = players.size(); i < n; i++) {
                    Object obj = players.get(i);
                    if (obj instanceof EntityPlayerMP) {
                        EntityPlayerMP player = (EntityPlayerMP) obj;
                        if (playerManager.isPlayerWatchingChunk(player, chunkX, chunkZ)) {
                            watcherScratch.add(player);
                        }
                    }
                }
                if (watcherScratch.isEmpty()) continue;

                buildBatches(chunkX, chunkZ, entries, CountUpdateBatchMessage.MAX_ENTRIES_PER_PACKET, message -> {
                    Packet packet = StorageDrawers.network.getPacketFrom(message);
                    for (int i = 0, n = watcherScratch.size(); i < n; i++) {
                        watcherScratch.get(i).playerNetServerHandler.sendPacket(packet);
                    }
                });
            }
        } finally {
            watcherScratch.clear();
            chunks.clear();
            chunks.trim(RETAINED_CHUNK_MAP_CAPACITY);
        }
    }

    static int pendingWorldCount() {
        return pendingByWorld.size();
    }

    static void enqueueInto(Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks, int x, int y, int z, int slot,
            int newCount) {
        long chunkKey = ChunkCoordIntPair.chunkXZ2Int(x >> 4, z >> 4);
        Int2IntOpenHashMap entries = chunks.get(chunkKey);
        if (entries == null) {
            entries = new Int2IntOpenHashMap();
            chunks.put(chunkKey, entries);
        }

        entries.put(packEntryKey(x, y, z, slot), newCount);
    }

    static void clearFrom(Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks, int x, int y, int z, int slot) {
        long chunkKey = ChunkCoordIntPair.chunkXZ2Int(x >> 4, z >> 4);
        Int2IntOpenHashMap entries = chunks.get(chunkKey);
        if (entries == null) return;

        entries.remove(packEntryKey(x, y, z, slot));
        if (entries.isEmpty()) chunks.remove(chunkKey);
    }

    static void clearTileFrom(Long2ObjectOpenHashMap<Int2IntOpenHashMap> chunks, int x, int y, int z, int slotCount) {
        long chunkKey = ChunkCoordIntPair.chunkXZ2Int(x >> 4, z >> 4);
        Int2IntOpenHashMap entries = chunks.get(chunkKey);
        if (entries == null) return;

        for (int slot = 0; slot < slotCount; slot++) {
            entries.remove(packEntryKey(x, y, z, slot));
        }
        if (entries.isEmpty()) chunks.remove(chunkKey);
    }

    static void buildBatches(int chunkX, int chunkZ, Int2IntOpenHashMap entries, int maxEntriesPerPacket,
            Consumer<CountUpdateBatchMessage> consumer) {
        int remaining = entries.size();
        if (remaining == 0) return;

        int batchCap = Math.min(remaining, maxEntriesPerPacket);
        int[] packedPosSlots = new int[batchCap];
        int[] counts = new int[batchCap];
        int idx = 0;

        ObjectIterator<Int2IntMap.Entry> iter = entries.int2IntEntrySet().fastIterator();
        while (iter.hasNext()) {
            Int2IntMap.Entry entry = iter.next();
            remaining--;

            packedPosSlots[idx] = entry.getIntKey();
            counts[idx] = entry.getIntValue();
            idx++;

            if (idx == batchCap) {
                consumer.accept(new CountUpdateBatchMessage(chunkX, chunkZ, idx, packedPosSlots, counts));
                idx = 0;
                if (remaining > 0) {
                    batchCap = Math.min(remaining, maxEntriesPerPacket);
                    packedPosSlots = new int[batchCap];
                    counts = new int[batchCap];
                }
            }
        }

        if (idx > 0) {
            consumer.accept(new CountUpdateBatchMessage(chunkX, chunkZ, idx, packedPosSlots, counts));
        }
    }

    static int packEntryKey(int x, int y, int z, int slot) {
        return CountUpdateBatchMessage.packPosSlot(x, y, z, slot);
    }

    static int unpackChunkX(long chunkKey) {
        return (int) chunkKey;
    }

    static int unpackChunkZ(long chunkKey) {
        return (int) (chunkKey >>> 32);
    }
}
