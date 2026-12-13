package live.minehub.polarpaper.core.generator;

import ca.spottedleaf.concurrentutil.lock.ReentrantAreaLock;
import ca.spottedleaf.concurrentutil.util.ConcurrentUtil;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.PoiChunk;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkTaskScheduler;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightInterface;
import io.papermc.paper.FeatureHooks;
import live.minehub.polarpaper.core.NmsCompats;
import live.minehub.polarpaper.core.util.*;
import live.minehub.polarpaper.core.world.NoUnloadLevelChunk;
import live.minehub.polarpaper.core.world.PolarChunk;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class ChunkUtils {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkUtils.class);

    private static final MethodHandle GET_OR_CREATE_CHUNK_HOLDER_HANDLE;
    private static final VarHandle CURRENT_CHUNK_HANDLE;
    private static final VarHandle CURRENT_GEN_STATUS_HANDLE;
    private static final VarHandle CHUNK_COMPLETIONS_HANDLE;
    private static final VarHandle LAST_CHUNK_COMPLETION_HANDLE;
    private static final VarHandle ENTITY_CHUNK_HANDLE;
    private static final VarHandle POI_CHUNK_HANDLE;
    private static final VarHandle CHUNK_COMPLETION_ARRAY_HANDLE = ConcurrentUtil.getArrayHandle(NewChunkHolder.ChunkCompletion[].class);
    private static final ChunkStatus[] ALL_STATUSES = ChunkStatus.getStatusList().toArray(new ChunkStatus[0]);

    static {
        try {
            GET_OR_CREATE_CHUNK_HOLDER_HANDLE = MethodHandles
                    .privateLookupIn(ChunkHolderManager.class, MethodHandles.lookup())
                    .findVirtual(ChunkHolderManager.class, "getOrCreateChunkHolder", MethodType.methodType(NewChunkHolder.class, int.class, int.class));

            CURRENT_CHUNK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "currentChunk", ChunkAccess.class);
            CURRENT_GEN_STATUS_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "currentGenStatus", ChunkStatus.class);
            CHUNK_COMPLETIONS_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "chunkCompletions", NewChunkHolder.ChunkCompletion[].class);
            LAST_CHUNK_COMPLETION_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "lastChunkCompletion", NewChunkHolder.ChunkCompletion.class);
            ENTITY_CHUNK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "entityChunk", ChunkEntitySlices.class);
            POI_CHUNK_HANDLE = MethodHandles
                    .privateLookupIn(NewChunkHolder.class, MethodHandles.lookup())
                    .findVarHandle(NewChunkHolder.class, "poiChunk", PoiChunk.class);
        } catch (NoSuchFieldException | IllegalAccessException | NoSuchMethodException e) {
            throw new RuntimeException(e);
        }
    }

    public static void insertChunk(ServerLevel serverLevel, NoUnloadLevelChunk newLevelChunk) {
        insertChunk(serverLevel, newLevelChunk, true, null);
    }

    public static void insertChunk(ServerLevel serverLevel, NoUnloadLevelChunk newLevelChunk, boolean registerTicks, @Nullable PoiChunk poiChunk) {
        newLevelChunk.setLightCorrect(true);
        newLevelChunk.tryMarkSaved();

        int chunkX = newLevelChunk.locX;
        int chunkZ = newLevelChunk.locZ;
        ChunkTaskScheduler chunkTaskScheduler = serverLevel.moonrise$getChunkTaskScheduler();
        ChunkHolderManager chunkHolderManager = chunkTaskScheduler.chunkHolderManager;
        PoiChunk resolvedPoiChunk = poiChunk != null ? poiChunk : PoiUtil.buildPoiChunk(serverLevel, newLevelChunk);

        // Begin reflection hell :D
        ReentrantAreaLock.Node lock = chunkHolderManager.ticketLockArea.lock(chunkX, chunkZ);
        ReentrantAreaLock.Node lock1 = chunkTaskScheduler.schedulingLockArea.lock(chunkX, chunkZ);
        NewChunkHolder newChunkHolder;
        boolean attachedPoiChunk = false;
        try {
            newChunkHolder = (NewChunkHolder) GET_OR_CREATE_CHUNK_HOLDER_HANDLE.invokeExact(chunkHolderManager, chunkX, chunkZ);
            // POI are not stored in polar files, attach the pre-scanned POI chunk
            if (newChunkHolder.getPoiChunk() == null) {
                POI_CHUNK_HANDLE.set(newChunkHolder, resolvedPoiChunk);
                attachedPoiChunk = true;
            }
        } catch (Throwable e) {
            throw new RuntimeException(e);
        } finally {
            chunkTaskScheduler.schedulingLockArea.unlock(lock1);
            chunkHolderManager.ticketLockArea.unlock(lock);
        }

        newLevelChunk.needsDecoration = false;
        newLevelChunk.mustNotSave = true;
        // Ensure heightmaps are primed before publishing the chunk (no-op when already loaded/primed off-thread)
        HeightmapUtil.ensurePrimed(newLevelChunk);

        CURRENT_CHUNK_HANDLE.set(newChunkHolder, newLevelChunk);
        CURRENT_GEN_STATUS_HANDLE.set(newChunkHolder, ChunkStatus.FULL);
        newLevelChunk.moonrise$setChunkHolder(newChunkHolder);

        // Populate every status up to and including FULL
        // This mirrors what replaceProtoChunk() does, but for all statuses including FULL
        NewChunkHolder.ChunkCompletion[] chunkCompletions = (NewChunkHolder.ChunkCompletion[]) CHUNK_COMPLETIONS_HANDLE.get(newChunkHolder);
        for (ChunkStatus status : ALL_STATUSES) {
            NewChunkHolder.ChunkCompletion completion = new NewChunkHolder.ChunkCompletion(newLevelChunk, status);
            CHUNK_COMPLETION_ARRAY_HANDLE.setVolatile(chunkCompletions, status.getIndex(), completion);

            if (status == ChunkStatus.FULL) {
                LAST_CHUNK_COMPLETION_HANDLE.set(newChunkHolder, completion);
            }
        }

        newLevelChunk.setFullStatus(() -> FullChunkStatus.ENTITY_TICKING);
        newLevelChunk.runPostLoad();
        newLevelChunk.setLoaded(true);
        newLevelChunk.registerAllBlockEntitiesAfterLevelLoad();
        if (registerTicks) newLevelChunk.registerTickContainerInLevel(serverLevel);
        if (attachedPoiChunk) {
            resolvedPoiChunk.load();
        }

        initializeEntityChunk(newChunkHolder);
    }

    public static CompletableFuture<Void> registerTickContainers(Plugin plugin, ServerLevel level, List<NoUnloadLevelChunk> chunks) {
        if (chunks.isEmpty()) return CompletableFuture.completedFuture(null);
        if (!FoliaUtil.isFolia()) {
            return TaskFutures.runGlobal(plugin, () -> {
                for (NoUnloadLevelChunk chunk : chunks) {
                    chunk.registerTickContainerInLevel(level);
                }
                return null;
            });
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>(chunks.size());
        for (NoUnloadLevelChunk chunk : chunks) {
            futures.add(TaskFutures.runRegion(plugin, level.getWorld(), chunk.locX, chunk.locZ, () -> {
                chunk.registerTickContainerInLevel(level);
                return null;
            }));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    public static SWMRNibbleArray[] createNibbleArray(int sectionCount) {
        SWMRNibbleArray[] array = new SWMRNibbleArray[sectionCount];
        array[0] = new SWMRNibbleArray();
        array[array.length - 1] = new SWMRNibbleArray();
        return array;
    }

    public static void lightChunk(ServerLevel level, LevelChunk chunk) {
        ThreadedLevelLightEngine threadedEngine = (ThreadedLevelLightEngine) level.getLightEngine();
        StarLightInterface starlight = threadedEngine.starlight$getLightEngine();
        starlight.lightChunk(chunk, StarLightEngine.getEmptySectionsForChunk(chunk));
    }

    private static ChunkEntitySlices initializeEntityChunk(NewChunkHolder holder) {
        ChunkEntitySlices slices = new ChunkEntitySlices(
                holder.world, holder.chunkX, holder.chunkZ, holder.getChunkStatus(),
                holder.holderData, WorldUtil.getMinSection(holder.world), WorldUtil.getMaxSection(holder.world)
        );
        slices.setTransient(false);

        ENTITY_CHUNK_HANDLE.set(holder, slices);

        holder.world.moonrise$getEntityLookup().entitySectionLoad(holder.chunkX, holder.chunkZ, slices);

        return slices;
    }

    public static void addBlockEntity(PolarChunk.BlockEntity polarBlockEntity, ChunkAccess chunk) {
        int posIndex = polarBlockEntity.index();

        int x = CoordConversion.chunkBlockIndexGetX(posIndex);
        int y = CoordConversion.chunkBlockIndexGetY(posIndex);
        int z = CoordConversion.chunkBlockIndexGetZ(posIndex);

        addBlockEntity(x, y, z, polarBlockEntity.id(), polarBlockEntity.data(), chunk);
    }

    /**
     * Adds a block entity from vanilla shaped NBT, where x and z are world coordinates (Slime)
     */
    public static void addBlockEntity(CompoundTag tag, ChunkAccess chunk) {
        int x = tag.getIntOr("x", 0) & 15;
        int y = tag.getIntOr("y", 0);
        int z = tag.getIntOr("z", 0) & 15;
        addBlockEntity(x, y, z, null, tag, chunk);
    }

    public static void addBlockEntity(int x, int y, int z, @Nullable CompoundTag nbt, ChunkAccess chunk) {
        addBlockEntity(x, y, z, null, nbt, chunk);
    }

    /**
     * Adds a block entity at chunk relative x, y, z.
     * Creates it from its stored id (NBT {@code id}, else {@code storedId}) when valid for the block so non-default
     * block entities (e.g. {@code minecraft:piston} on {@code moving_piston}) are preserved, falling back to the
     * block's own {@link EntityBlock#newBlockEntity}.
     */
    public static void addBlockEntity(int x, int y, int z, @Nullable String storedId, @Nullable CompoundTag nbt, ChunkAccess chunk) {
        BlockState blockState = chunk.getBlockState(x, y, z);
        BlockPos blockPos = new BlockPos(chunk.locX * 16 + x, y, chunk.locZ * 16 + z);
        CompoundTag data = nbt == null ? new CompoundTag() : nbt;

        BlockEntity blockEntity = null;
        String id = data.getString("id").filter(s -> !s.isEmpty()).orElse(storedId);
        // "DUMMY" is what vanilla writes for a block entity without data, fall back to the block's own one
        if (id != null && !id.isEmpty() && !id.equals("DUMMY")) {
            Identifier key = Identifier.tryParse(id);
            BlockEntityType<?> type = key == null ? null : BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(key);
            if (type != null && type.isValid(blockState)) {
                blockEntity = type.create(blockPos, blockState);
            }
        }
        if (blockEntity == null && blockState.getBlock() instanceof EntityBlock entityBlock) {
            blockEntity = entityBlock.newBlockEntity(blockPos, blockState);
        }
        if (blockEntity == null) {
            LOGGER.debug("Skipping block entity {} at {}, block {} has no block entity", id, blockPos, blockState);
            return;
        }

        var registryAccess = ((CraftServer) Bukkit.getServer()).getServer().registryAccess();
        try (var problemReporter = new ProblemReporter.ScopedCollector(() -> "addBlockEntity", LOGGER)) {
            NmsCompats.get().loadBlockEntity(blockEntity, data, registryAccess, problemReporter);
        }

        if (chunk instanceof LevelChunk levelChunk) {
            blockEntity.setLevel(levelChunk.getLevel());
            levelChunk.addAndRegisterBlockEntity(blockEntity);
        } else {
            chunk.blockEntities.put(blockPos, blockEntity);
        }
    }

    public static CompletableFuture<Void> insertEmptyChunks(Plugin plugin, ServerLevel level) {
        int paddedViewDist = FeatureHooks.getViewDistance(level) + 2;
        ChunkHolderManager chunkHolderManager = level.moonrise$getChunkTaskScheduler().chunkHolderManager;

        // Building the chunks, their heightmaps and POI is the expensive part, only the insert has to run on the
        // chunk's region thread, which is the main thread on Paper
        return TaskFutures.runAsync(plugin, () -> {
            List<EmptyChunk> emptyChunks = new ArrayList<>();
            for (int x = -paddedViewDist; x <= paddedViewDist; x++) {
                for (int z = -paddedViewDist; z <= paddedViewDist; z++) {
                    if (isInserted(chunkHolderManager, x, z)) continue;
                    NoUnloadLevelChunk chunk = createEmptyChunk(level, x, z);
                    HeightmapUtil.ensurePrimed(chunk);
                    emptyChunks.add(new EmptyChunk(chunk, PoiUtil.buildPoiChunk(level, chunk)));
                }
            }
            return emptyChunks;
        }).thenCompose(emptyChunks -> {
            List<CompletableFuture<Void>> futures = new ArrayList<>(emptyChunks.size());
            for (EmptyChunk emptyChunk : emptyChunks) {
                NoUnloadLevelChunk chunk = emptyChunk.chunk();
                futures.add(TaskFutures.runRegion(plugin, level.getWorld(), chunk.locX, chunk.locZ, () -> {
                    // Checked again, the chunk may have been inserted since it was built
                    if (isInserted(chunkHolderManager, chunk.locX, chunk.locZ)) return null;
                    insertChunk(level, chunk, true, emptyChunk.poiChunk());
                    return null;
                }));
            }
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        });
    }

    private record EmptyChunk(NoUnloadLevelChunk chunk, PoiChunk poiChunk) {
    }

    // Skip chunks already inserted by the loader
    private static boolean isInserted(ChunkHolderManager chunkHolderManager, int x, int z) {
        NewChunkHolder holder = chunkHolderManager.getChunkHolder(x, z);
        return holder != null && holder.getCurrentChunk() instanceof NoUnloadLevelChunk;
    }

    private static NoUnloadLevelChunk createEmptyChunk(ServerLevel level, int x, int z) {
        NoUnloadLevelChunk emptyChunk = new NoUnloadLevelChunk(level, new ChunkPos(x, z));
        boolean[] emptySections = new boolean[emptyChunk.getSectionsCount()];
        Arrays.fill(emptySections, true);
        emptyChunk.starlight$setBlockEmptinessMap(emptySections.clone());
        emptyChunk.starlight$setSkyEmptinessMap(emptySections);
        emptyChunk.setLightCorrect(true);
        return emptyChunk;
    }

}
