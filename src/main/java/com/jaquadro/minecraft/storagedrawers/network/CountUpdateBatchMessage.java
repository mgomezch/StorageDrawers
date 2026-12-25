package com.jaquadro.minecraft.storagedrawers.network;

import net.minecraft.client.Minecraft;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

import org.apache.logging.log4j.Level;

import com.jaquadro.minecraft.storagedrawers.StorageDrawers;
import com.jaquadro.minecraft.storagedrawers.block.tile.TileEntityDrawers;

import cpw.mods.fml.common.FMLLog;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;

public class CountUpdateBatchMessage implements IMessage {

    /**
     * Maximum number of drawer slot updates per packet. At most 9 bytes per entry (4 bytes packed localXZ/slot/y + up
     * to 5 bytes VarInt count) plus a 10-byte header keeps worst-case payload size (~9.2 KB) well below the 32,767-byte
     * vanilla custom payload limit.
     */
    public static final int MAX_ENTRIES_PER_PACKET = 1024;

    private int chunkX;
    private int chunkZ;
    private int size;
    private int[] packedPosSlots;
    private int[] counts;

    public CountUpdateBatchMessage() {}

    public CountUpdateBatchMessage(int chunkX, int chunkZ, int size, int[] packedPosSlots, int[] counts) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.size = size;
        this.packedPosSlots = packedPosSlots;
        this.counts = counts;
    }

    public int getChunkX() {
        return chunkX;
    }

    public int getChunkZ() {
        return chunkZ;
    }

    public int getSize() {
        return size;
    }

    public int getX(int index) {
        return (chunkX << 4) + ((packedPosSlots[index] >>> 4) & 0xF);
    }

    public int getY(int index) {
        return (short) ((packedPosSlots[index] >>> 16) & 0xFFFF);
    }

    public int getZ(int index) {
        return (chunkZ << 4) + (packedPosSlots[index] & 0xF);
    }

    public int getSlot(int index) {
        return (byte) ((packedPosSlots[index] >>> 8) & 0xFF);
    }

    public int getCount(int index) {
        return counts[index];
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        chunkX = buf.readInt();
        chunkZ = buf.readInt();
        size = readVarInt(buf);
        if (size < 0 || size > MAX_ENTRIES_PER_PACKET) {
            throw new IllegalArgumentException("Invalid CountUpdateBatchMessage entry count: " + size);
        }

        packedPosSlots = new int[size];
        counts = new int[size];

        for (int i = 0; i < size; i++) {
            packedPosSlots[i] = buf.readInt();
            counts[i] = readVarInt(buf);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(chunkX);
        buf.writeInt(chunkZ);
        writeVarInt(buf, size);

        for (int i = 0; i < size; i++) {
            buf.writeInt(packedPosSlots[i]);
            writeVarInt(buf, counts[i]);
        }
    }

    static int packPosSlot(int x, int y, int z, int slot) {
        int localXZ = ((x & 0xF) << 4) | (z & 0xF);
        return localXZ | ((slot & 0xFF) << 8) | ((y & 0xFFFF) << 16);
    }

    static void writeVarInt(ByteBuf buf, int value) {
        while ((value & ~0x7F) != 0) {
            buf.writeByte((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        buf.writeByte(value);
    }

    static int readVarInt(ByteBuf buf) {
        int value = 0;
        int shift = 0;
        byte b;
        do {
            b = buf.readByte();
            value |= (b & 0x7F) << shift;
            shift += 7;
            if (shift > 35) throw new IllegalStateException("VarInt too big");
        } while ((b & 0x80) != 0);
        return value;
    }

    @SideOnly(Side.CLIENT)
    public static class Handler implements IMessageHandler<CountUpdateBatchMessage, IMessage> {

        @Override
        public IMessage onMessage(CountUpdateBatchMessage message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT) {
                World world = Minecraft.getMinecraft().theWorld;
                if (world == null) return null;

                Chunk chunk = world.getChunkFromChunkCoords(message.chunkX, message.chunkZ);
                if (chunk == null || chunk.isEmpty()) return null;

                int baseX = message.chunkX << 4;
                int baseZ = message.chunkZ << 4;
                for (int i = 0; i < message.size; i++) {
                    int packed = message.packedPosSlots[i];
                    int x = baseX + ((packed >>> 4) & 0xF);
                    int z = baseZ + (packed & 0xF);
                    int slot = (byte) ((packed >>> 8) & 0xFF);
                    int y = (short) ((packed >>> 16) & 0xFFFF);
                    TileEntity tileEntity = world.getTileEntity(x, y, z);
                    if (tileEntity instanceof TileEntityDrawers) {
                        ((TileEntityDrawers) tileEntity).clientUpdateCount(slot, message.counts[i]);
                    }
                }
            }

            return null;
        }
    }

    public static class HandlerStub implements IMessageHandler<CountUpdateBatchMessage, IMessage> {

        @Override
        public IMessage onMessage(CountUpdateBatchMessage message, MessageContext ctx) {
            FMLLog.log(StorageDrawers.MOD_ID, Level.WARN, "CountUpdateBatchMessage stub handler called.");
            return null;
        }
    }
}
