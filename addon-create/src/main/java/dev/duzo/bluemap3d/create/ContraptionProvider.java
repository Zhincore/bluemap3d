package dev.duzo.bluemap3d.create;

import com.simibubi.create.Create;
import com.simibubi.create.content.contraptions.AbstractContraptionEntity;
import com.simibubi.create.content.contraptions.Contraption;
import com.simibubi.create.content.contraptions.ControlledContraptionEntity;
import com.simibubi.create.api.contraption.ContraptionType;
import com.simibubi.create.infrastructure.config.AllConfigs;
import com.simibubi.create.content.trains.entity.Carriage;
import com.simibubi.create.content.trains.entity.CarriageContraptionEntity;
import com.simibubi.create.content.trains.entity.Train;
import com.simibubi.create.content.trains.graph.DimensionPalette;
import dev.duzo.bluemap3d.Config;
import dev.duzo.bluemap3d.api.BlockAppearance;
import dev.duzo.bluemap3d.api.BlockVolume;
import dev.duzo.bluemap3d.api.BlueMap3D;
import dev.duzo.bluemap3d.api.ModelAttachment;
import dev.duzo.bluemap3d.api.SceneObject;
import dev.duzo.bluemap3d.api.SceneObject.AngularVelocity;
import dev.duzo.bluemap3d.api.SceneObjectProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Reports every moving Create contraption as a {@link SceneObject}.
 *
 * <p>Train carriages, minecart contraptions, gantry carriages, piston and pulley
 * assemblies, and rotating bearings - windmills, mechanical and clockwork bearings,
 * elevator pulleys. All of them, from two enumerations.
 *
 * <h2>Why entities and not the railway registry - except for carriages</h2>
 * Create's four contraption entity types all extend
 * {@link AbstractContraptionEntity}: {@code ControlledContraptionEntity} for bearings and
 * pulleys, {@code GantryContraptionEntity}, {@code OrientedContraptionEntity} for minecart
 * contraptions, and {@code CarriageContraptionEntity} - a subclass of that last one - for
 * train carriages. Enumerating the base class gets all of them at once, and that is still
 * what happens here for every kind but the last.
 *
 * <p>A carriage is different: it is a {@code CarriageContraptionEntity}, but Create only
 * keeps that entity alive while the chunk under it is <em>ticking</em>, a narrower and more
 * volatile condition than loaded - see {@link Carriage#manageEntities}. A train's carriages
 * keep travelling with no entity at all whenever that is not true, because
 * {@code Create.RAILWAYS.trains} ticks every carriage's position independent of any entity
 * (see {@link com.simibubi.create.content.trains.GlobalRailwayManager#tickTrains}). Reading
 * only entities therefore made a moving train blink on and off the map at the publish rate
 * every time it crossed that boundary - this is the bug this split fixes.
 *
 * <p>So carriages are walked from the train registry instead, in {@link #trainCarriages},
 * and excluded from the entity sweep below so nothing is ever drawn twice. Everything else
 * - bearings, gantries, pistons, minecart contraptions - stays on the entity path, because
 * none of those have an equivalent registry to read; an entity really is the only place
 * their position, rotation and blocks exist.
 *
 * <p>The obvious alternative for a bearing or a gantry - reading {@code Create.RAILWAYS}
 * for the train list, which is what the prior-art mods do for markers - is still the wrong
 * layer for them: those mods draw a dot on a 2D map, which the registry alone can do; this
 * wants blocks and a pose, which only the entity has for a contraption with no registry.
 * (The railway graph earns its keep elsewhere in this addon too, for curved track discovery
 * - see {@link TrackCurves} and {@link CurvedTrackProvider} - a different problem again with
 * no entity to read a pose from.)
 *
 * <h2>Entity-path contraptions in unloaded chunks</h2>
 * An entity goes away with its chunk, but the contraption has not: it is saved with the
 * chunk and comes back when the chunk loads. So every entity-path contraption's last live
 * snapshot - geometry supplier, geometry version, position, rotation - is cached per
 * level under its object id, refreshed on every publish while its entity is live, and
 * published from the cache while it is not. That keeps a windmill's sails on the map next
 * to the cap {@link BearingProvider} keeps publishing for the same bearing.
 *
 * <p>A cached entry is kept until the entity manager has the chunk its entity was last
 * stored in with entities loaded and ticking; if the entity is still absent then, the
 * contraption was disassembled or left, and the entry is dropped. See
 * {@link #cachedContraptions}. Cache transitions - kept as unloaded, live again, dropped
 * and why, restored from disk - are logged at debug level, once each. When the chunk loads again the live entity is
 * published under the same id and its snapshot replaces the cached one.
 *
 * <p>A contraption turned by a bearing goes on turning while cached, by its last per-tick
 * step times the game ticks elapsed since its last live sample - see {@link #spinOf}
 * and {@link Pose#rotationAt}. Game time rather than publishes, so the angle
 * does not depend on the publish interval, and the browser's interpolation between two
 * publishes sees the same advance it would for a live bearing. Everything else - pistons,
 * pulleys, gantries, minecart contraptions - is published frozen at its last pose; their
 * motion is not extrapolated.
 *
 * <p>The cache is bounded by {@link CreateConfig#MAX_CONTRAPTION_CACHE_ENTRIES}, least
 * recently seen live first.
 *
 * <h2>Across restarts</h2>
 * The cache is persisted per dimension as a {@link SavedCache} in BlueMap's data
 * directory, written when the level saves, and read back on a level's first publish after
 * start - see {@link CacheStore} and {@link #loadContraptions}. Each entry keeps its object id, position, rotation, spin axis
 * and step, entity chunk, sample game time, geometry version, and the contraption itself
 * as Create's own {@code writeNBT} saves it, which {@code fromNBT} turns back into a
 * contraption for the same {@link #buildGeometry} a live contraption goes through. Game time is saved with the
 * world, so a restored windmill turns on from exactly where its last sample predicts. A
 * restored entry is then kept or dropped by the same rule as any other, so a contraption
 * taken apart while the server was down disappears once its chunk next loads. The file is
 * not part of the world save, so it is not in a world backup either: after a rollback an
 * entry can be stale until its chunk loads, and a spin sampled after the restored game
 * time holds still until the world catches up - see {@link Pose#rotationAt}.
 *
 * <p>The saved sample is only replaced, and the data only marked dirty, when a restart
 * would otherwise restore something visibly different - see {@link #differsFromSaved}.
 * Because the extrapolation reproduces a steadily turning bearing from one sample, a
 * windmill is not re-saved on every publish.
 *
 * <h2>The transform, entity path</h2>
 * Create defines where a contraption's local block lands in the world in
 * {@code AbstractContraptionEntity.toGlobalVector}:
 *
 * <pre>world = anchor + off + applyRotation(local - off)   where off = (0.5, 0.5, 0.5)</pre>
 *
 * and core applies
 *
 * <pre>world = position + rotation * (local - pivot)</pre>
 *
 * so the two line up term for term with a constant pivot of {@code (0.5, 0.5, 0.5)} and a
 * position of {@link AbstractContraptionEntity#getAnchorVec()} plus that same offset. The
 * anchor is read through the method rather than from the entity position because
 * {@code OrientedContraptionEntity} overrides it, which is the entire reason it is virtual.
 *
 * <p>For a bearing this puts the pivot on the bearing's axis without any special case: the
 * contraption is positioned at the block it is attached to, so anchor plus half a block is
 * that block's centre, which is what it turns about.
 *
 * <h2>The transform, train path</h2>
 * A carriage's position and rotation are entirely derivable from two public fields
 * {@link Carriage.DimensionalCarriageEntity} keeps current every tick regardless of any
 * entity - {@code positionAnchor} and {@code rotationAnchors} - because
 * {@code Carriage.updateContraptionAnchors()} computes both from the carriage's bogeys and
 * their {@code TravellingPoint}s alone, with no entity read anywhere in it. See
 * {@link #trainRotationOf} for exactly how that lines up with {@code applyRotation}.
 *
 * <h2>What is deliberately absent</h2>
 * No {@code hiddenBlocks()}. Assembling a contraption takes its blocks out of the world, so
 * they are not in world chunks and BlueMap cannot draw them twice. The anchor block left
 * behind - the bearing, the gantry shaft, the cart - really is still there and should keep
 * rendering as ordinary terrain.
 *
 * <p>No labels. A train has a name, but a windmill does not, and half-labelling reads worse
 * than not labelling at all.
 */
public final class ContraptionProvider implements SceneObjectProvider {

    private static final Logger LOGGER = LoggerFactory.getLogger("BlueMap3D/Create");

    /** FNV-1a's 64 bit offset basis. Same mixer and basis the ships addon uses. */
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;

    /** Create's own local-space offset, and therefore core's pivot. Never varies. */
    private static final Vec3 PIVOT = new Vec3(0.5, 0.5, 0.5);

    /** Basis vectors, sampled through {@code applyRotation} to recover its matrix. */
    private static final Vec3 UNIT_X = new Vec3(1, 0, 0);
    private static final Vec3 UNIT_Y = new Vec3(0, 1, 0);
    private static final Vec3 UNIT_Z = new Vec3(0, 0, 1);

    // -----------------------------------------------------------------------------
    // Bogey wheels
    // -----------------------------------------------------------------------------
    //
    // A bogey's wheels are drawn by Create's client-only BogeyRenderer, from an obj mesh,
    // never by the block model - the blockstate's only model is the plain rail-top piece,
    // shared by every bogey regardless of size. So a bogey meshed from its block state
    // alone comes out with a track on top of thin air. Attachments fill in what the
    // renderer would otherwise draw.
    //
    // A large bogey is not a scaled-up small one - StandardBogeyRenderer's two nested
    // renderers, $Small and $Large, draw entirely different part sets. Decompiled by
    // javap (see the notes below), $Small draws BOGEY_FRAME plus one SMALL_BOGEY_WHEELS
    // pair per axle; $Large never draws BOGEY_FRAME at all; it draws BOGEY_DRIVE (the
    // gearbox housing, standing where the frame would), BOGEY_DRIVE_BELT, BOGEY_PISTON,
    // one LARGE_BOGEY_WHEELS pair, and BOGEY_PIN. Both also draw a couple of plain
    // create:shaft blocks as visible connecting rod stubs; those are vanilla block
    // models rather than named partials and are left undrawn here as an accepted gap,
    // the same way this whole feature already accepts that a block-state mesh alone
    // cannot show them.
    //
    // Every model here is real geometry in Create's jar and read the normal way; nothing
    // Create-specific is on the classpath for them. Detecting a bogey block and reading
    // its axis needs no Create class either - the axis property Create's own
    // AbstractBogeyBlock exposes is just vanilla BlockStateProperties.HORIZONTAL_AXIS.

    /**
     * Bumped by hand when a release changes how a contraption's geometry is drawn without
     * changing the world data it is drawn from.
     *
     * <p>A carriage's {@link SceneObject#geometryVersion()} hashes its block states and
     * bogey styles, and the mesh URL carries that hash, so the browser caches a mesh body
     * per hash. A code change that moves an attachment - dropping a bogey frame onto its
     * axle, say - leaves every one of those inputs identical, so the URL does not move and
     * viewers keep the mesh they already have. That cost a whole debugging session: the
     * fix was correct on disk and the page kept showing the old geometry.
     *
     * <p>3: copycats are drawn in their materials. The block states are unchanged, so
     * without a bump a copycat already baked as a hole or a grey cube would keep that mesh
     * until its contraption next changed.
     */
    private static final long GEOMETRY_REVISION = 3L;

    /** File name of the per-dimension {@link SavedCache} the contraption cache is persisted in. */
    private static final String CONTRAPTION_DATA_NAME = "contraptions.dat";

    /** Entry layout version of {@link #CONTRAPTION_DATA_NAME}; see {@link #readContraption}. */
    private static final int CONTRAPTION_DATA_VERSION = 2;

    /**
     * Degrees per tick per RPM: Create's {@code KineticBlockEntity.convertToAngular},
     * {@code speed * 360 / 60 / 20}. The same constant {@link BearingProvider} quantises by.
     */
    private static final float RPM_DEGREES_PER_TICK = 0.3f;

    /** How far a live contraption may move from its saved sample before it is re-saved. */
    private static final double SAVE_POSITION_TOLERANCE_SQR = 1.0e-4;

    /**
     * How far a live per-tick step may differ from the saved one before it is re-saved. A
     * steady bearing's step is not bit-identical from tick to tick: {@code angle % 360} in
     * float rounds differently at different angles, by up to about {@code 1e-6} radians.
     * What noise gets through accumulates into the rotation, which
     * {@link #SAVE_ROTATION_TOLERANCE_DEGREES} then catches.
     */
    private static final double SAVE_STEP_TOLERANCE_RADIANS = 1.0e-5;

    /** How far a live rotation may drift from the saved sample's extrapolation before it is re-saved. */
    private static final double SAVE_ROTATION_TOLERANCE_DEGREES = 0.5;

    /** {@link #SAVE_ROTATION_TOLERANCE_DEGREES} as a bound on the dot product of two unit quaternions. */
    private static final double SAVE_ROTATION_TOLERANCE_DOT =
            Math.cos(Math.toRadians(SAVE_ROTATION_TOLERANCE_DEGREES) / 2.0);

    // Create's own two bogey BLOCKS. These are block ids, not block entity type ids, and
    // the difference has already cost one debugging session: Create registers a single
    // block entity type "create:bogey" shared by both blocks, and Steam 'n' Rails does the
    // same with "railways:bogey" across all twenty-two of its bogey blocks
    // (CRBlockEntities, validBlocks). A contraption's saved block entity tag carries that
    // type id in its "id" field, so an nbt dump of an assembled train reads "create:bogey"
    // or "railways:bogey" and looks like the block id while being nothing of the sort.
    // create:small_bogey and create:large_bogey are the real block ids - confirmed against
    // Create 6.0.8's own assets/create/blockstates/{small,large}_bogey.json and its
    // block.create.small_bogey lang key. Do not "correct" these to create:bogey.
    private static final ResourceLocation SMALL_BOGEY =
            new ResourceLocation("create", "small_bogey");
    private static final ResourceLocation LARGE_BOGEY =
            new ResourceLocation("create", "large_bogey");

    private static final ResourceLocation BOGEY_FRAME_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_frame");
    static final ResourceLocation SMALL_BOGEY_WHEEL_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_wheel");
    static final ResourceLocation LARGE_BOGEY_WHEEL_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_drive_wheel");
    private static final ResourceLocation BOGEY_DRIVE_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_drive");
    private static final ResourceLocation BOGEY_DRIVE_BELT_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_drive_belt");
    private static final ResourceLocation BOGEY_PISTON_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_drive_piston");
    static final ResourceLocation BOGEY_PIN_MODEL =
            new ResourceLocation("create", "block/track/bogey/bogey_drive_wheel_pin");

    // Where the parts sit relative to the bogey block, and how fast the wheels should
    // turn. Create's own placement lives in StandardBogeyRenderer, a client class a
    // dedicated server cannot load - so these are not read at runtime, but they are not a
    // guess either. They were decompiled with javap -c -p from that renderer's three
    // classes (the shared base, $Small and $Large), which is the exact arithmetic the
    // client itself uses to place every part relative to the bogey block's own position,
    // read at the render() call's angle parameter equal to 0 degrees (rest pose):
    //
    //   Small.render():  BOGEY_FRAME:          no translate (scale only)
    //                     SMALL_BOGEY_WHEELS:   translate(0, 0.75, +-1) then rotateX(angle),
    //                                           once per axle
    //   Large.render():  BOGEY_DRIVE:           no translate (scale only)
    //                     BOGEY_DRIVE_BELT:     no translate (scale + UV scroll only - the
    //                                           belt's motion is a texture animation, not
    //                                           a vertex one, so it is geometrically static)
    //                     BOGEY_PISTON:         translate(0, 0, 0.25 * sin(angle)) - a
    //                                           reciprocating slide, not a rotation
    //                     LARGE_BOGEY_WHEELS:   translate(0, 1.0, 0) then rotateX(angle),
    //                                           one axle only
    //                     BOGEY_PIN:            translate(0, 1, 0), rotateX(angle),
    //                                           translate(0, 0.25, 0), rotateX(-angle) - an
    //                                           eccentric crank pin that orbits the wheel
    //                                           centre without spinning itself, the trailing
    //                                           rotateX(-angle) being what cancels the
    //                                           self-rotation and leaves a pure translation
    //
    // All of these are in block units, in the model's own un-rotated (axis=z) frame - the
    // same frame every one of these obj models is authored in. If Create ever moves a
    // part, this is the place that has to follow; there is no live value to re-read.
    //
    // LARGE_BOGEY_WHEELS is a rotation (rotateX(angle) alone), so it is a Spin below.
    // BOGEY_PISTON's reciprocation is a slide along local Z (Oscillate) and BOGEY_PIN's
    // orbit-without-spin is a circle traced without turning the geometry itself (Orbit) -
    // core gained both motion kinds alongside Spin, so all three large moving parts now
    // animate. BOGEY_DRIVE_BELT is still attached static: its motion is a texture UV
    // scroll (shiftUVScrolling), not geometry, and stays out of scope the same way this
    // file already accepts that a block-state mesh alone cannot show the plain shaft
    // stubs Create's renderer also draws.
    //
    // All three motions are driven by the one wheel angle, so Oscillate's and Orbit's
    // period has to be derived from the wheel radius rather than guessed. The browser
    // computes a Spin's angle as travel / radius (radians), and that is by definition the
    // same "angle" Create's own render() feeds into the piston's sin(rad(angle)) and the
    // pin's rotateX(angle) - one shared float parameter in StandardBogeyRenderer$Large,
    // confirmed by javap. So setting period = WHEEL_RADIUS_LARGE makes
    // sin(travel / period) and the orbit's travel / period complete exactly one cycle per
    // wheel revolution, matching Create exactly - no separate period constant needed.
    //
    // Units: Create's own PISTON_STROKE and PIN_ORBIT_RADIUS below are read off the
    // decompiled render() in block units (0.25 for both), because that is the unit
    // SuperByteBuffer.translate uses. ModelAttachment.Oscillate's amplitude and Orbit's
    // pivot are documented in the model's own 0..16 space instead, the same space
    // WHEEL_RADIUS_LARGE is already in - so both get multiplied by 16 below, exactly the
    // inverse of VolumeMesher's nodeFor() dividing a Motion's figures back down by 16
    // when it bakes the node.
    //
    // Orbit is the subtle one, and it was got wrong once. The pin's circle is centred on
    // the wheel's own axle, which sits PIN_ORBIT_RADIUS below the pin's rest position -
    // that is what Orbit's pivot has to say, and saying it is not optional. An orbit that
    // states only a radius leaves the browser to guess which way round the axis the part
    // rests, and the only thing it can guess from is the axis; a guess made from the axis
    // is right for one of the four directions a bogey can be laid and wrong for the other
    // three, so the same pin orbited its axle on a bogey laid one way and a point beside
    // the axle on a bogey laid the other. With the pivot given, the browser turns the
    // pivot-to-pin vector itself and the phase matches the wheel's own crank for every
    // orientation, by construction.
    //
    // Do not "fix" the trailing rotateX(-angle) in Create's own pin transform - it belongs
    // there. translate(0,1,0) rotateX(angle) translate(0,0.25,0) rotateX(-angle) rotates
    // the crank arm to swing the pin's centre around a circle, then un-rotates by the same
    // angle so the pin itself never turns, only orbits - which is exactly Orbit's contract
    // and exactly why this is not a Spin. That cancellation is not an artefact of which
    // way the calls compose, either: written order and reversed order give the same pure
    // translation, differing only in which way round the circle it runs, and the wheel's
    // own translate(0,1,0) rotateX(angle) settles that - only the reversed reading spins
    // the wheel in place rather than swinging it around the block origin.
    //
    // Create's own figures are measured from a different origin than bogeyTransform's
    // block centre, so taken as written they hang the whole bogey in mid air above the
    // block. BOGEY_DROP is the correction, and it is applied to every part together: they
    // are one physical object, and giving them independent offsets once already let the
    // wheels move down while the frame stayed behind. BOGEY_DROP was tuned so a *_HEIGHT
    // constant of 0 reproduces SMALL_BOGEY_WHEELS' own raw translate exactly, which makes
    // every other *_HEIGHT below the raw translate above minus 0.75 - except FRAME_HEIGHT,
    // which needed an extra empirical nudge beyond that arithmetic, because bogey_frame.obj
    // carries its own baked-in vertical offset that no render() transform reveals. The four
    // new large-only constants are first-pass estimates from the arithmetic alone, without
    // that same visual nudge, because their meshes were not test-rendered for this change;
    // see the tuning table in the task report if one of them looks off by a fixed amount.
    // Package-private rather than private: BogeyStyles reuses BOGEY_DROP, WHEEL_AXIS,
    // WHEEL_RADIUS_SMALL and bogeyTransform for the railways medium family, which shares
    // this same coordinate convention and this same small wheel radius (see that class).
    static final float BOGEY_DROP = -0.75f;
    private static final float FRAME_HEIGHT = -0.5f;
    static final float SMALL_AXLE_HEIGHT = 0f;
    static final float SMALL_AXLE_SPACING = 1.0f;
    // 1.0 (Large's raw wheel translate) minus 0.75 (Small's, folded into BOGEY_DROP above).
    static final float LARGE_AXLE_HEIGHT = 0.25f;
    // BOGEY_DRIVE, BOGEY_DRIVE_BELT and BOGEY_PISTON's rest position all read raw
    // translate 0 - 0.75, the same arithmetic as LARGE_AXLE_HEIGHT above, and they share
    // one constant because they also share that raw origin.
    static final float BOGEY_DRIVE_HEIGHT = -0.75f;
    // BOGEY_PIN's angle-0 rest translate is 1.25 (1 + 0.25) - 0.75.
    static final float BOGEY_PIN_HEIGHT = 0.5f;

    // Create's own amplitude and crank throw, both in block units, straight off the
    // decompiled render(): translate(0, 0, 0.25 * sin(rad(angle))) for the piston, and
    // the 0.25 in translate(0, 0.25, 0) between the pin's two rotateX calls. Multiplied
    // by 16 below wherever ModelAttachment wants model-space (0..16) units instead.
    static final float PISTON_STROKE = 0.25f;
    static final float PIN_ORBIT_RADIUS = 0.25f;

    // Spin radius, likewise not readable from the client renderer - but AbstractBogeyBlock
    // itself (a normal, both-sides Block class, not the renderer) exposes
    // getWheelRadius(), and AbstractBogeyBlockEntity.animate() turns the wheel by exactly
    // 360 * distance / (2*pi*getWheelRadius()) degrees, which is the same
    // distance-over-radius relationship core's browser side uses. So rather than measuring
    // bogey_wheel.obj's rim by eye, these are that method's own constants
    // (getWheelRadius() returns radius/16, so radius alone is already in the model's own
    // 0..16 space Spin expects): 6.5 for every bogey but a large one, 12.5 for large.
    static final float WHEEL_RADIUS_SMALL = 6.5f;
    static final float WHEEL_RADIUS_LARGE = 12.5f;

    // bogey_wheel.obj is authored with both of an axle's wheels already mirrored across
    // its own local origin, so one attachment is one whole axle: the axle line passes
    // through that origin along the model's own local X, which is what the renderer spins
    // it about (rotateXDegrees).
    static final Vector3f WHEEL_PIVOT = new Vector3f(0f, 0f, 0f);
    static final Vector3f WHEEL_AXIS = new Vector3f(1f, 0f, 0f);

    /**
     * Create's own bogey style. Handled inline below rather than through
     * {@link BogeyStyles}, since its model names were already hardcoded here before that
     * table existed and there is nothing to gain by moving them.
     *
     * <p>A style's geometry is not data: it lives in a client-side renderer registered in
     * Java, so there is nothing on a server to read for any style but this one, whose
     * model names are hardcoded above, and whatever {@link BogeyStyles} knows about.
     * Anything neither of those recognises gets no parts at all rather than a guess,
     * because drawing one mod's frame and wheels onto another mod's bogey is worse than
     * drawing nothing: it is confidently wrong, and it hides the fact that the style is
     * unsupported.
     *
     * <p>Supporting another style means adding its model names to {@link BogeyStyles} (or
     * here, for Create's own), which needs that mod's assets read by hand - see that
     * class for why nothing here can be read off the mod itself at runtime.
     */
    private static final String STANDARD_BOGEY_STYLE = "create:standard";

    /**
     * {@code Contraption.updateTags}, reached by reflection once at class load.
     *
     * <p>A contraption keeps a block entity's data in two places, and only one of them can
     * be relied on. {@code Contraption.addBlock} stores the full saved tag on the
     * {@code StructureBlockInfo} <em>and</em> {@code BlockEntity.getUpdateTag()} in this
     * separate map - but a carriage's anchor bogey, the one at local {@code (0,0,0)}, comes
     * out with a null {@code nbt()} and an update tag all the same, confirmed by reading a
     * live carriage's own serialised {@code Blocks.BlockList} over rcon. So reading only
     * {@code nbt()} meant one of every carriage's two bogeys could never report a style at
     * all, and fell back to {@link #STANDARD_BOGEY_STYLE}.
     *
     * <p>Reflection because the field is {@code protected} with no accessor, and neither an
     * access transformer nor a subclass reaches it: Create is a {@code compileOnly}
     * dependency resolved from a published jar, and Java's {@code protected} only grants
     * access through a reference of the accessing subclass's own type. A one-time lookup
     * costs nothing per publish, and a failure degrades to the old behaviour rather than
     * throwing mid-collect.
     */
    private static final Field UPDATE_TAGS_FIELD = updateTagsField();

    /**
     * Entity classes whose rotation could not be sampled, so it is reported once each
     * rather than every interval for as long as the contraption exists.
     */
    private final Set<String> unrotatable = ConcurrentHashMap.newKeySet();

    /**
     * Per-carriage cached geometry, one map per level. Keyed on {@code train.id + carriage
     * index} rather than any entity id - see {@link #trainCarriages} - because that is the
     * only identity that survives the entity going away and coming back, and a server
     * restart besides.
     */
    private final Map<ServerLevel, Map<String, CarriageCache>> carriageCaches = new ConcurrentHashMap<>();

    /**
     * Per-contraption last live snapshot for the entity path, one map per level, keyed on
     * the same object id the contraption is published under. See the class header and
     * {@link #loadContraptions}.
     */
    private final Map<ServerLevel, LevelContraptions> contraptionCaches = new ConcurrentHashMap<>();

    private final CacheStore store;

    public ContraptionProvider(CacheStore store) {
        this.store = store;
    }

    @Override
    public String id() {
        return "create_contraptions";
    }

    @Override
    public Collection<? extends SceneObject> objects(ServerLevel level) {
        int maxBlocks = Config.MAX_BLOCKS_PER_OBJECT.get();
        List<SceneObject> out = new ArrayList<>();

        // CarriageContraptionEntity is excluded here, not just handled elsewhere: it is a
        // subclass of AbstractContraptionEntity, so without this exclusion a loaded carriage
        // would be reported twice - once here, once by trainCarriages below.
        List<? extends AbstractContraptionEntity> entities = level.getEntities(
                EntityTypeTest.forClass(AbstractContraptionEntity.class),
                e -> !(e instanceof CarriageContraptionEntity));
        LevelContraptions cache = contraptionCaches.computeIfAbsent(level, l -> loadContraptions(l, maxBlocks));
        long gameTime = level.getGameTime();
        Set<String> live = new HashSet<>();
        for (AbstractContraptionEntity entity : entities) {
            String objectId = entityObjectId(level, entity);
            live.add(objectId);
            SceneObject object = toSceneObject(level, entity, maxBlocks, objectId, cache, gameTime);
            if (object != null) {
                out.add(object);
            }
        }
        out.addAll(cachedContraptions(level, cache, live, gameTime));

        out.addAll(trainCarriages(level, maxBlocks));
        return out;
    }

    /**
     * This level's unloaded-contraption cache, filled from its {@link SavedCache} - see the
     * class header. Runs once per level per server start, on the first publish.
     *
     * <p>Every saved contraption is rebuilt here through {@link Contraption#fromNBT} and
     * {@link #buildGeometry}, the same pair a cold carriage goes through in
     * {@link #refreshCarriage}, so a restored contraption meshes exactly as a live one does.
     * The geometry version is the one that rebuild computes, not the saved one, so a release
     * that bumps {@link #GEOMETRY_REVISION} re-meshes restored contraptions too; a mismatch
     * marks the data dirty so the file catches up. A block whose mod is gone reads back as
     * air ({@code NbtUtils.readBlockState}), and a contraption type whose mod is gone throws
     * in {@code fromNBT}, which skips that entry - see {@link SavedCache#readEntries}.
     *
     * <p>Entries are saved eldest first, so reading them back into the bounded map keeps the
     * most recently seen ones when the ceiling has been lowered since.
     */
    private LevelContraptions loadContraptions(ServerLevel level, int maxBlocks) {
        SavedCache saved = store.open(level, CONTRAPTION_DATA_NAME, CONTRAPTION_DATA_VERSION);
        LevelContraptions cache = new LevelContraptions(saved);
        int[] restored = {0};
        saved.readEntries(tag -> readContraption(level, maxBlocks, tag), entry -> {
            restored[0]++;
            cache.entries.put(entry.getKey(), entry.getValue());
            if (entry.getValue().version != entry.getValue().storedVersion) {
                saved.setDirty();
            }
        });
        saved.writeWith(() -> writeContraptions(cache));
        LOGGER.debug("Restored {} cached contraptions for {}", restored[0], level.dimension().location());
        return cache;
    }

    /**
     * One saved entry. Every check that fails throws {@link SavedCache.Rejected} naming the
     * entry and the field, so a skipped entry always says why in the log.
     *
     * <p>Layout, version {@value #CONTRAPTION_DATA_VERSION}: {@code Id}, {@code Pos} (3
     * doubles), {@code Rot} (4 floats, x y z w), {@code Axis} (3 floats), {@code Step}
     * (float, radians per tick), {@code ChunkX}/{@code ChunkZ}, {@code Time} (game time of
     * the sample), {@code GeometryVersion}, and {@code Contraption}: the whole
     * {@link Contraption#writeNBT}{@code (false)} tag - see {@link #geometryTagOf}.
     */
    private static Map.Entry<String, ContraptionCache> readContraption(ServerLevel level, int maxBlocks,
                                                                     CompoundTag tag) {
        String objectId = tag.getString("Id");
        SavedCache.require(!objectId.isEmpty(), "contraption entry has no Id");
        String what = "contraption " + objectId;
        ListTag pos = tag.getList("Pos", Tag.TAG_DOUBLE);
        ListTag rot = tag.getList("Rot", Tag.TAG_FLOAT);
        ListTag axis = tag.getList("Axis", Tag.TAG_FLOAT);
        SavedCache.require(pos.size() == 3, what + ": Pos is not 3 doubles");
        SavedCache.require(rot.size() == 4, what + ": Rot is not 4 floats");
        SavedCache.require(axis.size() == 3, what + ": Axis is not 3 floats");
        SavedCache.require(tag.contains("Step", Tag.TAG_FLOAT), what + ": Step is missing or not a float");
        for (String key : new String[]{"ChunkX", "ChunkZ"}) {
            SavedCache.require(tag.contains(key, Tag.TAG_INT), what + ": " + key + " is missing or not an int");
        }
        for (String key : new String[]{"Time", "GeometryVersion"}) {
            SavedCache.require(tag.contains(key, Tag.TAG_LONG), what + ": " + key + " is missing or not a long");
        }
        SavedCache.require(tag.contains("Contraption", Tag.TAG_COMPOUND), what + ": Contraption is missing");

        Quaternionf rotation = new Quaternionf(rot.getFloat(0), rot.getFloat(1), rot.getFloat(2), rot.getFloat(3));
        Vector3f stepAxis = new Vector3f(axis.getFloat(0), axis.getFloat(1), axis.getFloat(2));
        float stepRadians = tag.getFloat("Step");
        SavedCache.require(rotation.isFinite() && rotation.lengthSquared() > 0f, what + ": Rot is not a rotation");
        SavedCache.require(stepAxis.isFinite() && stepAxis.lengthSquared() > 0f, what + ": Axis is not a direction");
        SavedCache.require(Float.isFinite(stepRadians), what + ": Step is not finite");

        CompoundTag contraptionTag = tag.getCompound("Contraption");
        String type = contraptionTag.getString("Type");
        SavedCache.require(ContraptionType.fromType(type) != null, what + ": unknown contraption type '" + type + "'");
        Contraption contraption;
        try {
            contraption = Contraption.fromNBT(level, contraptionTag, false);
        } catch (RuntimeException e) {
            throw new SavedCache.Rejected(what + ": Contraption.fromNBT failed", e);
        }
        CarriageGeometry geometry = buildGeometry(contraption, maxBlocks, "saved contraption " + objectId);
        SavedCache.require(geometry != null, what + ": rebuilt with " + contraption.getBlocks().size()
                + " blocks, which is nothing to draw or over the " + maxBlocks + " block limit");

        Pose pose = new Pose(new Vec3(pos.getDouble(0), pos.getDouble(1), pos.getDouble(2)),
                rotation.normalize(), new Spin(stepAxis, stepRadians), tag.getLong("Time"),
                tag.getInt("ChunkX"), tag.getInt("ChunkZ"));
        ContraptionCache cached = new ContraptionCache();
        cached.volume = geometry.volume();
        cached.version = geometry.version();
        cached.pose = pose;
        cached.savedPose = pose;
        cached.savedVersion = geometry.version();
        cached.storedVersion = tag.getLong("GeometryVersion");
        cached.contraptionTag = contraptionTag;
        cached.handover = true;
        return Map.entry(objectId, cached);
    }

    /** Every entry with a saved sample, eldest first. See {@link #readContraption} for the layout. */
    private static ListTag writeContraptions(LevelContraptions cache) {
        ListTag list = new ListTag();
        for (Map.Entry<String, ContraptionCache> entry : cache.entries.entrySet()) {
            ContraptionCache cached = entry.getValue();
            Pose pose = cached.savedPose;
            if (pose == null || cached.contraptionTag == null) {
                continue;
            }
            CompoundTag tag = new CompoundTag();
            tag.putString("Id", entry.getKey());
            ListTag pos = new ListTag();
            pos.add(DoubleTag.valueOf(pose.position().x));
            pos.add(DoubleTag.valueOf(pose.position().y));
            pos.add(DoubleTag.valueOf(pose.position().z));
            tag.put("Pos", pos);
            ListTag rot = new ListTag();
            rot.add(FloatTag.valueOf(pose.rotation().x));
            rot.add(FloatTag.valueOf(pose.rotation().y));
            rot.add(FloatTag.valueOf(pose.rotation().z));
            rot.add(FloatTag.valueOf(pose.rotation().w));
            tag.put("Rot", rot);
            ListTag axis = new ListTag();
            axis.add(FloatTag.valueOf(pose.spin().axis().x));
            axis.add(FloatTag.valueOf(pose.spin().axis().y));
            axis.add(FloatTag.valueOf(pose.spin().axis().z));
            tag.put("Axis", axis);
            tag.putFloat("Step", pose.spin().radiansPerTick());
            tag.putInt("ChunkX", pose.chunkX());
            tag.putInt("ChunkZ", pose.chunkZ());
            tag.putLong("Time", pose.sampledAtGameTime());
            tag.putLong("GeometryVersion", cached.savedVersion);
            tag.put("Contraption", cached.contraptionTag);
            list.add(tag);
        }
        return list;
    }

    /**
     * Publishes every cached contraption with no live entity this pass, for as long as its
     * entity could still exist unseen - see the class header.
     *
     * <p>An entry is dropped only when the entity manager itself says that the entity, if it
     * existed, would have been in this pass's {@code getEntities} result: the chunk it was
     * last stored in has its entities loaded ({@link ServerLevel#areEntitiesLoaded}, status
     * {@code LOADED}, set in the same step that adds them) and that chunk's entity
     * visibility is {@code TICKING} ({@link ServerLevel#isNaturalSpawningAllowed(ChunkPos)},
     * which is exactly {@code PersistentEntitySectionManager.canPositionTick}). An entity
     * added to a section with an accessible visibility is tracked at once, and
     * {@code getEntities} reads the tracked set, so in that state an absent entity really is
     * gone: disassembled, destroyed or carried off.
     *
     * <p>Both inputs are the entity manager's own state. Whether the chunk is present in
     * {@code ServerChunkCache} is deliberately not one of them: that is the chunk holder's
     * ticket level, a different subsystem whose changes reach the entity manager through
     * {@code ChunkHolder.updateFutures} and, on promotion, a task queued on the main thread
     * executor, so the two are not guaranteed to agree at every publish. A chunk that is
     * merely accessible ({@code TRACKED}, at the edge of a player's range) is also kept
     * rather than judged - there is no public query for that visibility - so a contraption
     * taken apart there is dropped once its chunk next entity-ticks. Nothing here loads
     * anything.
     *
     * <p>Iterated through a copy of the entry set, which in an access-ordered map does not
     * count as an access: an unloaded contraption ages towards eviction from the moment it
     * was last seen live, however often it is published from here.
     */
    private Collection<SceneObject> cachedContraptions(ServerLevel level, LevelContraptions cache,
                                                       Set<String> live, long gameTime) {
        if (cache.entries.isEmpty()) {
            return List.of();
        }
        List<SceneObject> out = new ArrayList<>();
        for (Map.Entry<String, ContraptionCache> entry : new ArrayList<>(cache.entries.entrySet())) {
            String objectId = entry.getKey();
            if (live.contains(objectId)) {
                continue;
            }
            ContraptionCache cached = entry.getValue();
            Pose pose = cached.pose;
            ChunkPos chunk = new ChunkPos(pose.chunkX(), pose.chunkZ());
            boolean entitiesLoaded = level.areEntitiesLoaded(chunk.toLong());
            boolean entitiesTicking = level.isNaturalSpawningAllowed(chunk);
            if (entitiesLoaded && entitiesTicking) {
                cache.remove(objectId, "its chunk " + chunk + " has its entities loaded and ticking, and the entity is not there");
                continue;
            }
            cached.liveRotation = null;
            cached.handover = true;
            if (!cached.fromCache) {
                cached.fromCache = true;
                LOGGER.debug("Contraption {} has no live entity; publishing it from the cache "
                        + "(chunk {}: entities loaded {}, ticking {})", objectId, chunk, entitiesLoaded, entitiesTicking);
            }
            out.add(sceneObjectOf(objectId, cached.volume, cached.version, pose.position(),
                    pose.rotationAt(gameTime), level.dimension(), angularVelocityOf(pose.spin())));
        }
        return out;
    }

    /**
     * Snapshots one non-carriage contraption, or {@code null} if there is nothing to draw
     * for it.
     *
     * <p>Everything is read now rather than through the live entity. Core calls
     * {@link SceneObject#position()} and the rest on the server thread in the same pass
     * that builds this list, so a live read would be safe - but a snapshot means the
     * position, rotation and version a single publish reports are all from one instant,
     * which a live read does not guarantee if a tick lands in between.
     *
     * <p>The same snapshot is written to {@code cache} under {@code objectId}, so the
     * contraption can go on being published once its chunk unloads - see
     * {@link #cachedContraptions}. A live entity with nothing to draw drops its entry
     * instead, so a stale cached pose never stands in for one that is really there.
     *
     * <p>The saved sample only moves when {@link #differsFromSaved} says a restart would
     * otherwise restore the wrong thing, and only then is the data marked dirty. The
     * contraption's blocks are serialised for it only when the geometry version has moved
     * since they last were, which for most contraptions is once.
     */
    private SceneObject toSceneObject(ServerLevel level, AbstractContraptionEntity entity, int maxBlocks,
                                      String objectId, LevelContraptions cache, long gameTime) {
        if (entity.isRemoved()) {
            // Create discards a contraption entity when it disassembles. Nothing left to read.
            cache.remove(objectId, "its entity is removed");
            return null;
        }
        Contraption contraption = entity.getContraption();
        if (contraption == null) {
            // The window between the entity existing and its contraption being attached.
            cache.remove(objectId, "its entity has no contraption");
            return null;
        }
        CarriageGeometry geometry = buildGeometry(contraption, maxBlocks, entity.blockPosition());
        if (geometry == null) {
            cache.remove(objectId, "it has nothing to draw or is over the block limit");
            return null;
        }

        // Create stores block positions already relative to the anchor, which is exactly
        // what BlockVolume.of wants. Nothing to rebase.
        Vec3 position = entity.getAnchorVec().add(PIVOT);
        Quaternionf rotation = rotationOf(entity);
        ResourceKey<Level> dimension = level.dimension();

        // The entity's own chunk, not the one under the published position: the anchor
        // plus PIVOT can sit across a chunk border from the entity, and the entity is
        // stored, unloaded and loaded with the chunk it is actually in.
        ChunkPos chunk = entity.chunkPosition();
        ContraptionCache cached = cache.entries.get(objectId);
        if (cached == null) {
            cached = new ContraptionCache();
            cache.entries.put(objectId, cached);
        }
        Spin spin = confirmedSpin(cached, spinOf(entity, rotation), rotation, gameTime);

        cached.volume = geometry.volume();
        cached.version = geometry.version();
        if (cached.fromCache) {
            cached.fromCache = false;
            LOGGER.debug("Contraption {} is live again", objectId);
        }
        if (holdsCachedSpin(cached)) {
            Pose held = cached.pose;
            return sceneObjectOf(objectId, geometry.volume(), geometry.version(), held.position(),
                    held.rotationAt(gameTime), dimension, angularVelocityOf(held.spin()));
        }
        if (cached.handover) {
            cached.handover = false;
            LOGGER.debug("Contraption {} handed over from its cached spin to the live one", objectId);
        }
        Pose pose = new Pose(position, rotation, spin, gameTime, chunk.x, chunk.z);
        cached.pose = pose;
        if (differsFromSaved(cached, pose, geometry.version())) {
            if (cached.contraptionTag == null || cached.savedVersion != geometry.version()) {
                cached.contraptionTag = geometryTagOf(contraption);
            }
            cached.savedPose = pose;
            cached.savedVersion = geometry.version();
            cache.saved.setDirty();
        }

        return sceneObjectOf(objectId, geometry.volume(), geometry.version(), position, rotation, dimension,
                angularVelocityOf(pose.spin()));
    }

    /**
     * Whether a restart restoring {@code cached}'s saved sample would restore something
     * other than {@code live}: different blocks, chunk, axis or position, a step outside
     * {@link #SAVE_STEP_TOLERANCE_RADIANS}, or a rotation the saved sample's own
     * extrapolation no longer predicts to within {@link #SAVE_ROTATION_TOLERANCE_DEGREES}.
     * A bearing turning steadily stays within both for many minutes on one sample, so it
     * is not re-saved every publish.
     */
    private static boolean differsFromSaved(ContraptionCache cached, Pose live, long version) {
        Pose saved = cached.savedPose;
        if (saved == null || cached.contraptionTag == null || cached.savedVersion != version
                || saved.chunkX() != live.chunkX() || saved.chunkZ() != live.chunkZ()
                || !saved.spin().axis().equals(live.spin().axis())
                || Math.abs(saved.spin().radiansPerTick() - live.spin().radiansPerTick()) > SAVE_STEP_TOLERANCE_RADIANS
                || saved.position().distanceToSqr(live.position()) > SAVE_POSITION_TOLERANCE_SQR) {
            return true;
        }
        Quaternionf predicted = saved.rotationAt(live.sampledAtGameTime());
        return Math.abs(predicted.dot(live.rotation())) < SAVE_ROTATION_TOLERANCE_DOT;
    }

    /**
     * The contraption as {@link Contraption#writeNBT}{@code (false)} writes it, whole - the
     * same tag an entity saves it in, and so exactly what {@link Contraption#fromNBT} is
     * built to read. Not trimmed to the block list: {@code fromNBT} itself needs more than
     * that ({@code new ContraptionWorld} reads {@code bounds}, which only
     * {@code BoundsFront} restores, and throws without it), and subclasses read their own
     * keys in {@code readNBT} ({@code BearingContraption}'s {@code Facing} and
     * {@code Sails}, for one). The cost is size: inventories, fluids and actor data are
     * written too. {@code null} if the contraption cannot be written, which leaves it out
     * of the saved data.
     */
    private static CompoundTag geometryTagOf(Contraption contraption) {
        try {
            return contraption.writeNBT(false);
        } catch (RuntimeException e) {
            LOGGER.debug("Could not serialise a contraption for saving; it will not survive a restart. {}",
                    e.toString());
            return null;
        }
    }

    /**
     * The object id of an entity-path contraption.
     *
     * <p>The dimension goes in the id because a carriage spanning a portal exists as one
     * entity per dimension, and those two entities are restored from a single shared
     * serialised tag - so they carry the same uuid. Core keys objects on provider and id
     * alone, so without this they would collide: one mesh, and the carriage flickering
     * between two dimensions at the publish rate. Namespace included: two mods can both
     * call a dimension "the_nether".
     */
    private static String entityObjectId(ServerLevel level, AbstractContraptionEntity entity) {
        ResourceLocation dim = level.dimension().location();
        return dim.getNamespace() + "/" + dim.getPath() + "/" + entity.getUUID();
    }

    /**
     * The per-tick rotation step a cached contraption is turned by while its chunk is
     * unloaded, or {@link Spin#NONE}.
     *
     * <p>Only a {@link ControlledContraptionEntity} with a rotation axis turns: a bearing,
     * windmill or clockwork hand. Its {@code getAngle(partialTicks)} returns {@code angle}
     * at 1 and {@code prevAngle} at 0 ({@code AngleHelper.angleLerp} at zero is its start
     * value), and its {@code tickContraption} sets {@code prevAngle = angle} before the
     * bearing's block entity, which ticks after entities, sets the new {@code angle}. So by
     * the time core publishes, at the end of the server tick, the two samples are exactly
     * one tick's advance apart - the same difference Create keeps in its {@code protected}
     * {@code angleDelta}, which has no getter. {@link Mth#wrapDegrees} folds the one tick in
     * every turn where the bearing takes {@code angle % 360} back to the real advance. A
     * stalled or idle bearing has {@code angle == prevAngle}, so its step is zero and it is
     * kept frozen.
     *
     * <p>The magnitude comes from those two angles, exact to the float, rather than from
     * the rotations: recovering a fraction of a degree from the difference of two float
     * quaternions loses most of its precision, and the error then accumulates every tick.
     * Only the direction is read off the rotations, as the sign of
     * {@code rotation(1) * rotation(0)^-1} about the axis. That keeps the step in whatever
     * handedness {@code VecHelper.rotate} uses, with no assumption about it, so it is
     * guaranteed to turn the same way {@link #rotationOf} already sees the contraption turn.
     *
     * <p>Pistons, pulleys and gantries carry a null axis, and a minecart contraption is not
     * a controlled one at all; they get no step and are published at their last pose.
     *
     * <p>The step is clamped to {@link #maxRadiansPerTick}, and is only a candidate until
     * {@link #confirmedSpin} has seen the contraption actually turn by it.
     */
    private Spin spinOf(AbstractContraptionEntity entity, Quaternionf current) {
        Spin raw = rawSpinOf(entity, current);
        float max = maxRadiansPerTick();
        if (Math.abs(raw.radiansPerTick()) > max) {
            return new Spin(raw.axis(), Math.copySign(max, raw.radiansPerTick()));
        }
        return raw;
    }

    /**
     * Create's own ceiling on any kinetic speed, {@code CKinetics.maxRotationSpeed} (256 RPM
     * by default), as radians per tick. A bearing cannot turn its contraption faster, so a
     * step beyond it is a sampling artefact. Falls back to the default if Create's server
     * config is not readable.
     */
    private static float maxRadiansPerTick() {
        int rpm;
        try {
            rpm = AllConfigs.server().kinetics.maxRotationSpeed.get();
        } catch (RuntimeException e) {
            rpm = 256;
        }
        return (float) Math.toRadians(rpm * RPM_DEGREES_PER_TICK);
    }

    /**
     * The step a live sample is published and cached with: {@code candidate} only once the
     * contraption has actually been seen turning by it, otherwise the previously confirmed
     * step, or none.
     *
     * <p>A freshly loaded {@link ControlledContraptionEntity} has its {@code angle} from
     * nbt but {@code prevAngle} still at its default of 0 until its first
     * {@code tickContraption} - and entities are loaded at the end of the level tick, after
     * entities have ticked, so the first publish sees exactly that state. Its
     * {@code getAngle(1) - getAngle(0)} is then the whole angle, up to 180 degrees "per
     * tick", which drawn as a rate is a windmill spinning hundreds of RPM for one interval.
     * An entity in a chunk that is loaded but not entity-ticking keeps that state for as
     * long as it stays there. So a non-zero candidate is accepted only when two
     * consecutive live samples agree on it: the same step both times, and the previous
     * sample's rotation turned on by that step for the ticks in between landing on this
     * sample's rotation. A zero candidate - stopped or stalled - is believed at once.
     *
     * <p>{@link ContraptionCache#spinConfirmed} records whether this sample's step was
     * measured (confirmed, or zero) rather than carried over.
     */
    private static Spin confirmedSpin(ContraptionCache cached, Spin candidate, Quaternionf rotation, long gameTime) {
        Spin confirmed;
        cached.spinConfirmed = true;
        if (candidate.radiansPerTick() == 0f) {
            confirmed = Spin.NONE;
        } else if (cached.liveRotation != null && gameTime > cached.liveTime
                && cached.liveCandidate.axis().equals(candidate.axis())
                && Math.abs(cached.liveCandidate.radiansPerTick() - candidate.radiansPerTick()) <= SAVE_STEP_TOLERANCE_RADIANS
                && turnsInto(cached.liveRotation, candidate, gameTime - cached.liveTime, rotation)) {
            confirmed = candidate;
        } else {
            cached.spinConfirmed = false;
            confirmed = cached.liveRotation != null && cached.pose != null ? cached.pose.spin() : Spin.NONE;
        }
        cached.liveRotation = rotation;
        cached.liveTime = gameTime;
        cached.liveCandidate = candidate;
        return confirmed;
    }

    /**
     * Whether a live entity is still published from its cached pose. A contraption that was
     * turning while cached goes on turning from that pose, at that step, until its entity's
     * own step is measured - {@link #confirmedSpin} - so the picture changes hands once,
     * from the extrapolated angle to the real one, with no standstill in between. An entity
     * whose chunk is loaded but not entity-ticking never confirms and stays held, the same
     * as while it was unloaded.
     */
    private static boolean holdsCachedSpin(ContraptionCache cached) {
        return cached.handover && !cached.spinConfirmed
                && cached.pose != null && cached.pose.spin().radiansPerTick() != 0f;
    }

    /**
     * Whether {@code from}, turned by {@code spin} for {@code ticks}, lands on {@code to}:
     * within a degree, plus 2% of the turn for the float rounding Create's own
     * {@code angle % 360} accumulates.
     */
    private static boolean turnsInto(Quaternionf from, Spin spin, long ticks, Quaternionf to) {
        double turn = (double) spin.radiansPerTick() * ticks;
        Quaternionf predicted = new Quaternionf()
                .rotationAxis((float) (turn % (2.0 * Math.PI)), spin.axis()).mul(from);
        double tolerance = Math.toRadians(1.0) + 0.02 * Math.abs(turn);
        double error = 2.0 * Math.acos(Math.min(1.0, Math.abs(predicted.dot(to))));
        return error <= tolerance;
    }

    /** {@link #spinOf} before the speed ceiling is applied. */
    private Spin rawSpinOf(AbstractContraptionEntity entity, Quaternionf current) {
        if (!(entity instanceof ControlledContraptionEntity controlled)) {
            return Spin.NONE;
        }
        Direction.Axis axis = controlled.getRotationAxis();
        if (axis == null) {
            return Spin.NONE;
        }
        float degrees = Mth.wrapDegrees(controlled.getAngle(1f) - controlled.getAngle(0f));
        if (degrees == 0f || !Float.isFinite(degrees)) {
            return Spin.NONE;
        }
        Vector3f unit = new Vector3f(
                axis == Direction.Axis.X ? 1f : 0f,
                axis == Direction.Axis.Y ? 1f : 0f,
                axis == Direction.Axis.Z ? 1f : 0f);
        Quaternionf step = new Quaternionf(current).mul(rotationOf(entity, 0f).conjugate());
        // A quaternion and its negation are the same rotation, and which one rotationOf's
        // matrix conversion produces is arbitrary, so the sign of w is folded in.
        float along = (step.x * unit.x + step.y * unit.y + step.z * unit.z) * Math.signum(step.w);
        if (along == 0f) {
            return Spin.NONE;
        }
        return new Spin(unit, Math.copySign((float) Math.toRadians(Math.abs(degrees)), along));
    }

    /**
     * The angular velocity the browser turns a bearing-driven contraption at, or
     * {@code null} for none - see {@link SceneObject#angularVelocity()}.
     *
     * <p>Quantised to whole RPM exactly the way {@link BearingProvider} quantises its cap -
     * {@code round(degreesPerTick / 0.3)}, then {@code rpm * PI / 30} radians per second -
     * so the sails and the cap beside them are turned by the browser at the same rate. The
     * phase stays honest without the fraction: every sample the browser receives is the
     * real angle (or, unloaded, {@link Pose#rotationAt}'s extrapolation of the raw step),
     * and the browser glides onto it. Below half an RPM this is {@code null} and the object
     * goes back to plain interpolation, the same threshold at which the cap stops.
     *
     * <p>The axis and sign are {@link Spin}'s own, the same {@link Pose#rotationAt} turns
     * by - a world-space axis applied on the left of the rotation - which is also what the
     * API's world-space axis means, so the browser's continuous turn and the server's
     * extrapolation of an unloaded entry run the same way. The browser starts from each
     * sample afresh, so an unloaded entry's already-advanced rotation is not advanced twice.
     * The conversion from ticks assumes 20 per second; see the API on what a slower server
     * looks like.
     */
    private static AngularVelocity angularVelocityOf(Spin spin) {
        float radiansPerTick = spin.radiansPerTick();
        if (radiansPerTick == 0f) {
            return null;
        }
        // Signed before rounding, as the cap does: Math.round breaks a .5 tie upwards, so
        // rounding the magnitude instead would disagree with the cap for negative rates.
        long rpm = Math.round(Math.toDegrees(radiansPerTick) / RPM_DEGREES_PER_TICK);
        if (rpm == 0) {
            return null;
        }
        return new AngularVelocity(spin.axis(), (float) (rpm * Math.PI / 30.0));
    }

    /**
     * Walks {@code Create.RAILWAYS.trains} rather than any entity list, so a train carries
     * on being drawn while every one of its carriages is between ticking chunks - see the
     * class header.
     *
     * <p>Position and rotation are read straight off {@link Carriage.DimensionalCarriageEntity}'s
     * public fields, which Create itself keeps current every tick with no entity involved
     * (see {@code Carriage.updateContraptionAnchors}). Only the block geometry needs an
     * entity at all, and even that has a fallback - see {@link #refreshCarriage}.
     */
    private Collection<SceneObject> trainCarriages(ServerLevel level, int maxBlocks) {
        Map<String, CarriageCache> cache = carriageCaches.computeIfAbsent(level, l -> new ConcurrentHashMap<>());
        Set<String> stillPresent = new HashSet<>();
        List<SceneObject> out = new ArrayList<>();

        // Copied rather than iterated live: tickTrains can add or remove trains from this
        // same map, and while that never happens concurrently with a publish (both run on
        // the server thread), a snapshot is one comparison cheaper than reasoning about it.
        for (Train train : new ArrayList<>(Create.RAILWAYS.trains.values())) {
            List<Carriage> carriages = train.carriages;
            for (int index = 0; index < carriages.size(); index++) {
                Carriage carriage = carriages.get(index);
                Carriage.DimensionalCarriageEntity dimensional = carriage.getDimensionalIfPresent(level.dimension());
                if (dimensional == null) {
                    // This carriage has never travelled through this dimension. The normal
                    // case: most carriages only ever exist in one.
                    continue;
                }
                Vec3 positionAnchor = dimensional.positionAnchor;
                if (positionAnchor == null || dimensional.rotationAnchors == null) {
                    // Not yet initialised - the window between a carriage entering a
                    // dimension and its first travel() call computing an anchor.
                    continue;
                }
                Vec3 leading = dimensional.rotationAnchors.getFirst();
                Vec3 trailing = dimensional.rotationAnchors.getSecond();
                if (leading == null || trailing == null) {
                    continue;
                }

                String key = train.id + "#" + index;
                stillPresent.add(key);
                CarriageCache entry = cache.computeIfAbsent(key, k -> new CarriageCache());
                refreshCarriage(level, carriage, dimensional, entry, maxBlocks, train.id, index);
                if (entry.volume == null) {
                    // Never successfully seeded - an oversized contraption, or a carriage
                    // whose entity nbt could not be read. Logged inside refreshCarriage.
                    continue;
                }

                Vec3 position = positionAnchor.add(0, 0.5, 0);
                Quaternionf rotation = trainRotationOf(leading, trailing, entry.initialYawDegrees);
                ResourceLocation dim = level.dimension().location();
                String objectId = dim.getNamespace() + "/" + dim.getPath() + "/" + train.id + "/" + index;
                out.add(sceneObjectOf(objectId, entry.volume, entry.version, position, rotation, level.dimension(),
                        null));
            }
        }

        // A carriage's cache entry outlives the carriage itself only as long as the train
        // is still reporting it - drop anything that was not touched this pass, whether
        // because its train disbanded or because the train got shorter.
        cache.keySet().retainAll(stillPresent);
        return out;
    }

    /**
     * Brings one carriage's cached geometry up to date, either from its live entity or -
     * only on a cache miss - from the persisted contraption nbt {@link Carriage#write}
     * exposes.
     *
     * <p>A live entity is always trusted over the cache: it is definitionally current, and
     * re-reading it is cheap (a map already held by the contraption). The nbt fallback is
     * the opposite - a deep tag copy plus a full {@link Contraption#fromNBT} - so it runs at
     * most once per carriage per cold start, gated by {@link CarriageCache#seeded}. Blocks
     * cannot go stale while a carriage has no live entity: they are not in world chunks, and
     * nothing but a live {@code CarriageContraptionEntity} can mutate them (a door opened, a
     * bogey wrenched). So once seeded, a cold carriage's cache is simply left alone.
     */
    private void refreshCarriage(ServerLevel level, Carriage carriage, Carriage.DimensionalCarriageEntity dimensional,
                                  CarriageCache entry, int maxBlocks, UUID trainId, int index) {
        CarriageContraptionEntity live = dimensional.entity == null ? null : dimensional.entity.get();
        if (live != null && !live.isRemoved() && live.getContraption() != null) {
            CarriageGeometry geometry = buildGeometry(live.getContraption(), maxBlocks,
                    "train " + trainId + " carriage " + index);
            if (geometry != null) {
                entry.volume = geometry.volume();
                entry.version = geometry.version();
                entry.seeded = true;
            }
            entry.initialYawDegrees = live.getInitialYaw();
            return;
        }

        if (entry.seeded) {
            return;
        }
        // Cold miss: no live entity has ever been read for this carriage this session, and
        // there may never be one - a train parked outside any ticking chunk since the
        // server started. Carriage.write() re-serialises from a live entity when one
        // exists, or hands back whatever was last persisted otherwise; either way the
        // "Entity" tag it produces is the same one Create's own respawn path reads.
        entry.seeded = true;
        CompoundTag entityTag = carriage.write(new DimensionPalette()).getCompound("Entity");
        if (entityTag.isEmpty()) {
            return;
        }
        CompoundTag contraptionTag = entityTag.getCompound("Contraption");
        Contraption contraption = Contraption.fromNBT(level, contraptionTag, false);
        CarriageGeometry geometry = buildGeometry(contraption, maxBlocks,
                "train " + trainId + " carriage " + index);
        if (geometry != null) {
            entry.volume = geometry.volume();
            entry.version = geometry.version();
        }

        // "InitialOrientation" is the one field of an OrientedContraptionEntity's pose that
        // getInitialYaw() cannot recompute without an entity - it is synched data, not
        // derived from anything else. It is however set once at assembly and never again,
        // so reading it cold, here, is exactly as accurate as reading it live. Falls back to
        // SOUTH, the same default OrientedContraptionEntity.getInitialYaw() itself uses when
        // there is no value at all.
        Direction initialOrientation = Direction.SOUTH;
        String orientationName = entityTag.getString("InitialOrientation");
        if (!orientationName.isEmpty()) {
            try {
                initialOrientation = Direction.valueOf(orientationName);
            } catch (IllegalArgumentException ignored) {
                // Unrecognised value; keep the SOUTH default.
            }
        }
        entry.initialYawDegrees = initialOrientation.toYRot();
    }

    /**
     * Builds the {@link SceneObject} both contraption paths return, differing in id and in
     * {@code angularVelocity}, which a carriage never has.
     */
    private static SceneObject sceneObjectOf(String objectId, Supplier<BlockVolume> volume, long version,
                                              Vec3 position, Quaternionf rotation, ResourceKey<Level> dimension,
                                              AngularVelocity angularVelocity) {
        return new SceneObject() {
            @Override
            public AngularVelocity angularVelocity() {
                return angularVelocity;
            }

            @Override
            public String id() {
                return objectId;
            }

            @Override
            public BlockVolume geometry() {
                // Core only calls this when geometryVersion() has moved, so this is where
                // the volume - and any copycat appearance in it - is actually built.
                return volume.get();
            }

            @Override
            public long geometryVersion() {
                return version;
            }

            @Override
            public Vec3 position() {
                return position;
            }

            @Override
            public Quaternionf rotation() {
                return rotation;
            }

            @Override
            public ResourceKey<Level> dimension() {
                return dimension;
            }
        };
    }

    /**
     * Builds one contraption's block volume, version and bogey attachments, or returns
     * {@code null} if there is nothing to draw or too much of it.
     *
     * <p>Takes the contraption rather than just its block map because a bogey's style is not
     * in the block map at all for every bogey - see {@link #UPDATE_TAGS_FIELD}.
     *
     * <p>Shared by the live entity path and both branches of the train path, so a carriage
     * meshes identically regardless of which one supplied its blocks. Both paths reach the
     * same two nbt sources: {@code Contraption.readNBT} refills {@code updateTags} from the
     * persisted {@code UpdateTag} exactly as assembly filled it from the live block entity.
     */
    private static CarriageGeometry buildGeometry(Contraption contraption, int maxBlocks, Object logLabel) {
        Map<BlockPos, StructureTemplate.StructureBlockInfo> source = contraption.getBlocks();
        if (source == null || source.isEmpty()) {
            return null;
        }
        if (source.size() > maxBlocks) {
            // Not politeness. Core refuses to mesh an oversized volume and returns an
            // empty mesh, which its tracker then declines to cache - so the object is
            // re-baked, in full, every publish interval for as long as it exists.
            // Skipping it here costs one comparison instead.
            //
            // The comparison is against the raw block count while core's limit applies to
            // the volume's count, which excludes air. That is conservative in the safe
            // direction: this can only refuse slightly early, never slightly late.
            //
            // Debug rather than warn, and deliberately not deduplicated: this runs every
            // publish interval for a live contraption, so a warn would be the same spam
            // the guard exists to stop, and the obvious fix - remembering which ones were
            // reported - is a set that grows for the life of the server. A cold-start
            // carriage only ever reaches here once regardless, since its cache is not
            // retried after the first attempt - see CarriageCache.seeded.
            LOGGER.debug("Skipping a {} block contraption at {}, over the {} block limit",
                    source.size(), logLabel, maxBlocks);
            return null;
        }

        Map<BlockPos, BlockState> blocks = new HashMap<>(source.size());
        List<ModelAttachment> attachments = new ArrayList<>();
        Map<BlockPos, CompoundTag> updateTags = updateTagsOf(contraption);
        // The blocks whose look lives in their block entity - copycats - with the tag to
        // read it from. Collected here and resolved later, in the volume supplier; see below.
        List<AppearanceInput> appearanceInputs = new ArrayList<>();
        long version = FNV_OFFSET;
        for (Map.Entry<BlockPos, StructureTemplate.StructureBlockInfo> entry : source.entrySet()) {
            BlockPos pos = entry.getKey();
            BlockState state = entry.getValue().state();
            blocks.put(pos, state);
            // Folded commutatively, because a HashMap's iteration order is not a promise
            // and an order-sensitive hash would re-mesh a contraption that merely rehashed.
            // Each entry is seeded with its position first: without that, two identical
            // states at different positions cancel each other out, and any change with an
            // even number of matching blocks - a pair of doors opening - is invisible.
            version ^= mix(mix(FNV_OFFSET, pos.asLong()), Block.getId(state));
            // The bogey style is folded in as well as the block state. It lives in the
            // block entity nbt rather than the blockstate, so unlike everything else about
            // an attachment it can change without the state changing - a wrenched bogey
            // keeps its block and swaps its style, and without this the carriage would
            // keep whatever geometry it was first baked with.
            String style = bogeyStyleOf(updateTags.get(pos), entry.getValue());
            version ^= mix(mix(FNV_OFFSET, pos.asLong()), style.hashCode());
            addBogeyAttachments(pos, entry.getValue(), style, attachments);

            if (BlueMap3D.hasAppearance(state)) {
                // A copycat's skin is in its block entity, not its state, so it has to be
                // in the version too: re-skinning one leaves every input above untouched,
                // and without this the carriage would keep the mesh it was first baked
                // with. Same position seeding as above, for the same reason.
                //
                // The update tag is asked before the block info's own nbt, as for bogeys
                // and for the same reason - see UPDATE_TAGS_FIELD - and the fallback covers
                // a contraption whose reflection failed or whose block has no update tag.
                CompoundTag tag = updateTags.get(pos);
                if (tag == null || tag.isEmpty()) {
                    tag = entry.getValue().nbt();
                }
                if (tag == null) {
                    tag = new CompoundTag();
                }
                version ^= mix(mix(FNV_OFFSET, pos.asLong()), BlueMap3D.appearanceFingerprint(state, tag));
                appearanceInputs.add(new AppearanceInput(pos, state, tag));
            }
        }
        version = mix(version, source.size());
        version = mix(version, GEOMETRY_REVISION);

        // Not built here. This method runs every publish interval for every contraption,
        // but a volume is only wanted when the version above has changed, which is when
        // core calls SceneObject.geometry(). Resolving a copycat reads its shape and walks
        // its material, so the work is deferred to that moment and memoized: a carriage
        // whose bake comes out empty is asked again every interval, and must not re-resolve
        // every time.
        //
        // The supplier closes over the block map, the attachments and the handled blocks'
        // tags - never over the Contraption. A cold carriage's cache entry outlives the
        // Contraption it was read from, and holding it here would keep that and its
        // updateTags map alive for as long as the train exists. The tags are held by
        // reference rather than copied: Create replaces a StructureBlockInfo rather than
        // mutating its tag, so a captured tag never changes underneath us.
        return new CarriageGeometry(volumeSupplier(blocks, attachments, appearanceInputs), version);
    }

    /**
     * A memoized supplier of a contraption's volume, resolving its blocks' appearances on
     * first use.
     *
     * <p>Called on the server thread, from {@code SceneObject.geometry()}, like everything
     * else core reads off a scene object. Synchronized only so two callers cannot both
     * resolve; nothing contends for it.
     */
    private static Supplier<BlockVolume> volumeSupplier(Map<BlockPos, BlockState> blocks,
                                                         List<ModelAttachment> attachments,
                                                         List<AppearanceInput> inputs) {
        return new Supplier<>() {
            private BlockVolume volume;

            @Override
            public synchronized BlockVolume get() {
                if (volume == null) {
                    Map<BlockPos, BlockAppearance> appearances = new HashMap<>();
                    for (AppearanceInput input : inputs) {
                        BlockAppearance appearance = BlueMap3D.resolveAppearance(input.state(), input.tag());
                        if (appearance != null) {
                            appearances.put(input.pos(), appearance);
                        }
                    }
                    volume = BlockVolume.of(blocks, PIVOT, attachments, appearances);
                }
                return volume;
            }
        };
    }

    /**
     * Recovers a contraption's rotation by sampling, rather than by reimplementing it.
     *
     * <p>{@code applyRotation} is abstract and each subclass does something different with
     * it - three rotations for a minecart contraption, one about an axis for a bearing,
     * nothing at all for a gantry. But every implementation is a pure rotation, so passing
     * the three basis vectors through it gives the three columns of its matrix, and the
     * quaternion follows. That is subclass-agnostic and stays correct for a subclass that
     * does not exist yet.
     *
     * <p>{@code partialTicks} is 1 because this samples the state at the end of the current
     * tick, which is what a published transform should mean. Create special-cases exactly
     * that value to return the un-interpolated current field.
     *
     * <p>The sampling is guarded because {@code ControlledContraptionEntity} hands its
     * {@code rotationAxis} field to {@code VecHelper.rotate} without a null check, while
     * Create's own renderer checks it - and that field is only ever set for bearings, so a
     * piston or pulley may well be carrying null. A contraption drawn unrotated is a much
     * smaller problem than a provider that throws part-way through a collect and takes
     * every other contraption in the level with it.
     */
    private Quaternionf rotationOf(AbstractContraptionEntity entity) {
        return rotationOf(entity, 1f);
    }

    /** {@link #rotationOf(AbstractContraptionEntity)} at any partial tick. */
    private Quaternionf rotationOf(AbstractContraptionEntity entity, float partialTicks) {
        try {
            Vec3 x = entity.applyRotation(UNIT_X, partialTicks);
            Vec3 y = entity.applyRotation(UNIT_Y, partialTicks);
            Vec3 z = entity.applyRotation(UNIT_Z, partialTicks);
            // JOML's nine-float constructor reads column by column, and the images of the
            // basis vectors are the columns. Transposing this gives the inverse rotation,
            // which looks entirely plausible on a windmill and is wrong on everything else.
            Matrix3f matrix = new Matrix3f(
                    (float) x.x, (float) x.y, (float) x.z,
                    (float) y.x, (float) y.y, (float) y.z,
                    (float) z.x, (float) z.y, (float) z.z);
            return new Quaternionf().setFromNormalized(matrix);
        } catch (RuntimeException e) {
            String type = entity.getClass().getName();
            if (unrotatable.add(type)) {
                LOGGER.warn("Could not read a rotation from {}; drawing it unrotated. {}",
                        type, e.toString());
            }
            return new Quaternionf();
        }
    }

    /**
     * The train-path equivalent of {@link #rotationOf}: a carriage's rotation, rebuilt from
     * {@code rotationAnchors} with no entity read at all.
     *
     * <p>{@code Carriage$DimensionalCarriageEntity.alignEntity} sets the entity's own
     * {@code yaw}/{@code pitch} fields from the two rotation anchors:
     * <pre>{@code
     * yaw   = atan2(dz, dx) * 180 / pi + 180
     * pitch = atan2(dy, sqrt(dx*dx + dz*dz)) * 180 / pi * -1
     * }</pre>
     * with {@code dx/dy/dz = leading - trailing}, using {@code Mth.atan2} for yaw and plain
     * {@code Math.atan2} for pitch - matched here term for term so the two never drift apart.
     *
     * <p>{@code OrientedContraptionEntity.applyRotation} then composes, in this order
     * (confirmed by decompiling it with {@code javap -c}):
     * <pre>{@code
     * applyRotation(v) = rotate(v, initialYaw, Y)      // innermost, applied first
     *                    -> rotate(_, getViewXRot(1), Z)
     *                    -> rotate(_, getViewYRot(1), Y) // outermost, applied last
     * }</pre>
     * {@code getViewXRot(1)} returns the {@code pitch} field unchanged, but
     * {@code getViewYRot(1)} returns {@code -yaw} - it negates in both of its branches,
     * verified the same way. So the true composition is
     * {@code Ry(-yaw) . Rz(pitch) . Ry(initialYaw)}, not {@code Ry(yaw) . Rz(pitch) . Ry(initialYaw)}
     * - the sign on the outer yaw term is the one thing that was not obvious from Create's
     * own field names, and this was cross-checked against {@link #rotationOf}'s basis
     * sampling on a live carriage before shipping, per the task's own instruction to verify
     * rather than assume it.
     *
     * <p>JOML's {@code rotateY}/{@code rotateZ} each append their rotation as applied first
     * (innermost) relative to whatever the quaternion already held, which is the reverse of
     * the order the rotations are wanted in - so they are called here in the reverse of
     * {@code applyRotation}'s own listed order: outermost first, innermost last. {@code
     * VecHelper.rotate}'s own matrix for a given axis (decompiled the same way) is the
     * standard right-handed rotation matrix, the same convention JOML's {@code rotateX/Y/Z}
     * use, so no extra sign flip is needed to line the two up.
     */
    private static Quaternionf trainRotationOf(Vec3 leading, Vec3 trailing, float initialYawDegrees) {
        double dx = leading.x - trailing.x;
        double dy = leading.y - trailing.y;
        double dz = leading.z - trailing.z;
        float yawDegrees = (float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) + 180f;
        float pitchDegrees = (float) (Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * 180.0 / Math.PI) * -1f;

        return new Quaternionf()
                .rotateY((float) Math.toRadians(-yawDegrees))
                .rotateZ((float) Math.toRadians(pitchDegrees))
                .rotateY((float) Math.toRadians(initialYawDegrees));
    }

    /** FNV-1a's mixing step. */
    private static long mix(long hash, long value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    /**
     * The bogey style at this block, or Create's standard style when neither source says.
     *
     * <p>Create keeps a bogey's style in its block entity rather than its block state, as
     * a resource location under {@code BogeyData/BogeyStyle}, and a contraption carries
     * that data along with the block in two separate places - see {@link #UPDATE_TAGS_FIELD}
     * for why the update tag is asked first and the block info's own nbt only second. Both
     * are snapshots taken at assembly from the same block entity, so on a contraption whose
     * nbt has not been hand-edited they agree; where they cannot agree is that the anchor
     * bogey has no block info nbt at all.
     */
    private static String bogeyStyleOf(CompoundTag updateTag, StructureTemplate.StructureBlockInfo info) {
        String style = bogeyStyleIn(updateTag);
        if (style == null) {
            style = bogeyStyleIn(info.nbt());
        }
        return style == null ? STANDARD_BOGEY_STYLE : style;
    }

    /** The style named by one block entity tag, or {@code null} if it names none. */
    private static String bogeyStyleIn(CompoundTag nbt) {
        if (nbt == null) {
            return null;
        }
        String style = nbt.getCompound("BogeyData").getString("BogeyStyle");
        return style.isEmpty() ? null : style;
    }

    /** Looks up {@link #UPDATE_TAGS_FIELD} once, or {@code null} if Create has moved it. */
    private static Field updateTagsField() {
        try {
            Field field = Contraption.class.getDeclaredField("updateTags");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.warn("Could not reach Contraption.updateTags; a carriage's anchor bogey will "
                    + "draw as {} whatever style it really carries. {}", STANDARD_BOGEY_STYLE, e.toString());
            return null;
        }
    }

    /** One contraption's block entity update tags, or an empty map if they cannot be read. */
    @SuppressWarnings("unchecked")
    private static Map<BlockPos, CompoundTag> updateTagsOf(Contraption contraption) {
        if (UPDATE_TAGS_FIELD == null) {
            return Map.of();
        }
        try {
            Map<BlockPos, CompoundTag> tags =
                    (Map<BlockPos, CompoundTag>) UPDATE_TAGS_FIELD.get(contraption);
            return tags == null ? Map.of() : tags;
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Reported once at lookup time already; a per-publish warn here would spam.
            return Map.of();
        }
    }

    /**
     * Appends a bogey block's parts to {@code out}, or does nothing if {@code state} is not
     * a bogey block this addon recognises.
     *
     * <p>Create's two bogey blocks only ever carry {@link #STANDARD_BOGEY_STYLE} in
     * practice, so their geometry stays hardcoded right here exactly as before: a small
     * bogey gets its frame plus two spinning wheel attachments, one per axle; a large
     * bogey never gets a frame - Create's own {@code $Large} renderer does not draw one
     * either - and instead gets the gearbox housing and belt static, a reciprocating
     * piston, one spinning wheel pair, and an orbiting crank pin. See the constants block
     * above for where each of those numbers came from.
     *
     * <p>Every other style is handed to {@link BogeyStyles} keyed on its style id, which
     * returns no parts at all for a style it does not know either.
     *
     * <h2>Why there is no list of addon bogey block ids here</h2>
     * There used to be one - the five Steam 'n' Rails block sets the medium, single-axle,
     * double-axle, triple-axle and large-Create-styled families sit on - as a gate to stop
     * an unrecognised style falling through to Create's hardcoded branches below. It has
     * been removed, because the style id already carries that guarantee and the list did
     * not: it had to be kept in step by hand with {@code CRBogeyStyles}' own size-to-block
     * registration, which this addon cannot read at runtime, so every new style family (and
     * every mod that is not Steam 'n' Rails) silently drew nothing until somebody
     * remembered to widen it.
     *
     * <p>The invariant that actually matters is the one the ordering below enforces:
     * Create's hardcoded geometry is reachable <em>only</em> when the style really is
     * {@link #STANDARD_BOGEY_STYLE} and the block really is one of Create's own two, so a
     * style that cannot be read - which degrades to {@code create:standard} - can never
     * draw Create's gearbox and drive wheels onto somebody else's bogey. Everything else
     * dispatches on the style id alone, and an id {@link BogeyStyles} does not know draws
     * nothing rather than a guess.
     */
    private static void addBogeyAttachments(BlockPos pos, StructureTemplate.StructureBlockInfo info,
                                            String style, List<ModelAttachment> out) {
        BlockState state = info.state();
        if (!state.hasProperty(BlockStateProperties.HORIZONTAL_AXIS)) {
            // Every bogey block has this property - Create's AbstractBogeyBlock declares it
            // and Steam 'n' Rails inherits it. Guarded rather than trusted, both so a future
            // version that changes it does not throw mid-collect and because this method now
            // sees every block in the contraption, not just a shortlist of bogeys.
            return;
        }
        Direction.Axis axis = state.getValue(BlockStateProperties.HORIZONTAL_AXIS);

        if (!STANDARD_BOGEY_STYLE.equals(style)) {
            // Somebody else's style. The block's own model still draws either way; this only
            // ever adds to it, never replaces it.
            out.addAll(BogeyStyles.attachmentsFor(style, pos, axis));
            return;
        }

        // create:standard, so Create's own geometry - but only on Create's own blocks. Any
        // other block reaching here is either an addon bogey whose style tag could not be
        // read, or an ordinary block that happens to have a horizontal axis; both draw
        // nothing, which is the right answer for both.
        ResourceLocation id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        boolean small = SMALL_BOGEY.equals(id);
        if (!small && !LARGE_BOGEY.equals(id)) {
            return;
        }

        if (small) {
            out.add(new ModelAttachment(pos, BOGEY_FRAME_MODEL, Map.of(),
                    bogeyTransform(axis, BOGEY_DROP + FRAME_HEIGHT, 0f)));
            for (float axleOffset : new float[]{SMALL_AXLE_SPACING, -SMALL_AXLE_SPACING}) {
                Matrix4f transform = bogeyTransform(axis, BOGEY_DROP + SMALL_AXLE_HEIGHT, axleOffset);
                ModelAttachment.Spin spin =
                        new ModelAttachment.Spin(WHEEL_PIVOT, WHEEL_AXIS, WHEEL_RADIUS_SMALL);
                out.add(new ModelAttachment(pos, SMALL_BOGEY_WHEEL_MODEL, Map.of(), transform, spin));
            }
            return;
        }

        // Large: no frame. The gearbox housing and belt sit static at the same raw origin
        // (see BOGEY_DRIVE_HEIGHT above), the piston reciprocates, the wheel pair spins,
        // and the pin orbits - see the block comment above for how the piston's and pin's
        // periods were derived from the wheel radius.
        Matrix4f driveTransform = bogeyTransform(axis, BOGEY_DROP + BOGEY_DRIVE_HEIGHT, 0f);
        out.add(new ModelAttachment(pos, BOGEY_DRIVE_MODEL, Map.of(), driveTransform));
        out.add(new ModelAttachment(pos, BOGEY_DRIVE_BELT_MODEL, Map.of(), driveTransform));

        ModelAttachment.Oscillate pistonMotion =
                new ModelAttachment.Oscillate(new Vector3f(0f, 0f, 1f), PISTON_STROKE * 16f, WHEEL_RADIUS_LARGE);
        out.add(new ModelAttachment(pos, BOGEY_PISTON_MODEL, Map.of(), driveTransform, pistonMotion));

        Matrix4f wheelTransform = bogeyTransform(axis, BOGEY_DROP + LARGE_AXLE_HEIGHT, 0f);
        ModelAttachment.Spin wheelSpin = new ModelAttachment.Spin(WHEEL_PIVOT, WHEEL_AXIS, WHEEL_RADIUS_LARGE);
        out.add(new ModelAttachment(pos, LARGE_BOGEY_WHEEL_MODEL, Map.of(), wheelTransform, wheelSpin));

        // The pin orbits the wheel's axle, and the pin model's own origin is the pin, so
        // the axle is PIN_ORBIT_RADIUS straight down from it - Create's own
        // translate(0, 0.25, 0) between the two rotateX calls, read backwards. That single
        // vector is the whole orbit: its length is the crank throw and its direction is
        // where the pin rests at angle zero, which is what keeps the pin in the wheel's
        // crank hole whichever way the bogey is laid.
        ModelAttachment.Orbit pinMotion = new ModelAttachment.Orbit(
                new Vector3f(0f, -PIN_ORBIT_RADIUS * 16f, 0f), WHEEL_AXIS, WHEEL_RADIUS_LARGE);
        out.add(new ModelAttachment(pos, BOGEY_PIN_MODEL, Map.of(),
                bogeyTransform(axis, BOGEY_DROP + BOGEY_PIN_HEIGHT, 0f), pinMotion));
    }

    /**
     * The transform for a bogey attachment: {@code bogey_frame.obj} and
     * {@code bogey_wheel.obj} are both authored block-centre-relative rather than
     * corner-relative like an element model, so every attachment needs the {@code +0.5}
     * shift back onto {@link ModelAttachment}'s corner-relative convention - and one for
     * axis {@code x} additionally needs the same 90 degree turn about the block's centre
     * that {@code BogeyBlockEntityRenderer} gives the whole render for that axis, because
     * both obj models are authored assuming axis {@code z}.
     *
     * @param dy vertical offset from the bogey block's own position, in block units
     * @param dz offset along the model's un-rotated (axis=z) local depth, in block units -
     *           this is what actually separates a small bogey's two axles, since it is
     *           applied before the axis-x turn above would carry it onto world x instead
     */
    static Matrix4f bogeyTransform(Direction.Axis axis, float dy, float dz) {
        Matrix4f matrix = new Matrix4f().translate(0.5f, 0.5f, 0.5f);
        if (axis == Direction.Axis.X) {
            matrix.rotateY((float) Math.toRadians(90));
        }
        if (dy != 0f || dz != 0f) {
            matrix.translate(0f, dy, dz);
        }
        return matrix;
    }

    /** Drops all cached carriage and contraption state. Called when the server stops so levels are not held alive. */
    public void clear() {
        carriageCaches.clear();
        contraptionCaches.clear();
    }

    /**
     * One level's entity-path contraption cache and the {@link SavedCache} it is persisted
     * through. Access ordered, so {@link CreateConfig#MAX_CONTRAPTION_CACHE_ENTRIES} evicts
     * whichever contraption was least recently seen live. Only ever read and written on the
     * server thread, the same as {@link BearingProvider}'s pose cache.
     */
    private static final class LevelContraptions {
        final SavedCache saved;
        final Map<String, ContraptionCache> entries;

        LevelContraptions(SavedCache saved) {
            this.saved = saved;
            this.entries = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ContraptionCache> eldest) {
                    boolean evict = size() > CreateConfig.MAX_CONTRAPTION_CACHE_ENTRIES.get();
                    if (evict) {
                        saved.setDirty();
                        LOGGER.debug("Dropped cached contraption {}: evicted, over maxContraptionCacheEntries",
                                eldest.getKey());
                    }
                    return evict;
                }
            };
        }

        /** Drops an entry, logging why once - the entry is gone afterwards, so never twice. */
        void remove(String objectId, String reason) {
            if (entries.remove(objectId) != null) {
                saved.setDirty();
                LOGGER.debug("Dropped cached contraption {}: {}", objectId, reason);
            }
        }
    }

    /**
     * One entity-path contraption's last live snapshot, in a {@link LevelContraptions}, plus
     * the sample last marked for saving. Mutable and reused in place, so the cache's access
     * order stays tied to one object per contraption.
     */
    private static final class ContraptionCache {
        Supplier<BlockVolume> volume;
        long version;
        /** The latest live sample; what an unloaded contraption is published from. */
        Pose pose;
        /** The sample a world save writes; see {@link #differsFromSaved}. */
        Pose savedPose;
        long savedVersion;
        /** The version read from disk, kept only to notice it differs from the rebuilt one. */
        long storedVersion;
        /** Whether the last publish came from the cache rather than a live entity; for logging transitions. */
        boolean fromCache;
        /**
         * The previous live sample's rotation, game time and unconfirmed step, for
         * {@link #confirmedSpin}; {@code liveRotation} is {@code null} when there is no
         * previous live sample to compare with.
         */
        Quaternionf liveRotation;
        long liveTime;
        Spin liveCandidate = Spin.NONE;
        /** Whether the last live sample's step was measured rather than carried over. */
        boolean spinConfirmed;
        /** Whether no live sample has replaced the cached pose yet; see {@link #holdsCachedSpin}. */
        boolean handover;
        /** The blocks {@link #savedVersion} was built from, as {@link #geometryTagOf} writes them. */
        CompoundTag contraptionTag;
    }

    /**
     * One tick's rotation of a bearing-driven contraption: a world-space unit axis and a
     * signed angle.
     */
    private record Spin(Vector3f axis, float radiansPerTick) {
        static final Spin NONE = new Spin(new Vector3f(0f, 1f, 0f), 0f);
    }

    /** A contraption's pose at one game time, and the chunk its entity was in. Never mutated. */
    private record Pose(Vec3 position, Quaternionf rotation, Spin spin, long sampledAtGameTime,
                        int chunkX, int chunkZ) {

        /**
         * The sampled rotation, turned on by one step per game tick since it was sampled.
         * The step is a rotation about the contraption's own fixed axis, so applying it
         * after the sampled rotation continues from exactly that pose. The tick count is
         * taken modulo a whole turn in double precision, so a pose sampled hours ago stays
         * as accurate as one sampled seconds ago.
         */
        Quaternionf rotationAt(long gameTime) {
            long elapsed = gameTime - sampledAtGameTime;
            if (spin.radiansPerTick() == 0f || elapsed <= 0) {
                return rotation;
            }
            double angle = ((double) spin.radiansPerTick() * elapsed) % (2.0 * Math.PI);
            return new Quaternionf().rotationAxis((float) angle, spin.axis()).mul(rotation);
        }
    }

    /** One carriage's baked geometry, in the {@link #carriageCaches} map. Mutable and reused in place. */
    private static final class CarriageCache {
        boolean seeded;
        // A supplier, not a volume: see buildGeometry. Null still means never seeded.
        Supplier<BlockVolume> volume;
        long version;
        float initialYawDegrees;
    }

    /** A volume, to be built on demand, plus the version it will be built at. */
    private record CarriageGeometry(Supplier<BlockVolume> volume, long version) {
    }

    /** A block whose appearance has to be resolved, and the block entity tag to resolve it from. */
    private record AppearanceInput(BlockPos pos, BlockState state, CompoundTag tag) {
    }
}
