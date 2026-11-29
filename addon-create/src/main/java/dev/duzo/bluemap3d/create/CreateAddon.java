package dev.duzo.bluemap3d.create;

import dev.duzo.bluemap3d.api.BlueMap3D;
import dev.duzo.bluemap3d.create.copycat.CopycatAppearances;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/**
 * Registers this addon's providers and its own config. See {@link ContraptionProvider},
 * {@link CurvedTrackProvider}, {@link BearingProvider} and {@link StationFlagProvider}.
 *
 * <p>Also registers the {@link CopycatAppearances} resolver. That lives in the addon rather
 * than in core because copycats are Create's, and it serves every provider that meshes
 * blocks - including BlueMap: Sable's ships, which is why a ship's copycats only get their
 * skins on a server that has this addon too.
 */
@Mod(CreateAddon.MOD_ID)
public final class CreateAddon {

    public static final String MOD_ID = "bluemap3d_create";

    // BearingProvider needs to know which chunks are loaded without scanning the level for
    // them - see ChunkTracker and BearingProvider's own class header - so both it and the
    // provider that reads it are kept as fields rather than built inline below.
    private final ChunkTracker chunks = new ChunkTracker();
    private final BearingProvider bearings = new BearingProvider(chunks);
    private final ContraptionProvider contraptions = new ContraptionProvider();
    private final StationFlagProvider stationFlags = new StationFlagProvider();

    public CreateAddon(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.SERVER, CreateConfig.SPEC);
        MinecraftForge.EVENT_BUS.register(chunks);
        MinecraftForge.EVENT_BUS.register(this);
        // Before the providers, so a contraption published on the very first tick already
        // has its copycats' resolver to ask.
        BlueMap3D.registerAppearanceResolver(new CopycatAppearances());
        BlueMap3D.register(contraptions);
        BlueMap3D.register(new CurvedTrackProvider());
        BlueMap3D.register(bearings);
        BlueMap3D.register(stationFlags);
    }

    @SubscribeEvent
    public void onServerStopped(ServerStoppedEvent event) {
        chunks.clear();
        bearings.clear();
        contraptions.clear();
        stationFlags.clear();
    }
}
