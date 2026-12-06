package live.minehub.polarpaper.core.world;

import live.minehub.polarpaper.core.util.MemorySegmentWriter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Provides access to user world data for the polar loader to get and set user
 * specific world data such as objects, as well as provides some relevant callbacks.
 * <br/><br/>
 * Usage if world access is completely optional, dependent features will not add
 * overhead to the format if unused.
 */
@SuppressWarnings("unused")
public interface PolarWorldAccess {
    Plugin getPlugin();

    // TODO: these
//    /**
//     * Called when an instance is created from this chunk loader.
//     * <br/><br/>
//     * Can be used to initialize the world based on saved user data in the world.
//     *
//     * @param instance The Minestom instance being created
//     * @param userData The saved user data, or null if none is present.
//     */
//    default void loadWorldData(@NotNull Instance instance, @Nullable NetworkBuffer userData) {
//    }
//
//    /**
//     * Called when an instance is being saved.
//     * <br/><br/>
//     * Can be used to save user data in the world by writing it to the buffer.
//     *
//     * @param instance The Minestom instance being saved
//     * @param userData A buffer to write user data to save
//     */
//    default void saveWorldData(@NotNull Instance instance, @NotNull NetworkBuffer userData) {
//    }

    /**
     * Called off the tick/region thread while loading a chunk, allowing expensive deserialization
     * (such as NBT parsing) to run before {@link #loadChunkData(World, ChunkAccess, Object)} is invoked
     * on the chunk's tick/region thread.
     *
     * @param world The Bukkit world being loaded into
     * @param chunkX Chunk X coordinate
     * @param chunkZ Chunk Z coordinate
     * @param userData The saved user data, or null if none is present
     * @return Arbitrary prepared state passed to {@link #loadChunkData(World, ChunkAccess, Object)}
     */
    default @Nullable Object prepareChunkData(World world, int chunkX, int chunkZ, byte @Nullable [] userData) {
        return userData;
    }

    /**
     * Called on the chunk's tick/region thread after insertion with the result of {@link #prepareChunkData}.
     */
    default void loadChunkData(World world, ChunkAccess chunk, @Nullable Object preparedData) {
    }

    /**
     * Called when a chunk is being populated, after it's been added to the world.
     * <br/><br/>
     * Can be used to access user data after the chunk has been loaded.
     *
     * @param chunk The Bukkit chunk being populated
     * @param userData The saved user data, or null if none is present
     */
    default void populateChunkData(Chunk chunk, byte @Nullable [] userData) {
    }

    /**
     * Called when a chunk is being saved.
     * <br/><br/>
     * Can be used to save user data in the chunk by writing it to the buffer.
     *
     * @param chunk The chunk being saved
     * @param blockEntities Block entities in the chunk being saved
     * @param entities Entities in the chunk being saved
     * @param packedTicks Pending block and fluid ticks snapshotted with the chunk, or null if saving ticks is disabled
     * @param writer A buffer to write user data to save
     */
    default void saveChunkData(ChunkAccess chunk,
                               Map<BlockPos, BlockEntity> blockEntities, Entity[] entities,
                               ChunkAccess.@Nullable PackedTicks packedTicks,
                               MemorySegmentWriter writer) {
    }

    @ApiStatus.Experimental
    default void loadHeightmaps(ChunkGenerator.ChunkData chunkData, int[][] heightmaps) {
    }

    @ApiStatus.Experimental
    default void saveHeightmaps(ChunkAccess chunk, int[][] heightmaps) {
    }

}