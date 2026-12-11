package live.minehub.polarpaper.core.util;

import live.minehub.polarpaper.core.world.PolarChunk;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;
import java.util.function.Predicate;

public final class HeightmapUtil {
    public static final Set<Heightmap.Types> FULL_TYPES = ChunkStatus.FULL.heightmapsAfter();

    private static final Heightmap.Types[] FULL_TYPES_ARRAY = FULL_TYPES.toArray(Heightmap.Types[]::new);

    private HeightmapUtil() {
    }

    /**
     * Maps a vanilla {@link Heightmap.Types} to its Polar heightmap bit index (0..5).
     */
    public static int toPolarIndex(Heightmap.Types type) {
        return switch (type) {
            case MOTION_BLOCKING -> 0;
            case MOTION_BLOCKING_NO_LEAVES -> 1;
            case OCEAN_FLOOR -> 2;
            case OCEAN_FLOOR_WG -> 3;
            case WORLD_SURFACE -> 4;
            case WORLD_SURFACE_WG -> 5;
        };
    }

    /**
     * Snapshots the packed raw heightmap data for all primed {@link #FULL_TYPES} on the chunk.
     * Cheap enough to run on the tick/region thread during chunk snapshotting.
     */
    public static long[] @Nullable [] snapshotRawHeightmaps(ChunkAccess chunk) {
        long[][] raw = new long[PolarChunk.MAX_HEIGHTMAPS][];
        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            if (chunk.hasPrimedHeightmap(type)) {
                raw[toPolarIndex(type)] = chunk.getOrCreateHeightmapUnprimed(type).getRawData().clone();
            }
        }
        return raw;
    }

    /**
     * Unpacks snapshotted raw heightmaps into Polar's {@code int[32][]} representation.
     */
    public static int[] @Nullable [] unpackSnapshotHeightmaps(long[] @Nullable [] rawHeightmaps, int chunkHeight) {
        int[][] heightmaps = new int[PolarChunk.MAX_HEIGHTMAPS][];
        if (rawHeightmaps == null) return heightmaps;

        int bitsPerEntry = Mth.ceillog2(chunkHeight + 1);
        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            int idx = toPolarIndex(type);
            long[] packed = rawHeightmaps[idx];
            if (packed == null || packed.length == 0) continue;

            int[] values = new int[PolarChunk.HEIGHTMAP_SIZE];
            PaletteUtil.unpack(values, packed, bitsPerEntry);
            heightmaps[idx] = values;
        }
        return heightmaps;
    }

    /**
     * Applies raw packed heightmaps read from a Polar stream directly to the chunk,
     * falling back to fast priming only for any missing or mismatched {@link #FULL_TYPES}.
     */
    public static void applyRawHeightmaps(ChunkAccess chunk, long[] @Nullable [] rawHeightmaps) {
        int expectedLength = PaletteUtil.packedLength(PolarChunk.HEIGHTMAP_SIZE, Mth.ceillog2(chunk.getHeight() + 1));
        EnumSet<Heightmap.Types> missing = null;

        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            int idx = toPolarIndex(type);
            long[] data = rawHeightmaps != null && idx < rawHeightmaps.length ? rawHeightmaps[idx] : null;
            if (data != null && data.length == expectedLength) {
                chunk.setHeightmap(type, data);
            } else {
                if (missing == null) missing = EnumSet.noneOf(Heightmap.Types.class);
                missing.add(type);
            }
        }

        if (missing != null) {
            primeHeightmaps(chunk, missing);
        }
    }

    /**
     * Applies unpacked heightmaps from a {@link PolarChunk} to the chunk,
     * falling back to fast priming only for any missing {@link #FULL_TYPES}.
     */
    public static void applyHeightmaps(ChunkAccess chunk, int[] @Nullable [] heightmaps) {
        int bitsPerEntry = Mth.ceillog2(chunk.getHeight() + 1);
        EnumSet<Heightmap.Types> missing = null;

        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            int idx = toPolarIndex(type);
            int[] values = heightmaps != null && idx < heightmaps.length ? heightmaps[idx] : null;
            if (values != null && values.length == PolarChunk.HEIGHTMAP_SIZE) {
                chunk.setHeightmap(type, PaletteUtil.pack(values, bitsPerEntry));
            } else {
                if (missing == null) missing = EnumSet.noneOf(Heightmap.Types.class);
                missing.add(type);
            }
        }

        if (missing != null) {
            primeHeightmaps(chunk, missing);
        }
    }

    /**
     * Ensures all {@link #FULL_TYPES} heightmaps are primed on the chunk.
     * Fast no-op when they were already loaded or primed off-thread.
     */
    public static void ensurePrimed(ChunkAccess chunk) {
        EnumSet<Heightmap.Types> missing = null;
        for (Heightmap.Types type : FULL_TYPES_ARRAY) {
            if (!chunk.hasPrimedHeightmap(type)) {
                if (missing == null) missing = EnumSet.noneOf(Heightmap.Types.class);
                missing.add(type);
            }
        }
        if (missing != null) {
            primeHeightmaps(chunk, missing);
        }
    }

    /**
     * Section-aware heightmap priming that skips all-air sections and accesses {@link LevelChunkSection}
     * directly instead of calling {@code chunk.getBlockState(BlockPos)} for every air block.
     */
    @SuppressWarnings("unchecked")
    public static void primeHeightmaps(ChunkAccess chunk, Set<Heightmap.Types> types) {
        if (types.isEmpty()) return;

        int count = types.size();
        Heightmap.Types[] typeArr = new Heightmap.Types[count];
        Predicate<BlockState>[] predicates = new Predicate[count];
        int[][] results = new int[count][PolarChunk.HEIGHTMAP_SIZE];

        int idx = 0;
        for (Heightmap.Types type : types) {
            typeArr[idx] = type;
            predicates[idx] = type.isOpaque();
            idx++;
        }

        byte[] remaining = new byte[PolarChunk.HEIGHTMAP_SIZE];
        Arrays.fill(remaining, (byte) ((1 << count) - 1));
        int remainingCols = PolarChunk.HEIGHTMAP_SIZE;

        LevelChunkSection[] sections = chunk.getSections();
        for (int s = sections.length - 1; s >= 0 && remainingCols > 0; s--) {
            LevelChunkSection section = sections[s];
            if (section == null || section.hasOnlyAir()) continue;

            int relBaseY = s << 4;
            for (int z = 0; z < 16 && remainingCols > 0; z++) {
                int zOffset = z << 4;
                for (int x = 0; x < 16; x++) {
                    int col = x | zOffset;
                    int mask = remaining[col] & 0xFF;
                    if (mask == 0) continue;

                    for (int ly = 15; ly >= 0; ly--) {
                        BlockState state = section.getBlockState(x, ly, z);
                        if (state.getBlock() == Blocks.AIR) continue;

                        for (int t = 0; t < count; t++) {
                            int bit = 1 << t;
                            if ((mask & bit) != 0 && predicates[t].test(state)) {
                                results[t][col] = relBaseY + ly + 1;
                                mask &= ~bit;
                            }
                        }

                        if (mask == 0) {
                            remainingCols--;
                            break;
                        }
                    }

                    remaining[col] = (byte) mask;
                }
            }
        }

        int bitsPerEntry = Mth.ceillog2(chunk.getHeight() + 1);
        for (int t = 0; t < count; t++) {
            chunk.setHeightmap(typeArr[t], PaletteUtil.pack(results[t], bitsPerEntry));
        }
    }
}
