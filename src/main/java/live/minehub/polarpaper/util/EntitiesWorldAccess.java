package live.minehub.polarpaper.util;

import live.minehub.polarpaper.core.event.PolarEntitySpawnEvent;
import live.minehub.polarpaper.core.userdata.EntitySerializer;
import live.minehub.polarpaper.core.userdata.EntityUtil;
import live.minehub.polarpaper.core.util.CoordConversion;
import live.minehub.polarpaper.core.util.FoliaUtil;
import live.minehub.polarpaper.core.util.MemorySegmentReader;
import live.minehub.polarpaper.core.util.MemorySegmentWriter;
import live.minehub.polarpaper.core.world.PolarEntity;
import live.minehub.polarpaper.core.world.PolarWorldAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.DefaultedRegistry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickAccess;
import net.minecraft.world.ticks.TickPriority;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.craftbukkit.persistence.DirtyCraftPersistentDataContainer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Provides features not available in the standard polar format.
 * Currently entities, the chunk's persistent data, and pending block/fluid ticks.
 */
public class EntitiesWorldAccess implements PolarWorldAccess {

    private static final Logger LOGGER = LoggerFactory.getLogger(EntitiesWorldAccess.class);

    // Current version of the features chunk data
    private static final byte CURRENT_FEATURES_VERSION = 3;
    private static final byte ENTITIES_VERSION = 1;
    private static final byte PERSISTENT_DATA_CONTAINER_VERSION = 2;
    private static final byte PENDING_TICKS_VERSION = 3;

    private final Plugin plugin;
    private final EntitySerializer entitySerializer;
    public EntitiesWorldAccess(Plugin plugin, EntitySerializer entitySerializer) {
       this.plugin = plugin;
       this.entitySerializer = entitySerializer;
    }

    @Override
    public Plugin getPlugin() {
        return plugin;
    }

    @Override
    public void loadChunkData(World world, ChunkAccess chunk, final byte @Nullable [] userData) {
        if (userData == null || userData.length == 0) return;

        ServerLevel level = ((CraftWorld) world).getHandle();

        MemorySegment segment = MemorySegment.ofArray(userData);
        MemorySegmentReader reader = new MemorySegmentReader(segment);

        byte version = reader.readByte();

        List<PolarEntity> entities = EntityUtil.getEntities(reader);
        List<net.minecraft.world.entity.Entity> successEntities = new ArrayList<>();

        for (PolarEntity polarEntity : entities) {
            net.minecraft.world.entity.Entity entity = polarEntity.toNMSEntity(entitySerializer, world, polarEntity.getLocation(world, chunk.locX, chunk.locZ));
            if (entity == null) continue;

            CraftEntity bukkitEntity = entity.getBukkitEntity();
            Location spawnLocation = bukkitEntity.getLocation();

            PolarEntitySpawnEvent event = new PolarEntitySpawnEvent(polarEntity, bukkitEntity, spawnLocation, false);
            event.callEvent();
            if (!event.isCancelled()) {
                successEntities.add(entity);
            }
        }

        level.moonrise$getEntityLookup().addEntityChunkEntities(successEntities, chunk.getPos());

        if (version >= PERSISTENT_DATA_CONTAINER_VERSION) {
            PersistentDataContainer persistentDataContainer = chunk.persistentDataContainer;
            try {
                byte[] bytes = reader.readByteArray();
                persistentDataContainer.readFromBytes(bytes);
            } catch (IOException e) {
                LOGGER.error("Failed to deserialize persistent data container", e);
            }
        }

        if (version >= PENDING_TICKS_VERSION) {
            readTicks(reader, level, chunk, BuiltInRegistries.BLOCK, chunk.getBlockTicks());
            readTicks(reader, level, chunk, BuiltInRegistries.FLUID, chunk.getFluidTicks());
        }
    }

    @Override
    public void saveChunkData(ChunkAccess chunk,
                              Map<BlockPos, BlockEntity> blockEntities,
                              Entity[] entities, ChunkAccess.@Nullable PackedTicks packedTicks,
                              MemorySegmentWriter writer) {
        List<CompletableFuture<@Nullable PolarEntity>> entityFutures = new ArrayList<>();

        for (@NotNull Entity entity : entities) {
            if (entity.getType() == EntityType.PLAYER) continue;
            if (!entity.isPersistent()) continue;
            CompletableFuture<@Nullable PolarEntity> future = new CompletableFuture<>();
            FoliaUtil.scheduleOnEntityIfFolia(plugin, entity, () -> {
                PolarEntity polarEntity = EntityUtil.entityToPolarEntity(entity, plugin, entitySerializer);
                future.complete(polarEntity);
            }, () -> future.complete(null));
            entityFutures.add(future);
        }

        List<PolarEntity> polarEntities = new ArrayList<>();
        for (CompletableFuture<@Nullable PolarEntity> entityFuture : entityFutures) {
            PolarEntity polarEntity = entityFuture.join();
            if (polarEntity == null) continue;
            polarEntities.add(polarEntity);
        }

        writer.writeByte(CURRENT_FEATURES_VERSION);
        EntityUtil.writeEntities(polarEntities, writer);

        DirtyCraftPersistentDataContainer persistentDataContainer = chunk.persistentDataContainer;
        try {
            byte[] bytes = persistentDataContainer.serializeToBytes();
            writer.writeByteArray(bytes);
        } catch (IOException e) {
            LOGGER.error("Failed to serialize persistent data container", e);
            writer.writeByteArray(new byte[0]);
        }

        if (packedTicks != null) {
            writeTicks(packedTicks.blocks(), BuiltInRegistries.BLOCK, writer);
            writeTicks(packedTicks.fluids(), BuiltInRegistries.FLUID, writer);
        } else {
            writer.writeVarInt(0);
            writer.writeVarInt(0);
        }
    }

    private static <T> void readTicks(MemorySegmentReader reader, ServerLevel level, ChunkAccess chunk,
                                      DefaultedRegistry<T> registry, TickAccess<T> tickAccess) {
        int count = reader.readVarInt();
        int baseX = chunk.locX << 4;
        int baseZ = chunk.locZ << 4;
        for (int i = 0; i < count; i++) {
            int posIndex = reader.readInt();
            String id = reader.readString();
            int delay = reader.readVarInt();
            TickPriority priority = TickPriority.byValue(reader.readByte());

            Identifier key = Identifier.tryParse(id);
            if (key == null) continue;
            T value = registry.getOptional(key).orElse(null);
            if (value == null) continue;

            BlockPos pos = new BlockPos(
                    baseX + CoordConversion.chunkBlockIndexGetX(posIndex),
                    CoordConversion.chunkBlockIndexGetY(posIndex),
                    baseZ + CoordConversion.chunkBlockIndexGetZ(posIndex)
            );
            tickAccess.schedule(level.createTick(pos, value, delay, priority));
        }
    }

    private static <T> void writeTicks(List<SavedTick<T>> ticks, DefaultedRegistry<T> registry, MemorySegmentWriter writer) {
        writer.writeVarInt(ticks.size());
        for (SavedTick<T> tick : ticks) {
            BlockPos pos = tick.pos();
            writer.writeInt(CoordConversion.chunkBlockIndex(pos.getX(), pos.getY(), pos.getZ()));
            writer.writeString(registry.getKey(tick.type()).toString());
            writer.writeVarInt(tick.delay());
            writer.writeByte((byte) tick.priority().getValue());
        }
    }

}
