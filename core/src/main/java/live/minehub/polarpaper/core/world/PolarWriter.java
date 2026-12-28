package live.minehub.polarpaper.core.world;

import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import dev.hallock.zstd.Zstd;
import live.minehub.polarpaper.core.config.Config;
import live.minehub.polarpaper.core.source.PolarSource;
import live.minehub.polarpaper.core.util.*;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector2i;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public class PolarWriter {

    private static final int CONVERSIONS_IN_FLIGHT = 64;
    private static final int[][] SELF_AND_NEIGHBORS = {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private PolarWriter() {
    }

    /**
     * The format version this server writes. Servers before 26.4 have no biomes per block to store, so they stay on
     * version 7, which older versions of Polar can still read
     */
    public static short version() {
        return PolarSection.biomeEntryCount() == PaletteUtil.BIOME_BLOCKS
                ? PolarConstants.VERSION_BLOCK_BIOMES
                : PolarConstants.VERSION_BLOCK_BIOMES - 1;
    }

    public static void write(PolarSource source, PolarWorld world, Config config) {
        write(source, world, PolarDataConverter.DEFAULT, config.compression(), config.compressionLevel());
    }

    public static void write(PolarSource source, PolarWorld world) {
        write(source, world, PolarDataConverter.DEFAULT, PolarConstants.DEFAULT_COMPRESSION, PolarConstants.DEFAULT_COMPRESSION_LEVEL);
    }

    public static void write(PolarSource source, PolarWorld world, PolarDataConverter dataConverter,
                             PolarWorld.CompressionType compression, int compressionLevel) {
        write(source, world.minSection(), world.maxSection(), world.userData(), world.chunks(),
                dataConverter, compression, compressionLevel);
    }

    /**
     * Converts and writes a world one chunk at a time with the default config
     */
    public static CompletableFuture<Void> convertAndWrite(PolarSource source, World world, PolarWorldAccess worldAccess) {
        return convertAndWrite(source, world, worldAccess, Config.Builder.defaults().build(), BlockSelector.ALL, List.of(), false, new byte[0]);
    }

    /**
     * Converts and writes a world one chunk at a time
     */
    public static CompletableFuture<Void> convertAndWrite(PolarSource source, World world, PolarWorldAccess worldAccess, Config config) {
        return convertAndWrite(source, world, worldAccess, config, BlockSelector.ALL, List.of(), false, new byte[0]);
    }

    /**
     * Converts and writes a world one chunk at a time
     * @param loadChunks Whether to allow loading chunks, otherwise unloaded chunks will be ignored
     */
    public static CompletableFuture<Void> convertAndWrite(PolarSource source, World world,
                                                          PolarWorldAccess worldAccess, Config config, BlockSelector selector,
                                                          Collection<PolarChunk> chunks, boolean loadChunks, byte[] userData) {
        boolean saveLight = config.saveLight();
        boolean saveTicks = config.saveTicks();
        boolean saveHeightmaps = config.saveHeightmaps();
        PolarWorld.CompressionType compression = config.compression();
        int compressionLevel = config.compressionLevel();

        return CompletableFuture.runAsync(() -> {
            Set<Vector2i> positions = new HashSet<>();
            for (PolarChunk chunk : chunks) {
                if (selector.testChunk(chunk.x(), chunk.z())) positions.add(new Vector2i(chunk.x(), chunk.z()));
            }
            selector.forEachChunk(pos -> positions.add(new Vector2i(pos)));

            ServerLevel serverLevel = ((CraftWorld) world).getHandle();
            ChunkHolderManager manager = serverLevel.moonrise$getChunkTaskScheduler().chunkHolderManager;
            for (NewChunkHolder holder : manager.getChunkHolders()) {
                if (selector.testChunk(holder.chunkX, holder.chunkZ)) positions.add(new Vector2i(holder.chunkX, holder.chunkZ));
            }

            // On Paper, snapshot all ticking chunks and their neighbors in a single tick so they can be converted async
            boolean preSnapshotted = saveTicks && !FoliaUtil.isFolia() && !ShutdownExecutor.isRunning();
            Map<Long, PolarChunk.Snapshot> snapshots = preSnapshotted
                    ? snapshotTickingChunks(worldAccess.getPlugin(), serverLevel, positions, selector, saveHeightmaps)
                    : Map.of();

            Iterable<@Nullable PolarChunk> chunkIterator = () -> new Iterator<>() {
                private final Iterator<Vector2i> iterator = positions.iterator();
                private final ArrayDeque<CompletableFuture<@Nullable PolarChunk>> inFlight = new ArrayDeque<>();

                private void fill() {
                    while (inFlight.size() < CONVERSIONS_IN_FLIGHT && iterator.hasNext()) {
                        Vector2i pos = iterator.next();
                        PolarChunk.Snapshot snapshot = snapshots.get(CoordConversion.chunkIndex(pos.x, pos.y));
                        boolean chunkSaveTicks = saveTicks && (!preSnapshotted || loadChunks || snapshot != null);
                        inFlight.add(PolarChunk.convert(world, pos.x, pos.y, worldAccess, selector, saveLight, chunkSaveTicks, saveHeightmaps, loadChunks, snapshot));
                    }
                }

                @Override
                public boolean hasNext() {
                    fill();
                    return !inFlight.isEmpty();
                }

                @Override
                public @Nullable PolarChunk next() {
                    fill();
                    CompletableFuture<@Nullable PolarChunk> next = inFlight.poll();
                    if (next == null) throw new NoSuchElementException();
                    return next.join();
                }
            };

            write(source, (byte) CoordConversion.sectionIndex(world.getMinHeight()),
                    (byte) CoordConversion.sectionIndex(world.getMaxHeight() - 1), userData, chunkIterator,
                    PolarDataConverter.DEFAULT, compression, compressionLevel);
        }, TaskFutures.VIRTUAL_THREAD_EXECUTOR);
    }

    private static Map<Long, PolarChunk.Snapshot> snapshotTickingChunks(Plugin plugin, ServerLevel level, Set<Vector2i> positions, BlockSelector selector, boolean saveHeightmaps) {
        return TaskFutures.runGlobal(plugin, () -> {
            ChunkHolderManager manager = level.moonrise$getChunkTaskScheduler().chunkHolderManager;
            Map<Long, PolarChunk.Snapshot> snapshots = new HashMap<>();
            for (Vector2i pos : positions) {
                ChunkAccess chunk = getLoadedChunk(manager, pos.x, pos.y);
                if (chunk == null || (chunk.getBlockTicks().count() == 0 && chunk.getFluidTicks().count() == 0 && !PolarChunk.hasMovingPiston(chunk))) continue;

                // Snapshot this chunk and its cardinal neighbors on the same tick so chunk-border redstone stays consistent
                for (int[] d : SELF_AND_NEIGHBORS) {
                    int cx = pos.x + d[0], cz = pos.y + d[1];
                    snapshots.computeIfAbsent(CoordConversion.chunkIndex(cx, cz), _ -> {
                        ChunkAccess c = getLoadedChunk(manager, cx, cz);
                        return c == null ? null : PolarChunk.snapshot(c, level, selector, true, saveHeightmaps);
                    });
                }
            }
            return snapshots;
        }).join();
    }

    private static @Nullable ChunkAccess getLoadedChunk(ChunkHolderManager manager, int x, int z) {
        NewChunkHolder holder = manager.getChunkHolder(x, z);
        return holder == null ? null : holder.getCurrentChunk();
    }

    private static void write(PolarSource source, byte minSection, byte maxSection, byte[] userData,
            Iterable<@Nullable PolarChunk> chunks, PolarDataConverter dataConverter,
            PolarWorld.CompressionType compression, int compressionLevel) {
        try {
            var body = Files.createTempFile("polar-chunks-", ".tmp");
            try {
                long chunkBytes = 0;
                int chunkCount = 0;
                int sectionCount = maxSection - minSection + 1;
                byte[] copyBuffer = new byte[16384];
                try (var spool = new BufferedOutputStream(Files.newOutputStream(body), 65536);
                     var writer = new MemorySegmentWriter(32768)) {
                    for (PolarChunk chunk : chunks) {
                        if (chunk == null) continue;
                        // An all-air chunk can still hold entities or chunk data (an armor stand in the air), keep it
                        if (chunk.isEmpty() && chunk.blockEntities().length == 0 && chunk.userData().length == 0) continue;
                        writer.setWriteIndex(0);
                        writeChunk(writer, chunk, sectionCount);
                        chunkBytes += writer.getWriteIndex();
                        if (chunkBytes > Integer.MAX_VALUE) {
                            throw new IllegalArgumentException("Polar body exceeds the format's maximum supported size");
                        }
                        writer.writeTo(spool, copyBuffer);
                        chunkCount++;
                    }
                }
                try (var prefix = new MemorySegmentWriter(256); var header = new MemorySegmentWriter(17)) {
                    prefix.writeByte(minSection);
                    prefix.writeByte(maxSection);
                    prefix.writeByteArray(userData);
                    prefix.writeVarInt(chunkCount);
                    long contentSize = chunkBytes + prefix.getWriteIndex();
                    if (contentSize > Integer.MAX_VALUE) {
                        throw new IllegalArgumentException("Polar body exceeds the format's maximum supported size");
                    }
                    header.writeInt(PolarConstants.POLAR_MAGIC);
                    header.writeShort(version());
                    header.writeVarInt(dataConverter.dataVersion());
                    header.writeByte((byte) compression.ordinal());
                    header.writeVarInt((int) contentSize);
                    byte[] headerBytes = header.getWrittenBytes();
                    byte[] prefixBytes = prefix.getWrittenBytes();
                    source.save(output -> {
                        output.write(headerBytes);
                        switch (compression) {
                            case NONE -> copyBody(output, prefixBytes, body);
                            case ZSTD -> {
                                try (var compressed = Zstd.zstd().createCompressorOutputStream(new OutputStream() {
                                    @Override
                                    public void write(int value) throws IOException {
                                        output.write(value);
                                    }

                                    @Override
                                    public void write(byte[] bytes, int offset, int length) throws IOException {
                                        output.write(bytes, offset, length);
                                    }

                                    @Override
                                    public void flush() throws IOException {
                                        output.flush();
                                    }
                                }, compressionLevel)) {
                                    copyBody(compressed, prefixBytes, body);
                                }
                            }
                        }
                    });
                }
            } finally {
                Files.deleteIfExists(body);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void copyBody(OutputStream output, byte[] prefix, Path payload) throws IOException {
        output.write(prefix);
        try (var input = Files.newInputStream(payload)) {
            input.transferTo(output);
        }
    }

    private static void writeChunk(MemorySegmentWriter writer, PolarChunk chunk, int sectionCount) {
        writer.writeVarInt(chunk.x());
        writer.writeVarInt(chunk.z());

        if (sectionCount != chunk.sections().length) {
            throw new IllegalArgumentException("Section count and chunk section length mismatch");
        }

        for (var section : chunk.sections()) {
            writeSection(writer, section);
        }

        writer.writeVarInt(chunk.blockEntities().length);
        for (var blockEntity : chunk.blockEntities()) {
            writeBlockEntity(writer, blockEntity);
        }

        {
            int heightmapBits = 0;
            for (int i = 0; i < PolarChunk.MAX_HEIGHTMAPS; i++) {
                if (chunk.heightmap(i) != null)
                    heightmapBits |= 1 << i;
            }
            writer.writeInt(heightmapBits);

            int bitsPerEntry = PaletteUtil.bitsToRepresent(sectionCount * PolarConstants.CHUNK_SECTION_SIZE);
            for (int i = 0; i < PolarChunk.MAX_HEIGHTMAPS; i++) {
                var heightmap = chunk.heightmap(i);
                if (heightmap == null) continue;
                if (heightmap.length == 0) writer.writeLongArray(new long[0]);
                else writer.writeLongArray(PaletteUtil.pack(heightmap, bitsPerEntry));
            }
        }

        writer.writeByteArray(chunk.userData());
    }

    public static void writeBlockEntity(MemorySegmentWriter writer, PolarChunk.BlockEntity blockEntity) {
        writer.writeInt(blockEntity.index());
        writer.writeByte((byte) (blockEntity.id() == null ? 0 : 1));
        if (blockEntity.id() != null) {
            writer.writeString(blockEntity.id());
        }

        writer.writeByte((byte) (blockEntity.data() == null ? 0 : 1));
        if (blockEntity.data() != null) {
            try {
                NbtIo.writeAnyTag(blockEntity.data(), writer);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static void writeSection(MemorySegmentWriter writer, PolarSection section) {
        boolean empty = section.empty();
        writer.writeByte((byte) (empty ? 1 : 0));
        if (empty) return;

        // Blocks
        var blockPalette = section.blockPalette();
        writer.writeStringArray(blockPalette);
        if (blockPalette.length > 1) {
            var blockData = section.blockData();
            writer.writeLongArray(blockData);
        }

        // Biomes
        var biomePalette = section.biomePalette();
        writer.writeStringArray(biomePalette);
        if (biomePalette.length > 1) {
            // The section may come from a file with the other resolution, the version only allows one
            var biomeData = PaletteUtil.resizeBiomes(section.biomeData(), biomePalette.length, PolarSection.biomeEntryCount());
            writer.writeLongArray(biomeData);
        }

        // Light
        writer.writeByte((byte) section.blockLightContent().ordinal());
        if (section.blockLightContent() == PolarSection.LightContent.PRESENT) writer.write(section.blockLight().toVanillaNibble().getData());
        writer.writeByte((byte) section.skyLightContent().ordinal());
        if (section.skyLightContent() == PolarSection.LightContent.PRESENT) writer.write(section.skyLight().toVanillaNibble().getData());
    }

}
