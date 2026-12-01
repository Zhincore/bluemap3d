package dev.duzo.bluemap3d.immersive;

import net.minecraftforge.common.ForgeConfigSpec;

/** Server config of the Immersive Engineering addon. */
public final class ImmersiveConfig {

    public static final ForgeConfigSpec SPEC;

    public static final ForgeConfigSpec.BooleanValue WIRES;

    public static final ForgeConfigSpec.DoubleValue MIN_DIAMETER;

    public static final ForgeConfigSpec.IntValue MAX_SEGMENTS;

    public static final ForgeConfigSpec.IntValue RESCAN_TICKS;

    public static final ForgeConfigSpec.IntValue MAX_WIRES;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        builder.comment("Immersive Engineering wires are neither blocks nor entities, so the map has",
                        "nothing to draw for them. This draws each one as a sagging cable.")
                .push("wires");
        WIRES = builder.comment("Draw wires.")
                .define("enabled", true);
        MIN_DIAMETER = builder.comment("Thinnest a cable is drawn, in blocks. Immersive Engineering's own wires are",
                        "0.03 to 0.06 blocks thick, which disappears on a map seen from above.",
                        "Higher = easier to see from far away, less true to the game.")
                .defineInRange("minDiameter", 0.0625, 0.01, 1.0);
        MAX_SEGMENTS = builder.comment("Most straight pieces one cable's curve is drawn with. Short cables use fewer.",
                        "Higher = smoother sag, more geometry.")
                .defineInRange("maxSegments", 12, 1, 16);
        RESCAN_TICKS = builder.comment("How often, in ticks, the wire network is checked for added or removed wires.",
                        "Only the chunks whose wires changed are rebuilt.")
                .defineInRange("rescanTicks", 40, 1, 6000);
        MAX_WIRES = builder.comment("Most wires drawn per dimension; the rest are left out, with a warning in the log.")
                .defineInRange("maxWires", 20000, 0, 1_000_000);
        builder.pop();

        SPEC = builder.build();
    }

    private ImmersiveConfig() {
    }
}
