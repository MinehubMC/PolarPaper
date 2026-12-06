package live.minehub.polarpaper.core.util;

import io.papermc.paper.configuration.Configurations;
import io.papermc.paper.configuration.PaperConfigurations;
import io.papermc.paper.configuration.WorldConfiguration;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;
import org.spongepowered.configurate.util.CheckedFunction;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;

/**
 * Makes polar worlds share one paper world config instead of loading one per world.
 * <br/><br/>
 * Paper loads the world config in the ServerLevel constructor (reads paper-world-defaults.yml, creates and reads a
 * paper-world.yml in the world folder, then maps it), which is most of the time spent creating a level.
 * There's no hook for it so the server's PaperConfigurations is swapped for one that returns a cached config
 * for polar worlds. Other worlds are unaffected.
 * <br/><br/>
 * While installed, polar worlds only use paper-world-defaults.yml (any paper-world.yml in a polar world's folder is
 * ignored). /paper reload reloads the shared config once (or clears it if no polar worlds are loaded).
 */
public final class SharedPaperWorldConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger(SharedPaperWorldConfig.class);
    private static final String WORLD_CONFIG_FILE_NAME = "paper-world.yml";

    private static @Nullable PaperConfigurations original;

    private SharedPaperWorldConfig() {
    }

    /**
     * @param isPolarWorld whether the world key (namespace:path) is a polar world (loading or loaded)
     * @return false if it couldn't be installed (e.g. unsupported fork or JVM disallowing final field mutation),
     *         in which case worlds load their config as usual
     */
    public static synchronized boolean install(Predicate<String> isPolarWorld) {
        if (original != null) return true;

        MinecraftServer server = MinecraftServer.getServer();
        PaperConfigurations current = server.paperConfigurations;
        if (current.getClass() != PaperConfigurations.class) {
            // forks with their own configurations class might have extra state
            LOGGER.warn("Not sharing the paper world config, unsupported configurations class {}", current.getClass().getName());
            return false;
        }

        try {
            Field globalFolderField = Configurations.class.getDeclaredField("globalFolder");
            globalFolderField.setAccessible(true);
            Path globalFolder = (Path) globalFolderField.get(current);

            setConfigurations(server, new SharingConfigurations(globalFolder, isPolarWorld));
            original = current;
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Not sharing the paper world config (not supported by this JVM/server: {})", e.getMessage());
            return false;
        }
    }

    public static synchronized void uninstall() {
        if (original == null) return;

        try {
            setConfigurations(MinecraftServer.getServer(), original);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Failed to restore the paper configurations", e);
        }
        original = null;
    }

    private static void setConfigurations(MinecraftServer server, PaperConfigurations configurations) throws ReflectiveOperationException {
        Field field = MinecraftServer.class.getDeclaredField("paperConfigurations");
        field.setAccessible(true);
        field.set(server, configurations);
    }

    private static final class SharingConfigurations extends PaperConfigurations {
        private final Predicate<String> isPolarWorld;
        private volatile @Nullable WorldConfiguration shared;
        private boolean reloading;
        private boolean reloadedShared;

        private SharingConfigurations(Path globalFolder, Predicate<String> isPolarWorld) {
            super(globalFolder);
            this.isPolarWorld = isPolarWorld;
        }

        @Override
        public WorldConfiguration createWorldConfig(ContextMap contextMap) {
            if (!isPolarWorld.test(contextMap.require(WORLD_KEY).toString())) return super.createWorldConfig(contextMap);

            WorldConfiguration config = shared;
            if (config != null) return config;

            synchronized (this) {
                config = shared;
                if (config != null) return config;

                config = createFromDefaults(contextMap);
                shared = config;
                return config;
            }
        }

        @Override
        public void reloadConfigs(MinecraftServer server) {
            synchronized (this) {
                reloading = true;
                reloadedShared = false;
                try {
                    super.reloadConfigs(server);
                    if (!reloadedShared) {
                        shared = null;
                    }
                } finally {
                    reloading = false;
                }
            }
        }

        @Override
        protected WorldConfiguration createWorldConfig(
                ContextMap contextMap,
                CheckedFunction<ConfigurationNode, WorldConfiguration, SerializationException> creator
        ) throws IOException {
            if (!reloading || !isPolarWorld.test(contextMap.require(WORLD_KEY).toString())) {
                return super.createWorldConfig(contextMap, creator);
            }

            if (reloadedShared && shared != null) {
                return shared;
            }

            reloadedShared = true;
            WorldConfiguration reloaded = createFromDefaults(contextMap, creator);
            shared = reloaded;
            return reloaded;
        }

        private WorldConfiguration createFromDefaults(ContextMap original) {
            Path tempDir = createTempDir();
            try {
                return super.createWorldConfig(syntheticContext(original, tempDir));
            } finally {
                deleteTempDir(tempDir);
            }
        }

        private WorldConfiguration createFromDefaults(
                ContextMap original,
                CheckedFunction<ConfigurationNode, WorldConfiguration, SerializationException> creator
        ) throws IOException {
            Path tempDir = Files.createTempDirectory("polarpaper-world-config-");
            try {
                return super.createWorldConfig(syntheticContext(original, tempDir), creator);
            } finally {
                deleteTempDir(tempDir);
            }
        }

        private static ContextMap syntheticContext(ContextMap original, Path tempDir) {
            ContextMap.Builder builder = ContextMap.builder()
                    .put(WORLD_DIRECTORY, tempDir)
                    .put(WORLD_KEY, original.require(WORLD_KEY))
                    .put(SPIGOT_WORLD_CONFIG_CONTEXT_KEY, SPIGOT_WORLD_DEFAULTS)
                    .put(REGISTRY_ACCESS, original.require(REGISTRY_ACCESS));
            if (original.has(GAME_RULES)) {
                builder.put(GAME_RULES, original.require(GAME_RULES));
            }
            return builder.build();
        }

        private static Path createTempDir() {
            try {
                return Files.createTempDirectory("polarpaper-world-config-");
            } catch (IOException e) {
                throw new RuntimeException("Could not create temporary directory for shared paper world config", e);
            }
        }

        private static void deleteTempDir(Path tempDir) {
            try {
                Files.deleteIfExists(tempDir.resolve(WORLD_CONFIG_FILE_NAME));
                Files.deleteIfExists(tempDir);
            } catch (IOException _) {
            }
        }
    }
}
