package dev.duzo.bluemap3d.create;

import com.simibubi.create.content.kinetics.base.IRotate;
import com.simibubi.create.content.kinetics.waterwheel.LargeWaterWheelBlock;
import com.simibubi.create.content.kinetics.waterwheel.LargeWaterWheelBlockEntity;
import com.simibubi.create.content.kinetics.waterwheel.WaterWheelBlockEntity;
import dev.duzo.bluemap3d.api.BlockVolume;
import dev.duzo.bluemap3d.api.ModelAttachment;
import dev.duzo.bluemap3d.api.SceneObject;
import dev.duzo.bluemap3d.api.SceneObjectProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reports every Create water wheel and large water wheel as a {@link SceneObject}: the
 * wheel itself, turning at the rate it turns in game.
 *
 * <h2>What is drawn, and what is not</h2>
 * Create draws the wheel from a block entity, never from the chunk mesh, using one of
 * three {@code PartialModel}s picked by {@code WaterWheelRenderer.Variant.of}:
 * {@code water_wheel/wheel} for a water wheel, {@code large_water_wheel/block} for a large
 * one, and {@code large_water_wheel/block_extension} for a large one whose
 * {@code extension} property is set. All three are {@code forge:obj} stubs around an OBJ
 * mesh, read here through core's OBJ path as a single attachment on a zero-block
 * {@link BlockVolume}.
 *
 * <p>What BlueMap's terrain pass already shows decides {@link #hiddenBlocks()}:
 * <ul>
 *   <li>{@code create:water_wheel} keeps the default {@code MODEL} render shape, so its
 *   blockstate model - {@code water_wheel/block}, the casing plates the wheel turns on -
 *   is drawn by the chunk mesh in game too. It is left alone; this only adds the wheel,
 *   which that model does not contain.</li>
 *   <li>{@code create:large_water_wheel} returns {@code ENTITYBLOCK_ANIMATED} from
 *   {@code getRenderShape}, so in game its blockstate model is never drawn - but that
 *   blockstate points at the very same OBJ stubs. Anything BlueMap made of it would be a
 *   second, motionless wheel, so the block is hidden.</li>
 *   <li>{@code create:water_wheel_structure}, the large wheel's filler, is already
 *   {@code minecraft:block/air} in its blockstate and needs nothing.</li>
 * </ul>
 *
 * <h2>The transform: the Flywheel visual's, not the block entity renderer's</h2>
 * Create has two paths for this wheel, and they disagree for some facings.
 * {@code WaterWheelRenderer} (used only when Flywheel's backend is off) orients the model
 * with {@code CachedBuffers.rotateToFaceVertical(dir)}, where {@code dir} is a small
 * wheel's {@code FACING}. {@code WaterWheelVisual}, the default path, ignores the facing:
 * {@code rotatingModel.rotateToFace(rotationAxis())} is a shortest-arc rotation from
 * model {@code +Y} to the positive direction of the rotation axis, about the block's
 * centre, and {@code rotating.vert} then turns that by
 * {@code offset + seconds * speed * 6} degrees about the same positive axis. The two
 * paths differ only by a rotation about the wheel's own axle, so this follows the visual,
 * which is what a player normally sees.
 *
 * <p>Since the static rotation takes model {@code +Y} onto the world axle, the spin axis
 * handed to {@link ModelAttachment.Rate} is model {@code +Y} for every orientation -
 * core's {@code VolumeMesher} carries it through the same transform - negated when the
 * speed is negative, since {@code Rate} itself must be positive.
 *
 * <h2>The driver: speed</h2>
 * {@code KineticBlockEntity.getSpeed()} is exactly what the visual feeds
 * {@code setRotationalSpeed}: it is the network's RPM, already zero while the network is
 * overstressed. Unlike a bearing there is no separate angle field that can stall, so no
 * gate to look through. It is quantised to whole RPM and re-bakes are throttled by
 * {@link #MIN_REBAKE_INTERVAL_MILLIS}, both for the reasons {@link BearingProvider} gives.
 * A zero RPM wheel carries no {@code Rate} and bakes the visual's own rest offset -
 * {@code KineticBlockEntityVisual.rotationOffset}: 22.5 degrees when the two coordinates
 * across the axle sum to an even number, else 0 - into the transform.
 *
 * <h2>Material</h2>
 * The OBJ materials name {@code #planks}, {@code #log} and {@code #log_top}, which the
 * models' texture files fill with oak. {@code WaterWheelRenderer.generateModel} swaps
 * those three sprites per wheel for ones taken from {@code WaterWheelBlockEntity.material}
 * - spruce planks unless the player has applied another - and from the log block it pairs
 * with it by name. That pairing is replicated here exactly ({@link #woodName},
 * {@link #LOG_LOCATIONS}); the sprites themselves cannot be, because Create reads them out
 * of the client's baked block models, which a server does not have. They are named by the
 * vanilla convention instead - {@code <ns>:block/<path>} for planks and log side,
 * {@code _top} appended for the log end - and handed to core as texture overrides. That is
 * right for vanilla wood and for every mod that follows the same convention, and wrong for
 * a mod that names its textures differently.
 *
 * <h2>Discovery and unloaded chunks</h2>
 * Exactly {@link BearingProvider}'s: a {@link ChunkTracker} slice scan of loaded chunks
 * through {@code getChunkNow}, a per-publish refresh of every known wheel whose chunk is
 * loaded, and a per-level, per-position cache that keeps publishing a wheel in an unloaded
 * chunk with its last known rate - in game a generator in an unloaded chunk stops, but so
 * does whatever it drives, and the map shows a frozen scene either way. The cache is
 * persisted through {@link CacheStore} as {@code water_wheels.dat} and only marked dirty
 * when what a restart would draw changes, see {@link #restoreKey}.
 *
 * <h2>Caps</h2>
 * {@link CreateConfig#MAX_WATER_WHEELS} bounds how many wheels are drawn at once and
 * {@link CreateConfig#MAX_WATER_WHEEL_CACHE_ENTRIES} how many are remembered, hit once
 * and logged once like every other cap in this addon.
 */
public final class WaterWheelProvider implements SceneObjectProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger("BlueMap3D/Create");

    /** FNV-1a's 64 bit offset basis. Same mixer and basis the other Create providers use. */
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;

    private static final ResourceLocation LARGE_WATER_WHEEL_BLOCK =
            new ResourceLocation("create", "large_water_wheel");

    /** {@code AllPartialModels.WATER_WHEEL}. */
    private static final ResourceLocation WHEEL_MODEL =
            new ResourceLocation("create", "block/water_wheel/wheel");
    /** {@code AllPartialModels.LARGE_WATER_WHEEL}. */
    private static final ResourceLocation LARGE_WHEEL_MODEL =
            new ResourceLocation("create", "block/large_water_wheel/block");
    /** {@code AllPartialModels.LARGE_WATER_WHEEL_EXTENSION}. */
    private static final ResourceLocation LARGE_WHEEL_EXTENSION_MODEL =
            new ResourceLocation("create", "block/large_water_wheel/block_extension");

    /**
     * {@code WaterWheelRenderer.LOG_LOCATIONS}, in its order: where a wood type's log is
     * looked for, {@code x} standing for the wood name.
     */
    private static final String[] LOG_LOCATIONS = {"x_log", "x_stem", "x_block", "wood/log/x"};

    /** The spin pivot, in the model's own 0..16 space: dead centre of the wheel's block. */
    private static final Vector3f MOTION_PIVOT = new Vector3f(8f, 8f, 8f);

    /** Model {@code +Y}, which the static rotation carries onto the world axle. */
    private static final Vector3f MODEL_AXLE = new Vector3f(0f, 1f, 0f);

    /**
     * Half-extent of the volume's bounds, in blocks, so the browser's bounding sphere
     * holds the whole wheel. {@code water_wheel.obj} spans -0.5..1.5 across its axle and
     * {@code waterwheel_large.obj} -1.94..2.94, each plus a block of slack for the sweep.
     */
    private static final int SMALL_REACH = 2;
    private static final int LARGE_REACH = 3;

    /** Same discovery slicing as {@link BearingProvider}; see its class header. */
    private static final int SLICE_COUNT = 40;

    /** Minimum time between accepting a new baked pose for one wheel. See the class header. */
    private static final long MIN_REBAKE_INTERVAL_MILLIS = 5_000L;

    /** File name of the per-dimension {@link SavedCache} the wheel cache is persisted in. */
    private static final String WHEEL_DATA_NAME = "water_wheels.dat";

    /** Entry layout version of {@link #WHEEL_DATA_NAME}; see {@link #readWheel}. */
    private static final int WHEEL_DATA_VERSION = 1;

    private final ChunkTracker chunks;
    private final CacheStore store;
    private final Map<ServerLevel, AtomicInteger> sliceIndex = new ConcurrentHashMap<>();
    private final Map<ServerLevel, LevelWheels> wheelCache = new ConcurrentHashMap<>();

    /** Logged once, the same pattern every other cap in this addon uses. */
    private final AtomicBoolean capLogged = new AtomicBoolean(false);

    public WaterWheelProvider(ChunkTracker chunks, CacheStore store) {
        this.chunks = chunks;
        this.store = store;
    }

    @Override
    public String id() {
        return "create_water_wheels";
    }

    /**
     * The large water wheel, whatever the config says: in game its blockstate model is
     * never drawn (see the class header), so hiding it is right even when this provider
     * draws nothing, and core asks for this list before server config is guaranteed to be
     * loaded.
     */
    @Override
    public Collection<ResourceLocation> hiddenBlocks() {
        return List.of(LARGE_WATER_WHEEL_BLOCK);
    }

    @Override
    public Collection<? extends SceneObject> objects(ServerLevel level) {
        if (!CreateConfig.WATER_WHEELS.get()) {
            return List.of();
        }

        LevelWheels wheels = wheelCache.computeIfAbsent(level, this::loadWheels);
        scanSlice(level, wheels);
        refreshLoadedEntries(level, wheels);

        Map<BlockPos, WheelPose> cache = wheels.entries;
        if (cache.isEmpty()) {
            return List.of();
        }

        int maxObjects = CreateConfig.MAX_WATER_WHEELS.get();
        if (cache.size() > maxObjects && capLogged.compareAndSet(false, true)) {
            LOGGER.warn("{} water wheels known in {}, over the {} object cap; the rest are not drawn. "
                            + "Raise bluemap3d_create.maxWaterWheels if this is expected.",
                    cache.size(), level.dimension().location(), maxObjects);
        }

        ResourceKey<Level> dimension = level.dimension();
        ResourceLocation dimId = dimension.location();
        List<SceneObject> out = new ArrayList<>(Math.min(cache.size(), maxObjects));
        for (Map.Entry<BlockPos, WheelPose> entry : new ArrayList<>(cache.entrySet())) {
            if (out.size() >= maxObjects) {
                break;
            }
            out.add(toSceneObject(dimension, dimId, entry.getKey(), entry.getValue()));
        }
        return out;
    }

    /**
     * Scans {@code 1/SLICE_COUNT} of this level's loaded chunks, round-robin, and records
     * every water wheel found; the same scan as {@link BearingProvider}'s.
     */
    private void scanSlice(ServerLevel level, LevelWheels wheels) {
        List<ChunkPos> loadedChunks = new ArrayList<>(chunks.loadedChunks(level));
        int total = loadedChunks.size();
        if (total == 0) {
            return;
        }
        int start = sliceIndex.computeIfAbsent(level, l -> new AtomicInteger())
                .getAndUpdate(i -> (i + 1) % SLICE_COUNT);
        for (int i = start; i < total; i += SLICE_COUNT) {
            ChunkPos chunkPos = loadedChunks.get(i);
            // getChunkNow: never force a chunk to load just to look in it.
            LevelChunk chunk = level.getChunkSource().getChunkNow(chunkPos.x, chunkPos.z);
            if (chunk == null) {
                continue;
            }
            for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
                if (entry.getValue() instanceof WaterWheelBlockEntity wheel) {
                    WheelPose pose = wheels.entries.computeIfAbsent(entry.getKey().immutable(), p -> new WheelPose());
                    recordPose(wheels, pose, wheel);
                }
            }
        }
    }

    /**
     * Keeps every known wheel whose chunk is loaded current on every publish, drops one
     * whose chunk is loaded but whose block entity is gone, and leaves one in an unloaded
     * chunk alone - the same rules as {@link BearingProvider}'s refresh, and sound for the
     * same reason: a block entity is part of the chunk {@code getChunkNow} returns.
     */
    private void refreshLoadedEntries(ServerLevel level, LevelWheels wheels) {
        Map<BlockPos, WheelPose> cache = wheels.entries;
        for (BlockPos pos : new ArrayList<>(cache.keySet())) {
            LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
            if (chunk == null) {
                continue;
            }
            if (!(chunk.getBlockEntity(pos) instanceof WaterWheelBlockEntity wheel)) {
                cache.remove(pos);
                wheels.saved.setDirty();
                LOGGER.debug("Dropped cached water wheel {}: its chunk is loaded and the wheel is gone", pos);
                continue;
            }
            recordPose(wheels, cache.get(pos), wheel);
        }
    }

    /**
     * Reads a wheel's live pose into {@code pose}, and marks the saved data dirty when
     * what a restart would restore has changed - see {@link #restoreKey}.
     */
    private static void recordPose(LevelWheels wheels, WheelPose pose, WaterWheelBlockEntity wheel) {
        BlockState state = wheel.getBlockState();
        pose.large = wheel instanceof LargeWaterWheelBlockEntity;
        pose.extension = pose.large && state.hasProperty(LargeWaterWheelBlock.EXTENSION)
                && state.getValue(LargeWaterWheelBlock.EXTENSION);
        pose.axis = state.getBlock() instanceof IRotate rotate ? rotate.getRotationAxis(state) : Direction.Axis.Y;
        pose.speed = wheel.getSpeed();
        String[] textures = materialTextures(wheel.material);
        pose.planksTexture = textures[0];
        pose.logTexture = textures[1];
        pose.logTopTexture = textures[2];

        long key = restoreKey(pose);
        if (!pose.everSaved || key != pose.savedKey) {
            pose.savedKey = key;
            pose.everSaved = true;
            wheels.saved.setDirty();
        }
    }

    /**
     * The textures for {@code #planks}, {@code #log} and {@code #log_top}, or empty strings
     * for "leave the model's oak". Mirrors {@code WaterWheelRenderer.generateModel}'s
     * choice of blocks; see the class header for how the sprites are named.
     */
    static String[] materialTextures(BlockState material) {
        if (material == null) {
            return new String[]{"", "", ""};
        }
        ResourceLocation planks = BuiltInRegistries.BLOCK.getKey(material.getBlock());
        String wood = woodName(planks.getPath());
        if (wood == null) {
            return new String[]{"", "", ""};
        }
        ResourceLocation log = logBlock(planks.getNamespace(), wood);
        return new String[]{
                textureOf(planks, ""),
                textureOf(log, ""),
                textureOf(log, "_top")};
    }

    /** {@code WaterWheelRenderer.plankStateToWoodName}, on the planks block's id path. */
    static String woodName(String path) {
        if (path.endsWith("_planks")) {
            return (path.startsWith("archwood") ? "blue_" : "") + path.substring(0, path.length() - 7);
        }
        if (path.contains("wood/planks/")) {
            return path.substring(12);
        }
        return null;
    }

    /**
     * {@code WaterWheelRenderer.getLogBlockState}: the first of {@link #LOG_LOCATIONS} that
     * names a registered block in the planks' namespace, else oak log.
     */
    private static ResourceLocation logBlock(String namespace, String wood) {
        for (String location : LOG_LOCATIONS) {
            ResourceLocation id = ResourceLocation.tryBuild(namespace, location.replace("x", wood));
            if (id != null && BuiltInRegistries.BLOCK.containsKey(id)) {
                return id;
            }
        }
        return BuiltInRegistries.BLOCK.getKey(Blocks.OAK_LOG);
    }

    private static String textureOf(ResourceLocation block, String suffix) {
        return block.getNamespace() + ":block/" + block.getPath() + suffix;
    }

    /**
     * Everything a restored wheel is drawn from, bucketed the way {@link #toSceneObject}
     * buckets it: kind, axle, whole RPM and textures.
     */
    private static long restoreKey(WheelPose pose) {
        long key = FNV_OFFSET;
        key = mix(key, pose.large ? 1 : 0);
        key = mix(key, pose.extension ? 1 : 0);
        key = mix(key, pose.axis.ordinal());
        key = mix(key, Math.round(pose.speed));
        key = mix(key, pose.planksTexture.hashCode());
        key = mix(key, pose.logTexture.hashCode());
        key = mix(key, pose.logTopTexture.hashCode());
        return key;
    }

    /**
     * This level's wheel cache, filled from its {@link SavedCache} so wheels in chunks
     * that have not loaded since a restart are drawn straight away. Runs once per level per
     * server start. Entries are saved eldest first, so reading them back into the bounded
     * map keeps the most recently seen ones if the ceiling has been lowered since.
     */
    private LevelWheels loadWheels(ServerLevel level) {
        SavedCache saved = store.open(level, WHEEL_DATA_NAME, WHEEL_DATA_VERSION);
        LevelWheels wheels = new LevelWheels(saved);
        saved.readEntries(WaterWheelProvider::readWheel, entry -> wheels.entries.put(entry.getKey(), entry.getValue()));
        saved.writeWith(() -> writeWheels(wheels));
        LOGGER.debug("Restored {} cached water wheels for {}", wheels.entries.size(), level.dimension().location());
        return wheels;
    }

    /**
     * One saved wheel; a missing or out-of-range field throws {@link SavedCache.Rejected}
     * naming it. Layout:
     * {@code Pos} (packed block position), {@code Large}, {@code Extension}, {@code Axis}
     * (ordinal), {@code Speed} (RPM), and {@code Planks}, {@code Log}, {@code LogTop}
     * (texture ids, empty for none). Textures are kept as names rather than as the
     * material block, so a wheel whose wood mod is gone still loads.
     */
    private static Map.Entry<BlockPos, WheelPose> readWheel(CompoundTag tag) {
        SavedCache.require(tag.contains("Pos", Tag.TAG_LONG), "water wheel entry: Pos is missing or not a long");
        String what = "water wheel " + BlockPos.of(tag.getLong("Pos"));
        for (String key : new String[]{"Large", "Extension"}) {
            SavedCache.require(tag.contains(key, Tag.TAG_BYTE), what + ": " + key + " is missing or not a byte");
        }
        SavedCache.require(tag.contains("Axis", Tag.TAG_INT), what + ": Axis is missing or not an int");
        SavedCache.require(tag.contains("Speed", Tag.TAG_FLOAT), what + ": Speed is missing or not a float");
        for (String key : new String[]{"Planks", "Log", "LogTop"}) {
            SavedCache.require(tag.contains(key, Tag.TAG_STRING), what + ": " + key + " is missing or not a string");
        }
        int axis = tag.getInt("Axis");
        float speed = tag.getFloat("Speed");
        SavedCache.require(axis >= 0 && axis < Direction.Axis.values().length, what + ": Axis " + axis + " is out of range");
        SavedCache.require(Float.isFinite(speed), what + ": Speed is not finite");
        WheelPose pose = new WheelPose();
        pose.large = tag.getBoolean("Large");
        pose.extension = tag.getBoolean("Extension");
        pose.axis = Direction.Axis.values()[axis];
        pose.speed = speed;
        pose.planksTexture = validTexture(tag.getString("Planks"));
        pose.logTexture = validTexture(tag.getString("Log"));
        pose.logTopTexture = validTexture(tag.getString("LogTop"));
        pose.savedKey = restoreKey(pose);
        pose.everSaved = true;
        return Map.entry(BlockPos.of(tag.getLong("Pos")), pose);
    }

    /** A saved texture id, or empty if it is not a valid resource location. */
    private static String validTexture(String texture) {
        return texture.isEmpty() || ResourceLocation.tryParse(texture) == null ? "" : texture;
    }

    /** Every remembered wheel, eldest first. See {@link #readWheel} for the layout. */
    private static ListTag writeWheels(LevelWheels wheels) {
        ListTag list = new ListTag();
        for (Map.Entry<BlockPos, WheelPose> entry : wheels.entries.entrySet()) {
            WheelPose pose = entry.getValue();
            CompoundTag tag = new CompoundTag();
            tag.putLong("Pos", entry.getKey().asLong());
            tag.putBoolean("Large", pose.large);
            tag.putBoolean("Extension", pose.extension);
            tag.putInt("Axis", pose.axis.ordinal());
            tag.putFloat("Speed", pose.speed);
            tag.putString("Planks", pose.planksTexture);
            tag.putString("Log", pose.logTexture);
            tag.putString("LogTop", pose.logTopTexture);
            list.add(tag);
        }
        return list;
    }

    /**
     * Builds one wheel's object, applying the minimum re-bake interval before touching
     * the geometry: a version change is only accepted here, never in {@link #recordPose}.
     */
    private SceneObject toSceneObject(ResourceKey<Level> dimension, ResourceLocation dimId,
                                      BlockPos pos, WheelPose pose) {
        long rpm = Math.round(pose.speed);
        boolean stationary = rpm == 0;

        long freshVersion = FNV_OFFSET;
        freshVersion = mix(freshVersion, pose.large ? 1 : 0);
        freshVersion = mix(freshVersion, pose.extension ? 1 : 0);
        freshVersion = mix(freshVersion, pose.axis.ordinal());
        freshVersion = mix(freshVersion, stationary ? 0 : 1);
        freshVersion = mix(freshVersion, rpm);
        freshVersion = mix(freshVersion, pose.planksTexture.hashCode());
        freshVersion = mix(freshVersion, pose.logTexture.hashCode());
        freshVersion = mix(freshVersion, pose.logTopTexture.hashCode());

        long now = System.currentTimeMillis();
        if (!pose.everAccepted || (freshVersion != pose.version
                && now - pose.acceptedAtMillis >= MIN_REBAKE_INTERVAL_MILLIS)) {
            pose.version = freshVersion;
            pose.bakedLarge = pose.large;
            pose.bakedExtension = pose.extension;
            pose.bakedAxis = pose.axis;
            pose.bakedRpm = rpm;
            pose.bakedTextures = textureOverrides(pose);
            pose.acceptedAtMillis = now;
            pose.everAccepted = true;
        }
        // Otherwise a change is pending but the minimum re-bake interval has not elapsed;
        // keep publishing the previously accepted bake untouched.

        ResourceLocation model = !pose.bakedLarge ? WHEEL_MODEL
                : pose.bakedExtension ? LARGE_WHEEL_EXTENSION_MODEL : LARGE_WHEEL_MODEL;
        boolean bakedStationary = pose.bakedRpm == 0;
        Float restAngle = bakedStationary ? restOffsetDegrees(pose.bakedAxis, pos) : null;
        Matrix4f transform = wheelTransform(pose.bakedAxis, restAngle);
        ModelAttachment.Motion motion = bakedStationary ? null : rateOf(pose.bakedRpm);
        ModelAttachment attachment = new ModelAttachment(BlockPos.ZERO, model, pose.bakedTextures, transform, motion);

        int reach = pose.bakedLarge ? LARGE_REACH : SMALL_REACH;
        BlockVolume volume = BlockVolume.attachments(
                new BlockPos(-reach, -reach, -reach), new BlockPos(reach, reach, reach), new Vec3(0.5, 0.5, 0.5),
                List.of(attachment));

        // Same id scheme as BearingProvider: dimension in the id, "_" never "/".
        String objectId = dimId.getNamespace() + "_" + dimId.getPath().replace('/', '_')
                + "_" + pos.getX() + "_" + pos.getY() + "_" + pos.getZ();
        Vec3 position = new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        long finalVersion = pose.version;

        return new SceneObject() {
            @Override
            public String id() {
                return objectId;
            }

            @Override
            public BlockVolume geometry() {
                return volume;
            }

            @Override
            public long geometryVersion() {
                return finalVersion;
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
        };
    }

    /** The {@code #planks}, {@code #log}, {@code #log_top} overrides a pose carries, if any. */
    private static Map<String, String> textureOverrides(WheelPose pose) {
        Map<String, String> textures = new LinkedHashMap<>();
        if (!pose.planksTexture.isEmpty()) {
            textures.put("planks", pose.planksTexture);
        }
        if (!pose.logTexture.isEmpty()) {
            textures.put("log", pose.logTexture);
        }
        if (!pose.logTopTexture.isEmpty()) {
            textures.put("log_top", pose.logTopTexture);
        }
        return textures;
    }

    /**
     * {@code KineticBlockEntityVisual.rotationOffset} for a wheel, which is never a large
     * cog: 22.5 degrees when the two coordinates across the axle sum to an even number,
     * else 0. Replicated rather than called, because that class is a Flywheel visual.
     */
    private static float restOffsetDegrees(Direction.Axis axis, BlockPos pos) {
        int x = axis == Direction.Axis.X ? 0 : pos.getX();
        int y = axis == Direction.Axis.Y ? 0 : pos.getY();
        int z = axis == Direction.Axis.Z ? 0 : pos.getZ();
        return ((x + y + z) % 2) == 0 ? 22.5f : 0f;
    }

    /**
     * {@code RotatingInstance.rotateToFace(axis)} - JOML's shortest-arc rotation from model
     * {@code +Y} to the positive axle direction, about the block's centre - plus, only when
     * {@code restAngleDegrees} is not {@code null}, the visual's kinetic rotation baked in.
     * {@code rotating.vert} applies that rotation about the world axle after the static
     * one; since the static one maps model {@code +Y} onto that axle, the same rotation
     * about model {@code +Y} applied first is identical.
     */
    private static Matrix4f wheelTransform(Direction.Axis axis, Float restAngleDegrees) {
        Direction positive = Direction.get(Direction.AxisDirection.POSITIVE, axis);
        Quaternionf toAxle = new Quaternionf().rotationTo(0f, 1f, 0f,
                positive.getStepX(), positive.getStepY(), positive.getStepZ());
        Matrix4f transform = new Matrix4f().translate(0.5f, 0.5f, 0.5f).rotate(toAxle);
        if (restAngleDegrees != null) {
            transform.rotateY((float) Math.toRadians(restAngleDegrees));
        }
        return transform.translate(-0.5f, -0.5f, -0.5f);
    }

    /**
     * A {@link ModelAttachment.Rate} for a quantised, non-zero RPM, about model {@code +Y}
     * (see the class header). The sign folds into the axis, since {@code Rate} rejects a
     * non-positive rate.
     */
    private static ModelAttachment.Rate rateOf(long rpm) {
        float radiansPerSecond = Math.abs(rpm) * (float) (Math.PI / 30.0);
        Vector3f axis = new Vector3f(MODEL_AXLE);
        if (rpm < 0) {
            axis.negate();
        }
        return new ModelAttachment.Rate(MOTION_PIVOT, axis, radiansPerSecond);
    }

    /** FNV-1a's mixing step. */
    private static long mix(long hash, long value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    /** Drops all cached state from memory; it stays saved. Called when the server stops so levels are not held alive. */
    public void clear() {
        wheelCache.clear();
        sliceIndex.clear();
    }

    /**
     * One level's wheel cache and the {@link SavedCache} it is persisted through. Access
     * ordered, so {@link CreateConfig#MAX_WATER_WHEEL_CACHE_ENTRIES} evicts the least
     * recently seen wheel; an eviction marks the saved data dirty like any other removal.
     * Only read and written on the server thread.
     */
    private static final class LevelWheels {
        final SavedCache saved;
        final Map<BlockPos, WheelPose> entries;

        LevelWheels(SavedCache saved) {
            this.saved = saved;
            this.entries = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<BlockPos, WheelPose> eldest) {
                    boolean evict = size() > CreateConfig.MAX_WATER_WHEEL_CACHE_ENTRIES.get();
                    if (evict) {
                        saved.setDirty();
                        LOGGER.debug("Dropped cached water wheel {}: evicted, over maxWaterWheelCacheEntries",
                                eldest.getKey());
                    }
                    return evict;
                }
            };
        }
    }

    /**
     * One wheel's live pose (refreshed whenever its chunk is loaded, frozen otherwise) plus
     * the last baked pose actually accepted for geometry, which only changes subject to
     * {@link #MIN_REBAKE_INTERVAL_MILLIS}. Mutable and reused in place so the cache's LRU
     * order stays tied to one object per wheel.
     */
    private static final class WheelPose {
        boolean large;
        boolean extension;
        Direction.Axis axis = Direction.Axis.Y;
        float speed;
        String planksTexture = "";
        String logTexture = "";
        String logTopTexture = "";

        /** {@link #restoreKey} as of the last time the saved data was marked dirty for it. */
        boolean everSaved;
        long savedKey;

        boolean everAccepted;
        long version;
        boolean bakedLarge;
        boolean bakedExtension;
        Direction.Axis bakedAxis = Direction.Axis.Y;
        long bakedRpm;
        Map<String, String> bakedTextures = Map.of();
        long acceptedAtMillis;
    }
}
