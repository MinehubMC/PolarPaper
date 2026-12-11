package live.minehub.polarpaper.core.util;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.WorldUtil;
import ca.spottedleaf.moonrise.patches.chunk_system.level.poi.PoiChunk;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class PoiUtil {
    private static final int SECTION_BLOCKS = 16 * 16 * 16;

    private PoiUtil() {
    }

    /**
     * Scans a chunk's sections and builds a {@link PoiChunk} without touching {@link PoiManager} state,
     * so it is safe to run off the tick/region thread before inserting the chunk.
     * <p>
     * If any POIs are found, the returned {@link PoiChunk} has {@code loaded = false} and must have
     * {@link PoiChunk#load()} called on the owning tick/region thread after attaching it to the holder.
     * If no POIs are found, returns an already-loaded {@link PoiChunk#empty}.
     */
    @SuppressWarnings("unchecked")
    public static PoiChunk buildPoiChunk(ServerLevel level, ChunkAccess chunk) {
        int chunkX = chunk.locX;
        int chunkZ = chunk.locZ;
        int minSection = WorldUtil.getMinSection(level);
        int maxSection = WorldUtil.getMaxSection(level);

        LevelChunkSection[] chunkSections = chunk.getSections();
        PoiSection[] poiSections = null;
        PoiManager poiManager = level.getPoiManager();
        int[] unpackedIndices = null;

        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;

        for (int s = 0; s < chunkSections.length; s++) {
            LevelChunkSection section = chunkSections[s];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }

            int sectionY = minSection + s;
            int baseY = sectionY << 4;
            PalettedContainer.Data<BlockState> data = section.getStates().data;
            Palette<BlockState> palette = data.palette();

            List<PoiRecord.Packed> records = null;

            if (!(palette instanceof GlobalPalette)) {
                int paletteSize = palette.getSize();
                @Nullable Holder<PoiType>[] poiByPaletteId = null;
                for (int i = 0; i < paletteSize; i++) {
                    Optional<Holder<PoiType>> poi = PoiTypes.forState(palette.valueFor(i));
                    if (poi.isPresent()) {
                        if (poiByPaletteId == null) poiByPaletteId = new Holder[paletteSize];
                        poiByPaletteId[i] = poi.get();
                    }
                }
                if (poiByPaletteId == null) continue;

                if (paletteSize == 1) {
                    Holder<PoiType> holder = poiByPaletteId[0];
                    int maxTickets = holder.value().maxTickets();
                    records = new ArrayList<>(SECTION_BLOCKS);
                    for (int ly = 0; ly < 16; ly++) {
                        int worldY = baseY + ly;
                        for (int lz = 0; lz < 16; lz++) {
                            int worldZ = baseZ + lz;
                            for (int lx = 0; lx < 16; lx++) {
                                records.add(new PoiRecord.Packed(new BlockPos(baseX + lx, worldY, worldZ), holder, maxTickets));
                            }
                        }
                    }
                } else {
                    if (unpackedIndices == null) unpackedIndices = new int[SECTION_BLOCKS];
                    data.storage().unpack(unpackedIndices);
                    for (int idx = 0; idx < SECTION_BLOCKS; idx++) {
                        Holder<PoiType> holder = poiByPaletteId[unpackedIndices[idx]];
                        if (holder == null) continue;
                        if (records == null) records = new ArrayList<>();
                        // Strategy.getIndex(x, y, z) = (y << 4 | z) << 4 | x
                        int lx = idx & 15;
                        int lz = (idx >> 4) & 15;
                        int ly = (idx >> 8) & 15;
                        records.add(new PoiRecord.Packed(
                                new BlockPos(baseX + lx, baseY + ly, baseZ + lz),
                                holder,
                                holder.value().maxTickets()
                        ));
                    }
                }
            } else if (section.maybeHas(PoiTypes::hasPoi)) {
                for (int ly = 0; ly < 16; ly++) {
                    int worldY = baseY + ly;
                    for (int lz = 0; lz < 16; lz++) {
                        int worldZ = baseZ + lz;
                        for (int lx = 0; lx < 16; lx++) {
                            BlockState state = section.getBlockState(lx, ly, lz);
                            if (state.getBlock() == Blocks.AIR) continue;

                            Optional<Holder<PoiType>> poiType = PoiTypes.forState(state);
                            if (poiType.isPresent()) {
                                if (records == null) records = new ArrayList<>();
                                Holder<PoiType> holder = poiType.get();
                                records.add(new PoiRecord.Packed(
                                        new BlockPos(baseX + lx, worldY, worldZ),
                                        holder,
                                        holder.value().maxTickets()
                                ));
                            }
                        }
                    }
                }
            }

            if (records != null) {
                if (poiSections == null) {
                    poiSections = new PoiSection[maxSection - minSection + 1];
                }
                long sectionKey = CoordinateUtils.getChunkSectionKey(chunkX, sectionY, chunkZ);
                poiSections[s] = new PoiSection.Packed(true, records).unpack(() -> poiManager.setDirty(sectionKey));
            }
        }

        if (poiSections == null) {
            return PoiChunk.empty(level, chunkX, chunkZ);
        }
        return new PoiChunk(level, chunkX, chunkZ, minSection, maxSection, poiSections);
    }
}
