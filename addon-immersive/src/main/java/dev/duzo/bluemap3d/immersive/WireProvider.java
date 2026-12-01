package dev.duzo.bluemap3d.immersive;

import blusunrize.immersiveengineering.api.wires.Connection;
import blusunrize.immersiveengineering.api.wires.ConnectionPoint;
import blusunrize.immersiveengineering.api.wires.GlobalWireNetwork;
import blusunrize.immersiveengineering.api.wires.LocalWireNetwork;
import com.mojang.logging.LogUtils;
import dev.duzo.bluemap3d.api.BlockVolume;
import dev.duzo.bluemap3d.api.ModelAttachment;
import dev.duzo.bluemap3d.api.SceneObject;
import dev.duzo.bluemap3d.api.SceneObjectProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Draws Immersive Engineering wires as cables: each wire's catenary, as Immersive
 * Engineering computes it, cut into straight box-shaped pieces.
 *
 * <p>Wires live in the level's {@link GlobalWireNetwork}, which is saved with the level and
 * read back whole, connector offsets included, so every wire is known from server start
 * whether or not its chunks are loaded. The network offers no way to list its wires, so
 * its private set of local networks is read reflectively; if that fails the provider logs
 * once and draws nothing.
 *
 * <p>Wires are grouped into one object per chunk of their first end, split into parts of
 * {@link #WIRES_PER_PART}. The network is rescanned every {@code rescanTicks}; a part is
 * rebuilt, under a new geometry version, only when the wires in it changed.
 */
public final class WireProvider implements SceneObjectProvider {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final ResourceLocation CUBE = new ResourceLocation("minecraft", "block/cube_all");
    private static final String CUBE_TEXTURE = "all";

    /** Keeps a part below core's default {@code maxAttachmentsPerObject} at 16 pieces per wire. */
    private static final int WIRES_PER_PART = 250;

    /** Blocks of cable per straight piece, before {@code maxSegments} caps the count. */
    private static final double BLOCKS_PER_SEGMENT = 1.5;

    private static Field localNets;
    private static boolean unavailable;

    private final Map<ResourceKey<Level>, LevelWires> levels = new HashMap<>();

    @Override
    public String id() {
        return "immersive_wires";
    }

    @Override
    public Collection<? extends SceneObject> objects(ServerLevel level) {
        if (unavailable || !ImmersiveConfig.WIRES.get()) {
            return List.of();
        }
        LevelWires wires = levels.computeIfAbsent(level.dimension(), key -> new LevelWires());
        long gameTime = level.getGameTime();
        if (wires.objects == null || gameTime - wires.scannedAt >= ImmersiveConfig.RESCAN_TICKS.get()) {
            wires.scannedAt = gameTime;
            rescan(level, wires);
        }
        return wires.objects;
    }

    /** Forgets every level's wires. */
    void clear() {
        levels.clear();
    }

    private void rescan(ServerLevel level, LevelWires wires) {
        Map<Long, List<Connection>> byChunk = new HashMap<>();
        int limit = ImmersiveConfig.MAX_WIRES.get();
        int count = 0;
        boolean truncated = false;
        scan:
        for (LocalWireNetwork local : localNetworks(level)) {
            for (ConnectionPoint point : local.getConnectionPoints()) {
                for (Connection connection : local.getConnections(point)) {
                    if (connection.isInternal() || !point.equals(connection.getEndA())) {
                        continue;
                    }
                    if (count == limit) {
                        truncated = true;
                        break scan;
                    }
                    count++;
                    byChunk.computeIfAbsent(ChunkPos.asLong(point.position()), key -> new ArrayList<>())
                            .add(connection);
                }
            }
        }
        if (truncated && !wires.warnedTruncated) {
            LOGGER.warn("More than {} wires in {}; the rest are not drawn. Raise wires.maxWires if this is expected.",
                    limit, level.dimension().location());
        }
        wires.warnedTruncated = truncated;

        Map<String, WirePart> parts = new HashMap<>();
        List<SceneObject> objects = new ArrayList<>();
        ResourceLocation dimension = level.dimension().location();
        String prefix = dimension.getNamespace() + "_" + dimension.getPath().replace('/', '_') + "_";
        byChunk.forEach((chunk, connections) -> {
            connections.sort(WireProvider::compare);
            for (int from = 0, index = 0; from < connections.size(); from += WIRES_PER_PART, index++) {
                List<Connection> slice = connections.subList(from, Math.min(from + WIRES_PER_PART, connections.size()));
                String id = prefix + ChunkPos.getX(chunk) + "_" + ChunkPos.getZ(chunk) + "_" + index;
                long signature = signature(slice);
                WirePart part = wires.parts.get(id);
                if (part == null || part.signature != signature) {
                    part = build(id, new ChunkPos(chunk), slice, signature, level.dimension());
                }
                if (part != null) {
                    parts.put(id, part);
                    objects.add(part);
                }
            }
        });
        wires.parts = parts;
        wires.objects = objects;
    }

    /** The level's local wire networks, or none once reading them has failed. */
    @SuppressWarnings("unchecked")
    private static Collection<LocalWireNetwork> localNetworks(ServerLevel level) {
        try {
            if (localNets == null) {
                Field field = GlobalWireNetwork.class.getDeclaredField("localNetSet");
                field.setAccessible(true);
                localNets = field;
            }
            return List.copyOf((Set<LocalWireNetwork>) localNets.get(GlobalWireNetwork.getNetwork(level)));
        } catch (ReflectiveOperationException | RuntimeException e) {
            unavailable = true;
            LOGGER.warn("Could not read Immersive Engineering's wire network; wires are not drawn. {}", e.toString());
            return List.of();
        }
    }

    private static int compare(Connection a, Connection b) {
        int byEndA = a.getEndA().compareTo(b.getEndA());
        return byEndA != 0 ? byEndA : a.getEndB().compareTo(b.getEndB());
    }

    /** Changes when a wire in the part, its type, colour or attachment points change, or a setting that shapes it. */
    private static long signature(List<Connection> connections) {
        long hash = Double.hashCode(ImmersiveConfig.MIN_DIAMETER.get()) * 31L + ImmersiveConfig.MAX_SEGMENTS.get();
        for (Connection connection : connections) {
            hash = hash * 31 + connection.getEndA().hashCode();
            hash = hash * 31 + connection.getEndB().hashCode();
            hash = hash * 31 + connection.type.getUniqueName().hashCode();
            hash = hash * 31 + connection.type.getColour(connection);
            hash = hash * 31 + connection.getEndAOffset().hashCode();
            hash = hash * 31 + connection.getEndBOffset().hashCode();
        }
        return hash;
    }

    /** One part's object, positioned at its chunk's origin, or {@code null} when no wire in it yields a curve. */
    private static WirePart build(String id, ChunkPos chunk, List<Connection> connections, long signature,
                                  ResourceKey<Level> dimension) {
        Vec3 origin = new Vec3(chunk.getMinBlockX(), 0, chunk.getMinBlockZ());
        List<ModelAttachment> pieces = new ArrayList<>();
        Bounds bounds = new Bounds();
        for (Connection connection : connections) {
            try {
                addPieces(connection, origin, pieces, bounds);
            } catch (RuntimeException e) {
                LOGGER.debug("Skipping wire {}: {}", connection, e.toString());
            }
        }
        if (pieces.isEmpty()) {
            return null;
        }
        BlockVolume volume = BlockVolume.attachments(bounds.min(), bounds.max(), Vec3.ZERO, pieces);
        return new WirePart(id, volume, signature, origin, dimension);
    }

    /** Cuts one wire's curve into pieces, in coordinates relative to {@code origin}. */
    private static void addPieces(Connection connection, Vec3 origin, List<ModelAttachment> pieces, Bounds bounds) {
        ConnectionPoint endA = connection.getEndA();
        Vec3 base = Vec3.atLowerCornerOf(endA.position()).subtract(origin);
        float diameter = (float) Math.max(connection.type.getRenderDiameter(), ImmersiveConfig.MIN_DIAMETER.get());
        Map<String, String> textures = Map.of(CUBE_TEXTURE, WireColours.texture(connection.type.getColour(connection)));
        int segments = connection.getCatenaryData().isVertical() ? 1 : (int) Math.max(1, Math.min(
                ImmersiveConfig.MAX_SEGMENTS.get(), Math.ceil(connection.getLength() / BLOCKS_PER_SEGMENT)));

        Vec3 from = base.add(connection.getPoint(0, endA));
        bounds.include(from);
        for (int i = 1; i <= segments; i++) {
            Vec3 to = base.add(connection.getPoint((double) i / segments, endA));
            bounds.include(to);
            Vec3 along = to.subtract(from);
            float length = (float) along.length();
            if (length > 1.0e-4f) {
                Matrix4f transform = new Matrix4f()
                        .translate((float) from.x, (float) from.y, (float) from.z)
                        .rotate(new Quaternionf().rotationTo(0, 0, 1, (float) along.x, (float) along.y, (float) along.z))
                        .scale(diameter, diameter, length + diameter / 2)
                        .translate(-0.5f, -0.5f, 0);
                pieces.add(new ModelAttachment(BlockPos.ZERO, CUBE, textures, transform));
            }
            from = to;
        }
    }

    /** What is remembered per level between rescans. */
    private static final class LevelWires {
        Map<String, WirePart> parts = Map.of();
        List<SceneObject> objects;
        long scannedAt;
        boolean warnedTruncated;
    }

    /** Grows to the block box around every point given to it. */
    private static final class Bounds {
        private double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        private double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;

        void include(Vec3 point) {
            minX = Math.min(minX, point.x);
            minY = Math.min(minY, point.y);
            minZ = Math.min(minZ, point.z);
            maxX = Math.max(maxX, point.x);
            maxY = Math.max(maxY, point.y);
            maxZ = Math.max(maxZ, point.z);
        }

        BlockPos min() {
            return BlockPos.containing(minX - 1, minY - 1, minZ - 1);
        }

        BlockPos max() {
            return BlockPos.containing(maxX + 1, maxY + 1, maxZ + 1);
        }
    }

    /** The wires of one chunk part as a static object; its geometry version is the part's signature. */
    private static final class WirePart implements SceneObject {
        private final String id;
        private final BlockVolume volume;
        private final long signature;
        private final Vec3 position;
        private final ResourceKey<Level> dimension;

        WirePart(String id, BlockVolume volume, long signature, Vec3 position, ResourceKey<Level> dimension) {
            this.id = id;
            this.volume = volume;
            this.signature = signature;
            this.position = position;
            this.dimension = dimension;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public BlockVolume geometry() {
            return volume;
        }

        @Override
        public long geometryVersion() {
            return signature;
        }

        @Override
        public Vec3 position() {
            return position;
        }

        @Override
        public Quaternionf rotation() {
            return new Quaternionf();
        }

        @Override
        public ResourceKey<Level> dimension() {
            return dimension;
        }
    }
}
