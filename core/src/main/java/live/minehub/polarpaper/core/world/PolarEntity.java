package live.minehub.polarpaper.core.world;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import live.minehub.polarpaper.core.userdata.EntitySerializer;
import live.minehub.polarpaper.core.util.MemorySegmentReader;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.entity.Entity;
import org.bukkit.*;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.Locale;

public record PolarEntity(double x, double y, double z, float yaw, float pitch, byte[] bytes) {

    private static final Direction[] HORIZONTAL_DIRECTIONS = {Direction.SOUTH, Direction.WEST, Direction.NORTH, Direction.EAST};

    /**
     * Parses this entity's NBT bytes and prepares the compound (DFU upgrade, position, rotation, hanging entity facing).
     * Thread-safe and intended to be called off the tick/region thread.
     */
    public @Nullable CompoundTag readAndPrepareCompound(Location spawnLocation) {
        MemorySegmentReader reader = new MemorySegmentReader(MemorySegment.ofArray(bytes));
        CompoundTag compound;
        try {
            compound = NbtIo.read(reader, NbtAccounter.uncompressedQuota());
        } catch (IOException _) {
            return null;
        }
        return prepareCompound(spawnLocation, compound);
    }

    public static @Nullable CompoundTag prepareCompound(Location spawnLocation, CompoundTag compound) {
        Integer dataVersion = compound.getInt("DataVersion").orElse(null);
        if (dataVersion == null) return null;
        int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        if (dataVersion < currentVersion) {
            compound = PlatformHooks.get().convertNBT(References.ENTITY, MinecraftServer.getServer().getFixerUpper(), compound, dataVersion, currentVersion);
        }

        ListTag posTag = new ListTag();
        posTag.add(DoubleTag.valueOf(spawnLocation.x()));
        posTag.add(DoubleTag.valueOf(spawnLocation.y()));
        posTag.add(DoubleTag.valueOf(spawnLocation.z()));
        compound.put("Pos", posTag);
        ListTag rotationTag = new ListTag();
        rotationTag.add(FloatTag.valueOf(spawnLocation.getYaw()));
        rotationTag.add(FloatTag.valueOf(spawnLocation.getPitch()));
        compound.put("Rotation", rotationTag);

        String rawId = compound.getStringOr("id", "");
        String entityId = rawId.startsWith("minecraft:") ? rawId.substring(10) : rawId;

        // Rotate painting
        if (entityId.equals("painting")) {
            String paintingVariant = compound.getString("variant").orElse(null);
            if (paintingVariant != null) {
                int facingIndex = Math.floorMod((int) Math.floor(spawnLocation.getYaw() / 90), 4);
                compound.put("facing", IntTag.valueOf(facingIndex));

                Direction paintingDir = HORIZONTAL_DIRECTIONS[facingIndex];
                Direction counterClockWise = paintingDir.getCounterClockWise();
                Vec3i unitVec3i = counterClockWise.getUnitVec3i();

                Art art = RegistryAccess.registryAccess().getRegistry(RegistryKey.PAINTING_VARIANT)
                        .get(NamespacedKey.fromString(paintingVariant.toLowerCase(Locale.ROOT)));
                if (art != null && art.getBlockHeight() % 2 == 0) spawnLocation.subtract(0, 1, 0);
                if (art != null && art.getBlockWidth() % 2 == 0) {
                    spawnLocation.subtract(unitVec3i.getX() * 0.5, 0, unitVec3i.getZ() * 0.5);
                }

                IntArrayTag blockPosTag = new IntArrayTag(new int[]{spawnLocation.blockX(), spawnLocation.blockY(), spawnLocation.blockZ()});
                compound.put("block_pos", blockPosTag);
            }
        } else if (entityId.equals("item_frame") || entityId.equals("glow_item_frame")) {
            // Rotate item frame
            // 3-south, 4-west, 2-north, 5-east, 1-top, and 0-bottom
            Integer facingValue = compound.getInt("Facing").orElse(null);
            if (facingValue != null && facingValue != 1 && facingValue != 0) {
                int facingIndex = Math.floorMod((int) Math.floor(spawnLocation.getYaw() / 90), 4);
                int newFacingValue = HORIZONTAL_DIRECTIONS[facingIndex].get3DDataValue();
                compound.put("Facing", IntTag.valueOf(newFacingValue));

                IntArrayTag blockPosTag = new IntArrayTag(new int[]{spawnLocation.blockX(), spawnLocation.blockY(), spawnLocation.blockZ()});
                compound.put("block_pos", blockPosTag);
            }
        }

        return compound;
    }

    public @Nullable Entity toNMSEntity(EntitySerializer entitySerializer, World world, Location spawnLocation) {
        CompoundTag compound = readAndPrepareCompound(spawnLocation);
        if (compound == null) return null;
        return entitySerializer.compoundToEntity(world, compound);
    }

    public static @Nullable Entity toNMSEntity(EntitySerializer entitySerializer, World world, Location spawnLocation, CompoundTag compound) {
        compound = prepareCompound(spawnLocation, compound);
        if (compound == null) return null;
        return entitySerializer.compoundToEntity(world, compound);
    }

    public Location getLocation(Chunk chunk) {
        return getLocation(chunk.getWorld(), chunk.getX(), chunk.getZ());
    }

    public Location getLocation(@Nullable World world, int chunkX, int chunkZ) {
        // fix for previous version and also sanity check :)
        double realX = x;
        double realZ = z;
        if (x < 0) realX += 16;
        if (z < 0) realZ += 16;

        return new Location(world, realX + chunkX * 16, y, realZ + chunkZ * 16, yaw, pitch);
    }

}
