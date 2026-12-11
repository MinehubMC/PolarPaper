package live.minehub.polarpaper.nms;

import live.minehub.polarpaper.Polar;
import live.minehub.polarpaper.PolarPaper;
import live.minehub.polarpaper.core.NmsCompat;
import live.minehub.polarpaper.core.SharedWorldConfig;
import live.minehub.polarpaper.core.WorldUnloader;
import live.minehub.polarpaper.core.generator.PolarGenerator;
import live.minehub.polarpaper.core.userdata.EntitySerializer;
import live.minehub.polarpaper.core.util.FoliaUtil;
import live.minehub.polarpaper.util.EntitiesWorldAccess;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.util.Versioning;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

public class VersionUtil {
    private VersionUtil() {
    }

    public static CompletableFuture<@Nullable World> createNoSaveLevel(WorldCreator creator, Location spawnPos, Difficulty difficulty, Map<String, Object> gamerules, long time) {
        Polar.setLoading(creator.key(), true);
        Plugin plugin = PolarPaper.getPlugin();
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11" -> new live.minehub.polarpaper.paper_1_21_11.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
            case "26.1", "26.1.1", "26.1.2", "26.2" -> new live.minehub.polarpaper.paper_26_2.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
            case "26.3" -> new live.minehub.polarpaper.paper_26_3.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
            default -> new live.minehub.polarpaper.paper_26_4.NoSaveLevelCreatorImpl().createLevel(plugin, creator, spawnPos, difficulty, gamerules, time);
        };
    }

    public static SharedWorldConfig getSharedWorldConfig() {
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11" -> new live.minehub.polarpaper.paper_1_21_11.SharedWorldConfigImpl();
            case "26.1", "26.1.1", "26.1.2", "26.2", "26.3" -> new live.minehub.polarpaper.paper_26_3.SharedWorldConfigImpl();
            default -> new live.minehub.polarpaper.paper_26_4.SharedWorldConfigImpl();
        };
    }

    public static EntitiesWorldAccess getPolarFeaturesWorldAccess() {
        return new EntitiesWorldAccess(PolarPaper.getPlugin(), getEntitySerializer());
    }

    public static EntitySerializer getEntitySerializer() {
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11", "26.1", "26.1.1", "26.1.2" -> new live.minehub.polarpaper.paper_26_1.EntitySerializerImpl();
            case "26.2", "26.3" -> new live.minehub.polarpaper.paper_26_3.EntitySerializerImpl();
            default -> new live.minehub.polarpaper.paper_26_4.EntitySerializerImpl();
        };
    }

    public static NmsCompat getNmsCompat() {
        String version = Versioning.getCurrentApiVersion();
        return switch (version) {
            case "1.21.11", "26.1", "26.1.1", "26.1.2", "26.2", "26.3" -> new live.minehub.polarpaper.paper_26_3.NmsCompatImpl();
            default -> new live.minehub.polarpaper.paper_26_4.NmsCompatImpl();
        };
    }

    public static WorldUnloader getWorldUnloader() {
        WorldUnloader unloader = FoliaUtil.isCanvas()
                ? new live.minehub.polarpaper.canvas_26_2.WorldUnloaderImpl()
                : new live.minehub.polarpaper.paper_26_3.WorldUnloaderImpl();
        return (plugin, world) -> {
            Path worldFolder = PolarGenerator.fromWorld(world) != null ? world.getWorldFolder().toPath() : null;
            return unloader.unloadWorld(plugin, world).thenApply(success -> {
                if (success && worldFolder != null) deleteFolder(worldFolder);
                return success;
            });
        };
    }

    private static void deleteFolder(Path folder) {
        if (!Files.exists(folder)) return;
        try (Stream<Path> paths = Files.walk(folder)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    WorldUnloader.LOGGER.warn("Failed to delete {}", path, e);
                }
            });
        } catch (IOException e) {
            WorldUnloader.LOGGER.warn("Failed to delete world folder {}", folder, e);
        }
    }

}
