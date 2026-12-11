package live.minehub.polarpaper.core.world;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightEngine;
import live.minehub.polarpaper.core.NmsCompats;
import live.minehub.polarpaper.core.generator.ChunkUtils;
import live.minehub.polarpaper.core.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.ticks.LevelChunkTicks;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

public record PolarChunk(
        int x,
        int z,
        PolarSection[] sections,
        BlockEntity[] blockEntities,
        int[] @Nullable [] heightmaps,
        byte[] userData
) {
    private static final Logger LOGGER = LoggerFactory.getLogger(PolarChunk.class);
    private static final @Nullable MethodHandle FOLIA_REDSTONE_GAME_TIME = findFoliaRedstoneGameTime();

    private static @Nullable MethodHandle findFoliaRedstoneGameTime() {
        if (!FoliaUtil.isFolia()) return null;
        try {
            return MethodHandles.publicLookup().findVirtual(Level.class, "getRedstoneGameTime", MethodType.methodType(long.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static long getTickGameTime(ServerLevel level) {
        if (FOLIA_REDSTONE_GAME_TIME != null) {
            try {
                return (long) FOLIA_REDSTONE_GAME_TIME.invokeExact((Level) level);
            } catch (Throwable ignored) {
                // e.g. during shutdown when no regionized world data is bound to the current thread
            }
        }
        return level.getGameTime();
    }

    public static final int HEIGHTMAP_NONE = 0b0;
    public static final int HEIGHTMAP_MOTION_BLOCKING = 0b1;
    public static final int HEIGHTMAP_MOTION_BLOCKING_NO_LEAVES = 0b10;
    public static final int HEIGHTMAP_OCEAN_FLOOR = 0b100;
    public static final int HEIGHTMAP_OCEAN_FLOOR_WG = 0b1000;
    public static final int HEIGHTMAP_WORLD_SURFACE = 0b10000;
    public static final int HEIGHTMAP_WORLD_SURFACE_WG = 0b100000;
    static final int[] HEIGHTMAPS = new int[]{
            HEIGHTMAP_NONE,
            HEIGHTMAP_MOTION_BLOCKING,
            HEIGHTMAP_MOTION_BLOCKING_NO_LEAVES,
            HEIGHTMAP_OCEAN_FLOOR,
            HEIGHTMAP_OCEAN_FLOOR_WG,
            HEIGHTMAP_WORLD_SURFACE,
            HEIGHTMAP_WORLD_SURFACE_WG,
    };
    public static final int HEIGHTMAP_SIZE = 16 * 16; // Chunk Size X * Chunk Size Z
    public static final int MAX_HEIGHTMAPS = 32;

    public int @Nullable [] heightmap(int type) {
        return heightmaps[type];
    }

    public boolean isEmpty() {
        for (PolarSection section : sections) {
            if (!section.empty()) return false;
        }
        return true;
    }

    public PolarChunk(int x, int z, int sectionCount) {
        // Blank chunk
        this(x, z, new PolarSection[sectionCount], new BlockEntity[0], new int[PolarChunk.MAX_HEIGHTMAPS][], new byte[0]);
        Arrays.setAll(sections, _ -> new PolarSection());
    }

    public PolarChunk withUserData(byte[] newUserData) {
        return new PolarChunk(x, z, sections, blockEntities, heightmaps, newUserData);
    }

    public NoUnloadLevelChunk createLevelChunk(ServerLevel serverLevel) {
        int sectionCount = sections().length;
        SWMRNibbleArray[] blockNibbles = new SWMRNibbleArray[sectionCount + 2]; // light includes extra top and bottom section
        SWMRNibbleArray[] skyNibbles = new SWMRNibbleArray[sectionCount + 2];
        blockNibbles[0] = new SWMRNibbleArray();
        blockNibbles[sectionCount + 1] = new SWMRNibbleArray();
        skyNibbles[0] = new SWMRNibbleArray();
        skyNibbles[sectionCount + 1] = new SWMRNibbleArray();
        boolean lightPresent = false;
        LevelChunkSection[] levelChunkSections = new LevelChunkSection[sectionCount];
        ChunkPos chunkPos = new ChunkPos(x, z);
        for (int i = 0; i < sectionCount; i++) {
            PolarSection polarSection = sections()[i];
            if ((polarSection.skyLightContent() != PolarSection.LightContent.MISSING || polarSection.blockLightContent() != PolarSection.LightContent.MISSING)) lightPresent = true;
            LevelChunkSection section = polarSection.createLevelChunkSection(serverLevel.registryAccess(), PolarSection.getPresetBlockStates(serverLevel, chunkPos, serverLevel.getMinSectionY() + i));
            levelChunkSections[i] = section;
            skyNibbles[i + 1] = polarSection.skyLight();
            blockNibbles[i + 1] = polarSection.blockLight();

        }
        NoUnloadLevelChunk chunk = new NoUnloadLevelChunk(serverLevel, chunkPos, UpgradeData.EMPTY, new LevelChunkTicks<>(), new LevelChunkTicks<>(), 0L, levelChunkSections, null, null);

        if (lightPresent) {
            @Nullable Boolean[] emptinessMap = StarLightEngine.getEmptySectionsForChunk(chunk);
            boolean[] emptinessMapPrim = new boolean[emptinessMap.length];
            for (int i = 0; i < emptinessMap.length; i++) {
                Boolean bool = emptinessMap[i];
                emptinessMapPrim[i] = bool != null && bool;
            }
            chunk.starlight$setBlockEmptinessMap(emptinessMapPrim);
            chunk.starlight$setSkyEmptinessMap(emptinessMapPrim);
            chunk.starlight$setSkyNibbles(skyNibbles);
            chunk.starlight$setBlockNibbles(blockNibbles);
        } else {
            ChunkUtils.lightChunk(serverLevel, chunk);
        }
        chunk.setLightCorrect(true);
        HeightmapUtil.applyHeightmaps(chunk, heightmaps);

        return chunk;
    }

    public record BlockEntity(
            int index,
            @Nullable String id,
            @Nullable CompoundTag data
    ) {

    }

    record Snapshot(
            @Nullable PalettedContainer<BlockState>[] blockStates,
            @Nullable PalettedContainer<Holder<Biome>>[] biomes,
            ChunkAccess.@Nullable PackedTicks packedTicks,
            long[] @Nullable [] rawHeightmaps,
            List<BlockEntity> polarBlockEntities,
            Map<BlockPos, net.minecraft.world.level.block.entity.BlockEntity> blockEntities
    ) {
    }

    static boolean hasMovingPiston(ChunkAccess chunk) {
        if (!(chunk instanceof LevelChunk levelChunk)) return false;
        for (net.minecraft.world.level.block.entity.BlockEntity be : levelChunk.getBlockEntities().values()) {
            if (be instanceof PistonMovingBlockEntity) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    static Snapshot snapshot(ChunkAccess chunk, ServerLevel level, BlockSelector blockSelector, boolean saveTicks, boolean saveHeightmaps) {
        int sectionCount = chunk.getSectionsCount();
        PalettedContainer<BlockState>[] blockStates = new PalettedContainer[sectionCount];
        PalettedContainer<Holder<Biome>>[] biomes = new PalettedContainer[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection section = chunk.getSection(i);
            if (!section.hasOnlyAir()) {
                blockStates[i] = section.getStates().copy();
                biomes[i] = section.getBiomes().copy();
            }
        }
        ChunkAccess.PackedTicks packedTicks = saveTicks
                ? chunk.getTicksForSerialization(getTickGameTime(level))
                : null;
        long[] @Nullable [] rawHeightmaps = saveHeightmaps
                ? HeightmapUtil.snapshotRawHeightmaps(chunk)
                : null;

        List<BlockEntity> polarBlockEntities = new ArrayList<>();
        Map<BlockPos, net.minecraft.world.level.block.entity.BlockEntity> blockEntities = new HashMap<>();
        var registryAccess = level.registryAccess();
        for (BlockPos blockPos : chunk.getBlockEntitiesPos()) {
            net.minecraft.world.level.block.entity.BlockEntity blockEntity = getBlockEntity(chunk, blockPos);
            if (blockEntity == null) continue;
            if (!blockSelector.test(blockPos.getX(), blockPos.getY(), blockPos.getZ())) continue;

            CompoundTag compoundTag = NmsCompats.get().saveBlockEntity(blockEntity, registryAccess);
            Optional<String> id = compoundTag.getString("id");
            if (id.isEmpty()) {
                LOGGER.warn("No ID in block entity data at: {}", blockPos);
                LOGGER.warn("Compound tag: {}", compoundTag);
                continue;
            }

            int index = CoordConversion.chunkBlockIndex(blockPos.getX(), blockPos.getY(), blockPos.getZ());
            polarBlockEntities.add(new BlockEntity(index, id.get(), compoundTag));
            blockEntities.put(blockPos, blockEntity);
        }

        return new Snapshot(blockStates, biomes, packedTicks, rawHeightmaps, polarBlockEntities, blockEntities);
    }

    /**
     * Converts a bukkit world chunk to a polar chunk without light data
     * @param world The bukkit world
     * @param chunkX The X coordinate of the chunk in the bukkit world
     * @param chunkZ The Z coordinate of the chunk in the bukkit world
     * @param blockSelector Used to filter which blocks are converted
     * @param loadChunks Whether to allow loading chunks, otherwise future will return null for unloaded chunks
     * @return The new PolarChunk, null if bukkit world chunk is empty
     */
    public static CompletableFuture<@Nullable PolarChunk> convert(World world, int chunkX, int chunkZ, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean loadChunks) {
        return convert(world, chunkX, chunkZ, worldAccess, blockSelector, false, loadChunks);
    }

    /**
     * Converts a bukkit world chunk to a polar chunk
     * @param world The bukkit world
     * @param chunkX The X coordinate of the chunk in the bukkit world
     * @param chunkZ The Z coordinate of the chunk in the bukkit world
     * @param blockSelector Used to filter which blocks are converted
     * @param saveLight Whether to save light data
     * @param loadChunks Whether to allow loading chunks, otherwise future will return null for unloaded chunks
     * @return The new PolarChunk, null if bukkit world chunk is empty
     */
    public static CompletableFuture<@Nullable PolarChunk> convert(World world, int chunkX, int chunkZ, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean saveLight, boolean loadChunks) {
        return convert(world, chunkX, chunkZ, worldAccess, blockSelector, saveLight, true, true, loadChunks);
    }

    /**
     * Converts a bukkit world chunk to a polar chunk
     * @param world The bukkit world
     * @param chunkX The X coordinate of the chunk in the bukkit world
     * @param chunkZ The Z coordinate of the chunk in the bukkit world
     * @param blockSelector Used to filter which blocks are converted
     * @param saveLight Whether to save light data
     * @param saveTicks Whether to save pending block and fluid ticks
     * @param saveHeightmaps Whether to save heightmaps
     * @param loadChunks Whether to allow loading chunks, otherwise future will return null for unloaded chunks
     * @return The new PolarChunk, null if bukkit world chunk is empty
     */
    public static CompletableFuture<@Nullable PolarChunk> convert(World world, int chunkX, int chunkZ, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean saveLight, boolean saveTicks, boolean saveHeightmaps, boolean loadChunks) {
        return convert(world, chunkX, chunkZ, worldAccess, blockSelector, saveLight, saveTicks, saveHeightmaps, loadChunks, null);
    }

    static CompletableFuture<@Nullable PolarChunk> convert(World world, int chunkX, int chunkZ, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean saveLight, boolean saveTicks, boolean saveHeightmaps, boolean loadChunks, @Nullable Snapshot preSnapshot) {
        CompletableFuture<@Nullable PolarChunk> future = new CompletableFuture<>();

        ServerLevel serverLevel = ((CraftWorld) world).getHandle();

        ChunkHolderManager chunkHolderManager = serverLevel.moonrise$getChunkTaskScheduler().chunkHolderManager;
        NewChunkHolder chunkHolder = chunkHolderManager.getChunkHolder(chunkX, chunkZ);
        if (chunkHolder != null && chunkHolder.getCurrentChunk() != null) {
            if (isChunkEmpty(chunkHolder)) return CompletableFuture.completedFuture(null);

            ChunkEntitySlices entityChunk = chunkHolder.getEntityChunk();
            CompletableFuture.supplyAsync(() -> convert(world, chunkHolder.getCurrentChunk(), entityChunk, worldAccess, blockSelector, saveLight, saveTicks, saveHeightmaps, preSnapshot), TaskFutures.VIRTUAL_THREAD_EXECUTOR)
                    .thenCompose(a -> a)
                    .thenAccept(future::complete)
                    .exceptionally(e -> {
                        LOGGER.info("Failed to convert world", e);
                        future.completeExceptionally(e);
                        return null;
                    });
            return future;
        }

        // Chunk is not already loaded

        if (!loadChunks) return CompletableFuture.completedFuture(null);

        // FULL required when saving light; FEATURES sufficient otherwise
        ChunkStatus status = saveLight ? ChunkStatus.FULL : ChunkStatus.FEATURES;
        serverLevel.moonrise$getChunkTaskScheduler().scheduleChunkLoad(chunkX, chunkZ, status, true, Priority.LOW, chunkAccess -> {
            NewChunkHolder chunkHolder2 = chunkHolderManager.getChunkHolder(chunkX, chunkZ);
            if (isChunkEmpty(chunkHolder2)) {
                future.complete(null);
                return;
            }

            ChunkEntitySlices entityChunk = chunkHolder2.getEntityChunk();

            CompletableFuture.supplyAsync(() -> convert(world, chunkAccess, entityChunk, worldAccess, blockSelector, saveLight, saveTicks, saveHeightmaps, preSnapshot), TaskFutures.VIRTUAL_THREAD_EXECUTOR)
                    .thenCompose(a -> a)
                    .thenAccept(future::complete)
                    .exceptionally(e -> {
                        LOGGER.info("Failed to convert world", e);
                        future.completeExceptionally(e);
                        return null;
                    });
        });

        return future;
    }

    public static CompletableFuture<@Nullable PolarChunk> convert(World world, ChunkAccess chunkAccess, @Nullable ChunkEntitySlices entityChunk, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean saveLight) {
        return convert(world, chunkAccess, entityChunk, worldAccess, blockSelector, saveLight, true, true, null);
    }

    public static CompletableFuture<@Nullable PolarChunk> convert(World world, ChunkAccess chunkAccess, @Nullable ChunkEntitySlices entityChunk, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean saveLight, boolean saveTicks, boolean saveHeightmaps) {
        return convert(world, chunkAccess, entityChunk, worldAccess, blockSelector, saveLight, saveTicks, saveHeightmaps, null);
    }

    private static CompletableFuture<@Nullable PolarChunk> convert(World world, ChunkAccess chunkAccess, @Nullable ChunkEntitySlices entityChunk, PolarWorldAccess worldAccess, BlockSelector blockSelector, boolean saveLight, boolean saveTicks, boolean saveHeightmaps, @Nullable Snapshot preSnapshot) {
        int chunkX = chunkAccess.locX;
        int chunkZ = chunkAccess.locZ;
        ServerLevel serverLevel = ((CraftWorld) world).getHandle();
        LevelLightEngine lightEngine = saveLight ? serverLevel.getLightEngine() : null;

        Registry<Biome> biomeRegistry = MinecraftServer.getServer().registryAccess().lookupOrThrow(Registries.BIOME);

        int sectionCount = chunkAccess.getSectionsCount();
        int minSection = chunkAccess.getMinSectionY();

        CompletableFuture<Snapshot> snapshotFuture = new CompletableFuture<>();
        Runnable snapshotTask = () -> {
            try {
                Snapshot snapshot = preSnapshot != null ? preSnapshot : snapshot(chunkAccess, serverLevel, blockSelector, saveTicks, saveHeightmaps);
                snapshotFuture.complete(snapshot);
            } catch (Exception e) {
                // the future is what the rest of the conversion waits on, so it has to be completed either way
                snapshotFuture.completeExceptionally(e);
            }
        };

        boolean needsRegionThread = FoliaUtil.isFolia()
                || (preSnapshot == null && !ShutdownExecutor.isRunning()
                && ((saveTicks && (chunkAccess.getBlockTicks().count() > 0 || chunkAccess.getFluidTicks().count() > 0))
                || hasMovingPiston(chunkAccess)));

        boolean ranInline = !needsRegionThread || Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ);
        if (ranInline) {
            snapshotTask.run();
        } else if (ShutdownExecutor.isRunning()) {
            ShutdownExecutor.execute(snapshotTask);
        } else {
            Bukkit.getRegionScheduler().execute(worldAccess.getPlugin(), world, chunkX, chunkZ, snapshotTask);
        }

        Function<Snapshot, PolarChunk> buildChunk = snapshot -> {
            PolarSection[] sections = new PolarSection[sectionCount];
            for (int i = 0; i < sectionCount; i++) {
                sections[i] = convertSection(chunkX, chunkZ, snapshot.blockStates()[i], snapshot.biomes()[i], biomeRegistry, blockSelector, minSection, i, lightEngine);
            }

            int[][] heightMaps = saveHeightmaps && blockSelector == BlockSelector.ALL
                    ? HeightmapUtil.unpackSnapshotHeightmaps(snapshot.rawHeightmaps(), chunkAccess.getHeight())
                    : new int[PolarChunk.MAX_HEIGHTMAPS][];
            worldAccess.saveHeightmaps(chunkAccess, heightMaps);

            List<net.minecraft.world.entity.Entity> allEntities = entityChunk == null ? List.of() : entityChunk.getAllEntities();
            List<org.bukkit.entity.Entity> newAllEntities = new ArrayList<>();
            for (net.minecraft.world.entity.Entity ent : allEntities) {
                if (blockSelector.test(ent.getBlockX(), ent.getBlockY(), ent.getBlockZ())) newAllEntities.add(ent.getBukkitEntity());
            }
            org.bukkit.entity.Entity[] entitiesArray = newAllEntities.toArray(new org.bukkit.entity.Entity[0]);

            ChunkAccess.PackedTicks packedTicks = snapshot.packedTicks();
            if (packedTicks != null && blockSelector != BlockSelector.ALL) {
                packedTicks = new ChunkAccess.PackedTicks(
                        packedTicks.blocks().stream().filter(t -> blockSelector.test(t.pos().getX(), t.pos().getY(), t.pos().getZ())).toList(),
                        packedTicks.fluids().stream().filter(t -> blockSelector.test(t.pos().getX(), t.pos().getY(), t.pos().getZ())).toList()
                );
            }

            byte[] userData;
            try (var writer = new MemorySegmentWriter(256)) {
                worldAccess.saveChunkData(chunkAccess, snapshot.blockEntities(), entitiesArray, packedTicks, writer);
                userData = writer.getWrittenBytes();
            }

            return new PolarChunk(
                    chunkX,
                    chunkZ,
                    sections,
                    snapshot.polarBlockEntities().toArray(new BlockEntity[0]),
                    heightMaps,
                    userData
            );
        };

        CompletableFuture<PolarChunk> result = ranInline && !TickThread.isTickThread()
                ? snapshotFuture.thenApply(buildChunk)
                : snapshotFuture.thenApplyAsync(buildChunk, TaskFutures.VIRTUAL_THREAD_EXECUTOR);
        return result.exceptionally(e -> {
            LOGGER.error("Failed to convert chunk", e);
            return null;
        });
    }

    /**
     * Reads a block entity out of a chunk that is being converted
     * <p>
     * While the server is stopping this goes straight to the chunk's own block entities. The captured block entities
     * that {@link LevelChunk#getBlockEntity} looks at first live in region data on Folia, which the thread stopping
     * the server cannot reach, and nothing is capturing block entities by then anyway
     */
    private static net.minecraft.world.level.block.entity.@Nullable BlockEntity getBlockEntity(ChunkAccess chunkAccess, BlockPos blockPos) {
        if (ShutdownExecutor.isRunning() && chunkAccess instanceof LevelChunk levelChunk) {
            return levelChunk.getBlockEntities().get(blockPos);
        }
        return chunkAccess.getBlockEntity(blockPos);
    }

    private static PolarSection convertSection(int chunkX, int chunkZ, @Nullable PalettedContainer<BlockState> states, @Nullable PalettedContainer<Holder<Biome>> biomes, Registry<Biome> biomeRegistry, BlockSelector blockSelector, int minSection, int sectionI, @Nullable LevelLightEngine lightEngine) {
        if (states == null || biomes == null) return createEmptySection(chunkX, chunkZ, minSection, sectionI, lightEngine);

        int blocksSize = states.data.storage().getSize();
        int biomesSize = biomes.data.storage().getSize();

        // blocks
        Map<BlockState, Integer> blockIds = new LinkedHashMap<>();
        int[] blockInts = new int[blocksSize];
        for (int index = 0; index < blocksSize; index++) {
            BlockState state = blockSelector.test(index, chunkX, chunkZ, minSection + sectionI)
                    ? states.get(index)
                    : Blocks.AIR.defaultBlockState();
            blockInts[index] = blockIds.computeIfAbsent(state, _ -> blockIds.size());
        }
        String[] blockPalette = new String[blockIds.size()];
        int p = 0;
        for (BlockState state : blockIds.keySet()) {
            blockPalette[p++] = BlockCodec.stringFromBlock(state);
        }
        long[] blockData = blockIds.size() == 1 ? null : PaletteUtil.pack(blockInts, Mth.ceillog2(blockIds.size()));

        // biomes
        Map<Holder<Biome>, Integer> biomeIds = new LinkedHashMap<>();
        int[] biomeInts = new int[biomesSize];
        for (int index = 0; index < biomesSize; index++) {
            Holder<Biome> biome = biomes.get(index);
            biomeInts[index] = biomeIds.computeIfAbsent(biome, _ -> biomeIds.size());
        }
        String[] biomePalette = new String[biomeIds.size()];
        p = 0;
        for (Holder<Biome> biome : biomeIds.keySet()) {
            biomePalette[p++] = biomeRegistry.getKey(biome.value()).toString();
        }
        long[] biomeData = biomeIds.size() == 1 ? null : PaletteUtil.pack(biomeInts, Mth.ceillog2(biomeIds.size()));

        PolarSection.LightContent blockLightContent = PolarSection.LightContent.MISSING;
        PolarSection.LightContent skyLightContent = PolarSection.LightContent.MISSING;
        SWMRNibbleArray blockLight = null;
        SWMRNibbleArray skyLight = null;

        if (lightEngine != null) {
            DataLayer skyLightArray = lightEngine.getLayerListener(LightLayer.SKY).getDataLayerData(SectionPos.of(chunkX, minSection + sectionI, chunkZ));
            DataLayer blockLightArray = lightEngine.getLayerListener(LightLayer.BLOCK).getDataLayerData(SectionPos.of(chunkX, minSection + sectionI, chunkZ));

            if (skyLightArray != null) {
                skyLightContent = LightUtil.getLightContent(skyLightArray);
                skyLight = LightUtil.getLightNibble(skyLightContent);
                if (skyLight == null) skyLight = new SWMRNibbleArray(skyLightArray.getData());
            }
            if (blockLightArray != null) {
                blockLightContent = LightUtil.getLightContent(blockLightArray);
                blockLight = LightUtil.getLightNibble(blockLightContent);
                if (blockLight == null) blockLight = new SWMRNibbleArray(blockLightArray.getData());
            }
        }

        return new PolarSection(
                blockPalette, blockData,
                biomePalette, biomeData,
                blockLightContent, blockLight,
                skyLightContent, skyLight
        );
    }

    public static boolean isChunkEmpty(NewChunkHolder chunkHolder) {
        ChunkAccess chunkAccess = chunkHolder.getCurrentChunk();
        ChunkEntitySlices entityChunk = chunkHolder.getEntityChunk();

        // if any entities that should be saved, return false
        if (entityChunk != null) {
            for (net.minecraft.world.entity.Entity nmsEntity : entityChunk.getAllEntities()) {
                if (!nmsEntity.shouldBeSaved()) continue;
                return false;
            }
        }

        // if any non-air sections, return false
        for (LevelChunkSection section : chunkAccess.getSections()) {
            if (section.hasOnlyAir()) continue;
            return false;
        }

        return true;
    }

    private static PolarSection createEmptySection(int chunkX, int chunkZ, int minSection, int sectionI, @Nullable LevelLightEngine lightEngine) {
        if (lightEngine == null) return new PolarSection();

        PolarSection.LightContent blockLightContent = PolarSection.LightContent.MISSING;
        PolarSection.LightContent skyLightContent = PolarSection.LightContent.MISSING;
        SWMRNibbleArray blockLight = null;
        SWMRNibbleArray skyLight = null;

        DataLayer skyLightArray = lightEngine.getLayerListener(LightLayer.SKY).getDataLayerData(SectionPos.of(chunkX, minSection + sectionI, chunkZ));
        DataLayer blockLightArray = lightEngine.getLayerListener(LightLayer.BLOCK).getDataLayerData(SectionPos.of(chunkX, minSection + sectionI, chunkZ));

        if (skyLightArray != null) {
            skyLightContent = LightUtil.getLightContent(skyLightArray);
            skyLight = LightUtil.getLightNibble(skyLightContent);
            if (skyLight == null) skyLight = new SWMRNibbleArray(skyLightArray.getData());
        }
        if (blockLightArray != null) {
            blockLightContent = LightUtil.getLightContent(blockLightArray);
            blockLight = LightUtil.getLightNibble(blockLightContent);
            if (blockLight == null) blockLight = new SWMRNibbleArray(blockLightArray.getData());
        }

        return new PolarSection(
                blockLightContent, blockLight,
                skyLightContent, skyLight
        );
    }

}
