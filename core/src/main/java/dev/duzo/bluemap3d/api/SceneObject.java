package dev.duzo.bluemap3d.api;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.Objects;

/**
 * One rigid body to draw in BlueMap's 3D scene.
 *
 * <p>The split between {@link #geometry()} and {@link #position()}/{@link #rotation()}
 * is the point of this interface. Geometry is expensive: it is meshed into a vertex
 * buffer and a texture atlas, uploaded once, and then cached. The transform is cheap:
 * it is a dozen bytes streamed on every publish tick and interpolated in the browser.
 *
 * <p>So a moving train, a sailing ship and a walking turtle all re-publish only their
 * transform. Nothing is re-meshed while an object merely moves. Geometry is rebuilt
 * only when {@link #geometryVersion()} changes - a carriage gaining a block, a ship
 * taking damage - which is what keeps this affordable for a whole fleet.
 *
 * <h2>Identity</h2>
 * {@link #id()} is the object's identity across ticks. Keep it stable for as long as
 * the object is the same object; if it changes, the old mesh is removed and a new one
 * is baked from scratch.
 *
 * @see SceneObjectProvider
 * @see BlockVolume
 */
public interface SceneObject {

    /**
     * A stable identifier for this object, unique within its provider.
     *
     * <p>Must be safe to use inside a URL path segment: letters, digits,
     * {@code _}, {@code -}, {@code .} and {@code /}. A UUID or a level-unique
     * entity id is usually right.
     *
     * @return this object's id
     */
    String id();

    /**
     * The blocks making up this object, in its own local space.
     *
     * <p>Only read when {@link #geometryVersion()} indicates a rebuild is needed, so
     * it is fine for this to be the expensive call. It may return a volume that is
     * costly to construct - just do not construct it eagerly in
     * {@link SceneObjectProvider#objects(net.minecraft.server.level.ServerLevel)};
     * return a volume that builds lazily, or accept that it is only asked for on
     * version changes.
     *
     * @return the block volume; never {@code null}
     */
    BlockVolume geometry();

    /**
     * A counter that changes whenever {@link #geometry()} would produce something
     * different.
     *
     * <p>Core caches the baked mesh against this value, so it is the only thing
     * standing between a fleet of ships and re-meshing everything every tick. Return
     * a constant for objects whose shape never changes (a turtle is always one
     * block). Otherwise bump it on structural change - blocks added or removed, a
     * train's consist changing - and <em>not</em> on movement.
     *
     * @return the current geometry version
     */
    long geometryVersion();

    /**
     * World position of this object's {@linkplain BlockVolume#pivot() pivot}, in
     * block coordinates.
     *
     * @return the world position
     */
    Vec3 position();

    /**
     * Orientation about the {@linkplain BlockVolume#pivot() pivot}.
     *
     * <p>Return a fresh or effectively-immutable quaternion; core reads it without
     * copying. {@code new Quaternionf()} is identity, which is right for anything
     * axis-aligned.
     *
     * @return the rotation
     */
    Quaternionf rotation();

    /**
     * An optional human-readable name, shown on hover in the browser.
     *
     * <p>A turtle's label, a ship's name, a train's schedule title. Return {@code null}
     * for nothing, which is the default.
     *
     * @return the label, or {@code null}
     */
    default String label() {
        return null;
    }

    /**
     * The dimension this object is in.
     *
     * <p>Used to pick which BlueMap maps the object appears on, and to hide it when
     * the viewer switches to a map of a different world.
     *
     * @return the dimension key
     */
    ResourceKey<Level> dimension();

    /**
     * An optional constant rate at which the whole object is turning right now, or
     * {@code null} for none, which is the default.
     *
     * <p>Without it, the browser draws the object's rotation by interpolating between the
     * samples {@link #rotation()} reports, rendered one publish interval in the past - right
     * for anything that turns irregularly, and visibly stepped for something that turns
     * steadily and fast, like a windmill. With it, the browser instead turns the latest
     * sample on at this rate every frame, on its own clock, and folds each new sample in
     * with a short, bounded correction. {@link #rotation()} stays the truth: it is still
     * reported every interval, and the rate only says how to get from one sample to the
     * next.
     *
     * <p>The axis is in <em>world</em> space. The browser places a vertex at
     * {@code position + rotation * (local - pivot)}; a world-space turn composes on the
     * left of that, {@code R(axis, rate * t) * rotation}, which is what turning about a
     * fixed axle in the world means. An axis in the object's local frame would compose on
     * the right instead and would only agree for an object whose rotation leaves the axle
     * where it is.
     *
     * <p>The rate is per wall-clock second, because that is the browser's clock. A provider
     * whose motion follows game ticks converts with the nominal 20 ticks per second; when
     * the server runs slower, each new sample comes in behind the browser's prediction and
     * the browser's correction pulls it back smoothly rather than jumping.
     *
     * <p>Position is unaffected: it is interpolated exactly as before.
     *
     * @return the angular velocity, or {@code null} for none
     */
    default AngularVelocity angularVelocity() {
        return null;
    }

    /**
     * A constant angular velocity: a turn about {@code axis} at {@code radiansPerSecond},
     * right-handed, so a positive rate turns anticlockwise looking down the axis towards
     * its origin - the same sense as JOML's {@code rotationAxis}.
     *
     * @param axis             the axle, in world space. Normalised on construction
     * @param radiansPerSecond signed rate. Zero is accepted and means not turning, the same
     *                         as returning {@code null}
     */
    record AngularVelocity(Vector3f axis, float radiansPerSecond) {
        public AngularVelocity {
            Objects.requireNonNull(axis, "axis");
            // Same zero-axis guard as ModelAttachment.Spin: JOML's normalize() has none,
            // and a NaN axis would make the whole object vanish in the browser.
            if (!axis.isFinite() || axis.lengthSquared() < 1.0e-20f) {
                throw new IllegalArgumentException("axis must be finite and non-zero");
            }
            if (!Float.isFinite(radiansPerSecond)) {
                throw new IllegalArgumentException("radiansPerSecond must be finite, was " + radiansPerSecond);
            }
            axis = new Vector3f(axis).normalize();
        }
    }
}
