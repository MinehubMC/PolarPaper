package live.minehub.polarpaper.core;

/**
 * Holds the {@link NmsCompat} for the running server, set once when the plugin enables
 */
public final class NmsCompats {
    private static volatile NmsCompat instance;

    private NmsCompats() {
    }

    public static void install(NmsCompat nmsCompat) {
        instance = nmsCompat;
    }

    public static NmsCompat get() {
        NmsCompat nmsCompat = instance;
        if (nmsCompat == null) throw new IllegalStateException("NmsCompat is not installed, PolarPaper isn't enabled");
        return nmsCompat;
    }
}
