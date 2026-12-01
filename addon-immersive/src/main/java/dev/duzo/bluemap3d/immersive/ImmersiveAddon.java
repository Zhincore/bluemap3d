package dev.duzo.bluemap3d.immersive;

import dev.duzo.bluemap3d.api.BlueMap3D;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

/** Registers the Immersive Engineering providers with BlueMap3D. */
@Mod(ImmersiveAddon.MOD_ID)
public final class ImmersiveAddon {

    public static final String MOD_ID = "bluemap3d_immersive";

    private final WireProvider wires = new WireProvider();

    public ImmersiveAddon(FMLJavaModLoadingContext context) {
        context.registerConfig(ModConfig.Type.SERVER, ImmersiveConfig.SPEC);
        MinecraftForge.EVENT_BUS.register(this);
        BlueMap3D.register(wires);
    }

    @SubscribeEvent
    public void onServerStopped(ServerStoppedEvent event) {
        wires.clear();
    }
}
