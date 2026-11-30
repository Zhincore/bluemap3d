/*
 * BlueMap3D - real 3D geometry inside BlueMap's three.js scene.
 *
 * This file is part of BlueMap3D, licensed under LGPL-3.0-only.
 *
 * ---------------------------------------------------------------------------------
 * How this works, and why it works at all
 * ---------------------------------------------------------------------------------
 *
 * BlueMap loads this file as a plain <script> because the server called
 * WebApp.registerScript(), which adds it to settings.json's "scripts" array. The
 * webapp then appends a script tag per entry, after window.bluemap exists.
 *
 * Two things in the webapp make raw meshes possible, both verified against the
 * deployed BlueMap 5.7 bundle rather than assumed:
 *
 *   1. window.BlueMap.Three is three.js itself - BlueMap re-exports its own module.
 *      So there is no second copy of three.js here, and nothing to keep in version
 *      step with the renderer.
 *
 *   2. window.bluemap.mapViewer.markers is a real THREE.Scene ("class MarkerSet
 *      extends Scene"), and MapViewer.render() passes it straight to
 *      renderer.render(this.markers, this.camera) every frame. So anything added to
 *      it is drawn by the real renderer with the real camera.
 *
 * Three useful consequences of where that render pass sits:
 *
 *   - It runs after the terrain passes and without an intervening clearDepth(), so
 *     the depth buffer still holds the terrain. Objects behind a hill are correctly
 *     hidden by it, for free.
 *   - It runs outside the block that applies BlueMap's precision shift (the camera
 *     is moved towards the origin for the terrain passes and moved back before this
 *     one), so positions here are plain world coordinates with no offset maths.
 *   - MarkerSet.clear() and updateFromData() only remove markers they are tracking
 *     in their own maps, so children added directly are not swept away by BlueMap's
 *     marker sync.
 *
 * Coordinates are raw Minecraft coordinates. BlueMap's own ExtrudeMarker does
 * `point.x - this.position.x` with no axis remapping, so x, y and z pass straight
 * through.
 */
(function () {
    "use strict";

    var FEED_URL = "assets/bluemap3d/entities3d.json";
    var LOG = "[BlueMap3D]";
    var BUILD = "core-13";

    /* Verbose per-poll diagnostics. Off by default - at two polls a second it is a lot of
     * console for a working install. Turn it on at runtime with
     *     window.__bluemap3d.verbose = true
     * Lifecycle, terrain reloads and errors are logged regardless. */
    var verbose = false;
    var pollCount = 0;
    var frameCount = 0;

    function debug() {
        if (!verbose) {
            return;
        }
        var args = Array.prototype.slice.call(arguments);
        args.unshift(LOG);
        console.debug.apply(console, args);
    }

    /* How far behind live to render. Staying one publish interval in the past means
     * every frame interpolates between two samples we already have, instead of
     * extrapolating past the newest one and then snapping back when it arrives. */
    var DELAY_FACTOR = 1.0;

    var THREE = null;
    var viewer = null;
    var root = null;

    /* Node kinds, matching BakedMesh's KIND_* constants and the .bm3d trailer. The first
     * three are driven by the same odometer value; they differ only in what they do with
     * it. KIND_RATE is the odd one out - it turns whether or not its object has moved at
     * all, so it is driven by wall-clock time instead. See writeTransform. */
    var KIND_SPIN = 0;
    var KIND_OSCILLATE = 1;
    var KIND_ORBIT = 2;
    var KIND_RATE = 3;

    /* A frame gap longer than this is a tab coming back from the background, a minimised
     * window, or a stall - not a real frame - so KIND_RATE resets rather than integrating
     * it. Integrating a multi-second (or multi-minute) gap would spin the part through
     * many silent revolutions the instant the tab wakes up, which is exactly the kind of
     * jump this clamp exists to prevent. Chosen well above any real frame interval and
     * well below "the tab was actually away for a while". */
    var MAX_RATE_DT_SECONDS = 1;

    /* Objects that state an angular velocity (a row's "spin": axis then signed radians per
     * second, world space) are not drawn through the delayed slerp. Their rotation is the
     * newest sample turned on at that rate from the moment it was taken, every frame, so a
     * steadily turning windmill turns steadily however late or early the next poll is.
     *
     * Each new sample is a fresh prediction. Whatever separates it from what is on screen
     * at that instant becomes a correction rotation, applied on top of the prediction and
     * decaying towards nothing with this time constant - the object glides onto the new
     * phase instead of snapping to it. A server running below 20 ticks per second, whose
     * samples therefore trail the wall-clock prediction a little every interval, is
     * absorbed the same way. */
    var SPIN_CORRECTION_TAU_MS = 250;
    /* Only a small error is glided through. A real desync between two samples at rate w,
     * one interval apart, is at most a fraction of the w * interval the browser predicted:
     * a server at 8 ticks a second falls 60% behind, the sample-age estimate jitters by a
     * little. Anything larger is a discontinuity - a contraption whose chunk just loaded,
     * a re-assembly, a cached angle meeting the real one - and blending it would show it
     * as a burst of speed, so it snaps instead. Never more than a quarter turn, never less
     * than a few degrees of slack for rounding. */
    var SPIN_DESYNC_FRACTION = 0.6;
    var SPIN_MIN_CORRECTION_RADIANS = 3 * Math.PI / 180;
    var SPIN_MAX_CORRECTION_RADIANS = Math.PI / 2;
    /* Samples further apart than this many publish intervals - a hidden tab whose polls
     * were throttled, a server pause - leave a prediction too old to correct from. */
    var SPIN_GAP_INTERVALS = 2.5;
    /* Axes less aligned than this (after folding the rate's sign into the axis) count as a
     * different spin altogether, which also snaps. */
    var SPIN_AXIS_SNAP_DOT = 0.99;
    /* How fast the remembered smallest clock offset may creep up per feed, in ms, so a
     * clock that is adjusted later is eventually followed rather than trusted forever. */
    var SERVER_OFFSET_RELAX_MS = 2;
    /* The smallest (browser wall clock - feed.serverMs) seen so far: the clock skew between
     * the two machines plus the shortest delivery time. Comparing each feed against it
     * gives how much older than that one feed is, which needs no agreement between the
     * clocks - the skew is in both numbers and cancels. */
    var serverOffsetMs = null;

    /* id -> { mesh, meshUrl, from, to, label, spin } */
    var objects = Object.create(null);
    /* meshUrl -> Promise<{geometry, material}> */
    var meshCache = Object.create(null);

    var dimensionMaps = {};
    var intervalMs = 1000;
    var pollTimer = null;
    var disposed = false;

    /* Terrain reload state. */
    var tilesVersion = null;
    var lastTileReload = 0;
    var rateLimitNoted = false;
    /* Never reload terrain more often than this. A quarry turtle dirties tiles
     * continuously, and re-downloading every visible tile on every change would cost far
     * more than the stale geometry it removes. Server-controlled via the feed
     * (bluemap3d-server.toml, tileReloadMinSeconds); 0 disables terrain reloading. */
    var tileReloadMinMs = 5000;

    // -----------------------------------------------------------------------------
    // Startup
    // -----------------------------------------------------------------------------

    function ready() {
        return window.bluemap
            && window.bluemap.mapViewer
            && window.bluemap.mapViewer.markers
            && window.BlueMap
            && window.BlueMap.Three;
    }

    function start() {
        THREE = window.BlueMap.Three;
        viewer = window.bluemap.mapViewer;
        _scratch = new THREE.Quaternion();
        _spinCorrection = new THREE.Quaternion();
        UP = new THREE.Vector3(0, 1, 0);

        root = new THREE.Group();
        root.name = "bluemap3d";
        /* MarkerSet.dispose() calls dispose() on each child, so this is the hook for
         * being cleaned up properly if BlueMap ever tears the marker scene down. */
        root.dispose = disposeAll;
        viewer.markers.add(root);

        var events = window.bluemap.events;
        events.addEventListener("bluemapRenderFrame", onFrame);
        events.addEventListener("bluemapMapChanged", function () {
            console.info(LOG, "map changed ->",
                viewer.map && viewer.map.data ? viewer.map.data.id : null);
            applyVisibility();
        });

        /* Everything the diagnosis needs, reachable from the console. */
        window.__bluemap3d = {
            build: BUILD,
            get verbose() {
                return verbose;
            },
            set verbose(v) {
                verbose = v;
            },
            objects: objects,
            root: root,
            viewer: viewer,
            stats: function () {
                return {
                    build: BUILD,
                    polls: pollCount,
                    frames: frameCount,
                    objects: Object.keys(objects).length,
                    meshesInScene: root.children.length,
                    intervalMs: intervalMs,
                    tilesVersion: tilesVersion,
                    tileReloadMinMs: tileReloadMinMs,
                    msSinceTileReload: lastTileReload ? Date.now() - lastTileReload : null,
                    renderLoopRunning: frameCount > 0
                };
            },
            reloadTerrainNow: function () {
                lastTileReload = 0;
                reloadTerrain("manual");
            },
            apiVersion: API_VERSION,
            objectTransform: objectTransform,
            onFrame: onFrameListener
        };
        try {
            window.dispatchEvent(new CustomEvent("bluemap3dReady", {detail: {apiVersion: API_VERSION}}));
        } catch (e) {
            console.warn(LOG, "could not dispatch bluemap3dReady", e);
        }

        console.info(LOG, BUILD, "attached to BlueMap's marker scene.",
            "Diagnostics: window.__bluemap3d.stats()");
        console.info(LOG, "capabilities:", {
            clearTileCache: typeof viewer.clearTileCache,
            updateLoadedMapArea: typeof viewer.updateLoadedMapArea,
            hiresTileManager: !!(viewer.map && viewer.map.hiresTileManager),
            lowresTileManagers: viewer.map && viewer.map.lowresTileManager
                ? viewer.map.lowresTileManager.length : 0
        });

        poll();

        /* The render loop drives interpolation. If it never runs - a background tab, a
         * headless pane - transforms still update, but only once per feed. Worth saying
         * out loud rather than leaving it to look like broken interpolation. */
        setTimeout(function () {
            if (frameCount === 0) {
                console.warn(LOG, "no bluemapRenderFrame events after 3s:"
                    + " this tab is not rendering, so motion will step per feed rather than"
                    + " interpolate. Terrain reloading is unaffected.");
            } else {
                console.info(LOG, "render loop OK,", frameCount, "frames in 3s");
            }
        }, 3000);
    }

    function waitForBlueMap(attempt) {
        if (ready()) {
            try {
                start();
            } catch (e) {
                console.error(LOG, "failed to start", e);
            }
            return;
        }
        if (attempt > 100) {
            console.warn(LOG, "gave up waiting for window.bluemap.mapViewer");
            return;
        }
        setTimeout(function () {
            waitForBlueMap(attempt + 1);
        }, 100);
    }

    // -----------------------------------------------------------------------------
    // The live feed
    // -----------------------------------------------------------------------------

    function poll() {
        if (disposed) {
            return;
        }
        fetch(FEED_URL, {cache: "no-store"})
            .then(function (response) {
                if (!response.ok) {
                    throw new Error("HTTP " + response.status);
                }
                return response.json();
            })
            .then(applyFeed)
            .catch(function (e) {
                /* Anything thrown inside applyFeed lands here too, and silently swallowing
                 * that is how a broken feed handler looks identical to a missing feed. */
                console.warn(LOG, "poll failed:", e && e.message ? e.message : e, e);
            })
            .then(function () {
                pollTimer = setTimeout(poll, intervalMs);
            });
    }

    function applyFeed(feed) {
        if (typeof feed.intervalMs === "number" && feed.intervalMs > 0) {
            intervalMs = feed.intervalMs;
        }
        dimensionMaps = feed.maps || {};
        if (typeof feed.tileReloadMinMs === "number") {
            tileReloadMinMs = feed.tileReloadMinMs;
        }

        pollCount++;
        if (verbose && pollCount % 10 === 1) {
            debug("poll #" + pollCount, {
                objects: (feed.objects || []).length,
                tilesVersion: feed.tilesVersion,
                knownTilesVersion: tilesVersion,
                tileReloadMinMs: tileReloadMinMs,
                frames: frameCount
            });
        }

        /* Accumulate dirty tiles across polls: the server drains its list each time it
         * publishes, so a tile mentioned during the rate-limit window would otherwise be
         * forgotten by the time a reload is actually allowed. */
        collectDirtyTiles(feed.dirtyTiles);
        maybeReloadTerrain(feed.tilesVersion);

        var now = performance.now();
        var present = Object.create(null);

        /* When the rotations in this feed were sampled, on this browser's own clock. A feed
         * without serverMs (an older server, or no spinning objects) is taken as fresh,
         * which is all the old interpolation ever assumed. */
        var sampleTime = now;
        if (typeof feed.serverMs === "number" && isFinite(feed.serverMs)) {
            var offset = Date.now() - feed.serverMs;
            serverOffsetMs = serverOffsetMs === null
                ? offset
                : Math.min(offset, serverOffsetMs + SERVER_OFFSET_RELAX_MS);
            sampleTime = now - Math.max(0, offset - serverOffsetMs);
        }

        (feed.objects || []).forEach(function (row) {
            present[row.id] = true;
            var entry = objects[row.id];

            if (!entry) {
                entry = objects[row.id] = {
                    mesh: null,
                    meshUrl: null,
                    dimension: row.dimension,
                    from: null,
                    to: null,
                    odometer: 0,
                    segmentTravel: 0,
                    spin: null
                };
            }
            entry.dimension = row.dimension;

            /* A new mesh url means the geometry version changed, so swap the mesh but
             * keep the interpolation state - the object has not teleported. */
            if (entry.meshUrl !== row.mesh) {
                entry.meshUrl = row.mesh;
                debug("mesh: loading", row.mesh, "for", row.id);
                loadMesh(row.mesh).then(function (resource) {
                    var live = objects[row.id];
                    if (!live || live.meshUrl !== row.mesh) {
                        return;
                    }
                    replaceMesh(live, resource, row);
                    console.info(LOG, "mesh ready:", row.label || row.id,
                        resource.geometry.attributes.position.count + " verts");
                }).catch(function (e) {
                    console.error(LOG, "could not load", row.mesh, e);
                });
            }

            var sample = {
                t: now,
                pos: row.pos,
                rot: row.rot
            };
            /* The segment we've been interpolating through is now entirely behind us -
             * fold its full travel into the odometer before starting the next one.
             * Guarded on entry.to because the first sighting has no prior segment. */
            if (entry.to) {
                entry.odometer += entry.segmentTravel;
            }

            /* First sighting: no history to interpolate from, so sit still at the
             * first sample rather than sliding in from the origin. */
            entry.from = entry.to || sample;
            entry.to = sample;
            updateSpin(entry, row, sampleTime, now);

            /* Per entry, not per node: how far the object moved over this segment is one
             * distance, and every node of it has to be driven by that one number or the
             * parts of one mechanism drift out of phase with each other. See
             * segmentTravel(). */
            entry.segmentTravel = entry.roll
                ? segmentTravel(entry.roll, entry.from, entry.to)
                : 0;
        });

        Object.keys(objects).forEach(function (id) {
            if (!present[id]) {
                remove(id);
            }
        });

        /* Write transforms here as well as on every frame, so a new sample lands even
         * when bluemapRenderFrame is not firing. It stops firing whenever the browser
         * pauses requestAnimationFrame - a background tab, a minimised window, a headless
         * pane - and relying on it alone means objects silently freeze at their first
         * position while the feed keeps arriving, which looks like the mod is broken
         * rather than the tab being asleep. With frames running this is redundant and
         * costs nothing; without them it degrades to a step per interval instead of
         * stopping dead.
         *
         * Gated on "no frames since the previous poll" rather than frameCount === 0.
         * frameCount is cumulative and never resets, so a tab that rendered and was then
         * minimised - exactly what this write exists for - would fail a zero test forever
         * and its wheels would freeze while the carriage kept stepping. */
        if (frameCount === frameCountAtLastPoll) {
            for (var id in objects) {
                writeTransform(objects[id], 1);
            }
        }
        frameCountAtLastPoll = frameCount;

        applyVisibility();
    }

    var frameCountAtLastPoll = 0;

    function remove(id) {
        var entry = objects[id];
        delete objects[id];
        if (entry && entry.mesh) {
            root.remove(entry.mesh);
            /* Geometry and material live in meshCache and may be shared with another
             * object, so they are not disposed here. */
        }
    }

    function replaceMesh(entry, resource, row) {
        /* Captured before anything below overwrites entry.nodes / entry.rateAngles, so a
         * KIND_RATE part can keep turning smoothly through a re-bake instead of snapping
         * back to zero. */
        var oldNodes = entry.nodes;
        var oldRateAngles = entry.rateAngles;

        if (entry.mesh) {
            root.remove(entry.mesh);
        }

        /* Clamped to the static range, or every spinning part draws twice: once stuck in
         * its baked pose as part of the parent, and once again turning as its own node. */
        resource.geometry.setDrawRange(0, resource.staticIndexCount);

        var mesh = new THREE.Mesh(resource.geometry, resource.material);
        mesh.frustumCulled = true;
        mesh.matrixAutoUpdate = true;
        if (row.label) {
            mesh.name = row.label;
        }

        var nodeGroups = [];
        for (var i = 0; i < resource.nodes.length; i++) {
            var node = resource.nodes[i];
            var group = new THREE.Group();
            group.position.copy(node.pivot);

            var nodeMesh = new THREE.Mesh(resource.nodeGeometries[i], resource.material);
            nodeMesh.position.copy(node.pivot).negate();
            nodeMesh.frustumCulled = true;
            nodeMesh.matrixAutoUpdate = true;
            group.add(nodeMesh);

            mesh.add(group);
            nodeGroups.push(group);
        }

        entry.mesh = mesh;
        entry.nodes = resource.nodes;
        entry.nodeGroups = nodeGroups;

        /* Zeroed rather than carried over. A wheel's absolute phase is unobservable, so
         * resetting costs nothing visually - unlike position, where this client goes to
         * some trouble to preserve interpolation state. Carrying it would be actively
         * wrong when the geometry changes, which happens whenever a carriage re-bakes,
         * and undefined + travel is NaN, which makes every child vanish.
         *
         * One number for the whole object, not one per node. See segmentTravel(). */
        entry.odometer = 0;
        entry.segmentTravel = 0;
        /* The object's own forward direction in its local frame, and per node the sign
         * that turns travel along it into that node's own drive angle. Both derived once
         * here from the node table rather than per segment, because both are fixed for
         * as long as the geometry is. */
        entry.roll = entryRoll(resource.nodes);
        entry.nodeSigns = new Array(resource.nodes.length);
        for (var s = 0; s < resource.nodes.length; s++) {
            entry.nodeSigns[s] = entry.roll
                ? nodeForward(resource.nodes[s]).dot(entry.roll)
                : 0;
        }
        /* KIND_RATE's own state: an accumulated angle plus the wall-clock time it was
         * last advanced at, per node. rateLastTime starts null rather than "now" so the
         * first writeTransform call for a fresh node establishes a baseline instead of
         * integrating from mesh-load time to first render as if that gap were real
         * elapsed rotation. */
        entry.rateAngles = new Array(resource.nodes.length);
        entry.rateLastTime = new Array(resource.nodes.length);

        /* Carry over rateAngles when the new node table still means the same thing node
         * for node, so a re-bake (e.g. a bearing's quantised RPM changing) does not make
         * the cap visibly snap back to angle zero. Conservative on purpose: if the node
         * count or per-node kind differs, the old angles no longer describe the new
         * nodes and must be discarded. */
        var canCarryRate = !!oldNodes && !!oldRateAngles && oldNodes.length === resource.nodes.length;
        if (canCarryRate) {
            for (var k = 0; k < resource.nodes.length; k++) {
                if (oldNodes[k].kind !== resource.nodes[k].kind) {
                    canCarryRate = false;
                    break;
                }
            }
        }

        for (var j = 0; j < resource.nodes.length; j++) {
            entry.rateAngles[j] = canCarryRate ? oldRateAngles[j] : 0;
            /* Null even when carrying the angle over, so the next writeTransform call
             * re-seeds the timestamp instead of integrating across the whole gap since
             * the last frame before this rebuild - that gap would otherwise be counted
             * as real elapsed rotation and the part would jump by however long the
             * re-bake took. */
            entry.rateLastTime[j] = null;
        }

        /* Placed by the next frame; adding it already positioned avoids a one-frame
         * flash at the origin. */
        writeTransform(entry, 1);
        root.add(mesh);
    }

    // -----------------------------------------------------------------------------
    // Interpolation
    // -----------------------------------------------------------------------------

    function onFrame() {
        frameCount++;
        var renderAt = performance.now() - intervalMs * DELAY_FACTOR;

        for (var id in objects) {
            var entry = objects[id];
            if (!entry.mesh || !entry.to) {
                continue;
            }
            var span = entry.to.t - entry.from.t;
            var alpha = span > 0 ? (renderAt - entry.from.t) / span : 1;
            writeTransform(entry, alpha < 0 ? 0 : (alpha > 1 ? 1 : alpha));
        }
        notifyFrameListeners();
    }

    // -----------------------------------------------------------------------------
    // Public API for other scripts
    // -----------------------------------------------------------------------------
    //
    // window.__bluemap3d.apiVersion       (number, 1)
    // window.__bluemap3d.objectTransform(id[, out])
    // window.__bluemap3d.onFrame(callback) -> unregister function
    //
    // For another BlueMap add-on's browser script that draws its own three.js models and
    // needs them to follow a BlueMap3D object exactly, in the same frame - a minecart
    // under a Create minecart contraption, a player sitting on a contraption.
    //
    // Ids are the feed's "id": the provider id, a slash, then the provider's own object
    // id, e.g. "create_contraptions/minecraft/overworld/<entity uuid>" for a Create
    // contraption, "create_contraptions/minecraft/overworld/<train uuid>/<carriage index>"
    // for a carriage. See entities3d.json for the ids that currently exist.
    //
    // objectTransform returns the transform written to that object's mesh in the current
    // frame - interpolated, or turned on by its spin - in BlueMap world (block)
    // coordinates: {position: [x, y, z], quaternion: [x, y, z, w]}. "position" is the
    // world position of the object's pivot and "quaternion" its rotation about that pivot,
    // exactly as the feed defines pos and rot. It returns null, and never throws, when
    // the id is unknown, the object's mesh is not loaded yet, or the object is hidden
    // because the map being viewed is of another dimension. Pass an object of the same
    // shape as "out" to have it filled instead of a new one allocated.
    //
    // onFrame calls back once per rendered frame, right after every object's transform has
    // been written, so a follower reading objectTransform from it is in step with this
    // frame. It is driven by BlueMap's bluemapRenderFrame event, so it is not called at all
    // while the map is not rendering - a hidden tab, a minimised window - and neither is
    // anything else that moves objects. A callback that throws is logged once and kept.
    //
    // window.__bluemap3d itself only exists once BlueMap3D has attached to BlueMap's
    // viewer; a "bluemap3dReady" event is dispatched on window at that moment, so a script
    // that loads earlier can wait for it instead of polling.

    var API_VERSION = 1;

    /* {callback, failed} */
    var frameListeners = [];

    function notifyFrameListeners() {
        if (frameListeners.length === 0) {
            return;
        }
        var listeners = frameListeners.slice();
        for (var i = 0; i < listeners.length; i++) {
            var listener = listeners[i];
            try {
                listener.callback();
            } catch (e) {
                if (!listener.failed) {
                    listener.failed = true;
                    console.error(LOG, "an onFrame callback threw; it stays registered,"
                        + " but further errors from it are not logged.", e);
                }
            }
        }
    }

    function onFrameListener(callback) {
        if (typeof callback !== "function") {
            throw new TypeError("onFrame needs a function");
        }
        var listener = {callback: callback, failed: false};
        frameListeners.push(listener);
        return function unregister() {
            var index = frameListeners.indexOf(listener);
            if (index >= 0) {
                frameListeners.splice(index, 1);
            }
        };
    }

    function objectTransform(id, out) {
        try {
            var entry = objects[id];
            if (!entry || !entry.mesh || !entry.to || !entry.mesh.visible) {
                return null;
            }
            var p = entry.mesh.position;
            var q = entry.mesh.quaternion;
            if (!out || !out.position || !out.quaternion) {
                out = {position: [0, 0, 0], quaternion: [0, 0, 0, 1]};
            }
            out.position[0] = p.x;
            out.position[1] = p.y;
            out.position[2] = p.z;
            out.quaternion[0] = q.x;
            out.quaternion[1] = q.y;
            out.quaternion[2] = q.z;
            out.quaternion[3] = q.w;
            return out;
        } catch (e) {
            return null;
        }
    }

    function writeTransform(entry, alpha) {
        var from = entry.from || entry.to;
        var to = entry.to;
        if (!from || !to || !entry.mesh) {
            return;
        }
        var mesh = entry.mesh;

        mesh.position.set(
            from.pos[0] + (to.pos[0] - from.pos[0]) * alpha,
            from.pos[1] + (to.pos[1] - from.pos[1]) * alpha,
            from.pos[2] + (to.pos[2] - from.pos[2]) * alpha
        );

        if (entry.spin) {
            /* Not delayed: the spin prediction is valid from the newest sample onwards,
             * so there is nothing to wait for. Position above still is. */
            spinRotation(entry.spin, performance.now(), mesh.quaternion);
        } else {
            /* Slerp rather than lerp: a component-wise blend of two quaternions is not a
             * rotation, and shows up as an object shrinking as it turns. */
            mesh.quaternion
                .set(from.rot[0], from.rot[1], from.rot[2], from.rot[3])
                .slerp(
                    _scratch.set(to.rot[0], to.rot[1], to.rot[2], to.rot[3]),
                    alpha
                );
        }

        if (entry.nodeGroups) {
            /* One travel for the whole object, in blocks, signed along entry.roll. Each
             * node then flips it into its own frame with its own sign and divides by its
             * own radius or period - the per-node part of the sum is a constant, so the
             * parts of one mechanism can never drift apart no matter how long they run. */
            var travel = entry.odometer + alpha * entry.segmentTravel;

            for (var i = 0; i < entry.nodeGroups.length; i++) {
                var node = entry.nodes[i];
                var group = entry.nodeGroups[i];
                var value = travel * entry.nodeSigns[i];

                if (node.kind === KIND_OSCILLATE) {
                    /* No pivot to cancel: the offset is added straight to the baked
                     * position along the declared axis. */
                    var offset = node.period > 0 ? node.radius * Math.sin(value / node.period) : 0;
                    group.position.set(
                        node.axis.x * offset, node.axis.y * offset, node.axis.z * offset);
                } else if (node.kind === KIND_ORBIT) {
                    /* An orbit node's "pivot" is a displacement, not a point: the vector
                     * from the centre of the circle out to where the part was baked. Turn
                     * that one vector about the axis and you have the part's position on
                     * the circle, relative to the same centre.
                     *
                     * group.position ends up as that turned vector while nodeMesh's own
                     * position (set once, in replaceMesh) stays at minus the unturned
                     * one, so the two cancel exactly at theta = 0 - the baked pose IS the
                     * rest pose - and away from zero they differ by the orbit offset and
                     * nothing else. The group's quaternion is never touched, so the part
                     * is displaced and never turned, which is the whole of KIND_ORBIT's
                     * contract.
                     *
                     * The rest direction has to come from the file like this. Deriving it
                     * from the axis instead - the only other thing a node carries - gives
                     * a direction that is right for one axis direction and wrong for the
                     * three others, which is exactly how a bogey pin ended up orbiting a
                     * point beside its axle rather than the axle. */
                    var theta = node.period > 0 ? value / node.period : 0;
                    group.position.copy(node.pivot).applyAxisAngle(node.axis, theta);
                } else if (node.kind === KIND_RATE) {
                    /* Driven by wall-clock time, not by "value" (the odometer) - a
                     * KIND_RATE part turns even while its object stands still, so travel
                     * has nothing to offer it. performance.now() is monotonic, unlike
                     * Date.now(), so a system clock change never shows up as a jump. */
                    var t = performance.now();
                    var last = entry.rateLastTime[i];
                    var dt = last === null ? 0 : (t - last) / 1000;
                    if (dt < 0 || dt > MAX_RATE_DT_SECONDS) {
                        dt = 0;
                    }
                    entry.rateLastTime[i] = t;
                    entry.rateAngles[i] += node.rate * dt;
                    group.quaternion.setFromAxisAngle(node.axis, entry.rateAngles[i]);
                } else {
                    /* Divided by radius here rather than once per segment, so that the
                     * accumulated quantity stays the object's travel in blocks and every
                     * kind reads the same odometer. radius is constant for as long as the
                     * node table is, and a re-bake zeroes the odometer anyway, so nothing
                     * is reinterpreted under a changed divisor. */
                    group.quaternion.setFromAxisAngle(
                        node.axis, node.radius > 0 ? value / node.radius : 0);
                }
            }
        }
    }

    var _scratch = null;
    var _spinCorrection = null;
    var UP = null;

    /**
     * A row's "spin" as {axis, rate}, with the sign folded into the axis so rate is always
     * positive, or null for none: absent, malformed, zero, or not finite. Null means the
     * object uses the ordinary interpolation, exactly as if spin did not exist.
     */
    function parseSpin(raw) {
        if (!Array.isArray(raw) || raw.length !== 4) {
            return null;
        }
        for (var i = 0; i < 4; i++) {
            if (typeof raw[i] !== "number" || !isFinite(raw[i])) {
                return null;
            }
        }
        var axis = new THREE.Vector3(raw[0], raw[1], raw[2]);
        var rate = raw[3];
        if (axis.lengthSq() < 1e-12 || rate === 0) {
            return null;
        }
        axis.normalize();
        if (rate < 0) {
            axis.negate();
            rate = -rate;
        }
        return {axis: axis, rate: rate};
    }

    /**
     * Folds one sample into an object's spin state. See SPIN_CORRECTION_TAU_MS.
     *
     * The new state predicts R(axis, rate * (t - sampleTime)) * rot. When it continues an
     * existing spin, the rotation on screen right now is kept exactly by starting the new
     * state with a correction equal to the difference, so a sample never moves anything by
     * itself; it only changes where the object glides to. It snaps - no correction at all -
     * when there is nothing to continue: the object was not spinning (first sighting, or
     * the server just handed over from its cache, which it marks by publishing one sample
     * without a spin), the previous sample is more than SPIN_GAP_INTERVALS old, the axis
     * changed, or the difference is more than a real desync could explain (see
     * SPIN_DESYNC_FRACTION).
     *
     * Leaving spin (rate now zero or absent) holds the newest sample, rather than letting
     * the delayed interpolation drag the object back through the last interval.
     */
    function updateSpin(entry, row, sampleTime, now) {
        var spin = parseSpin(row.spin);
        if (!spin) {
            if (entry.spin) {
                entry.from = entry.to;
                entry.spin = null;
            }
            return;
        }
        var next = {
            axis: spin.axis,
            rate: spin.rate,
            q: new THREE.Quaternion(row.rot[0], row.rot[1], row.rot[2], row.rot[3]).normalize(),
            t: sampleTime,
            corr: new THREE.Quaternion(),
            corrT: now
        };

        var prev = entry.spin;
        if (prev) {
            var gap = sampleTime - prev.t > SPIN_GAP_INTERVALS * intervalMs;
            var shown = spinRotation(prev, now, new THREE.Quaternion());
            var predicted = spinRotation(next, now, new THREE.Quaternion());
            var error = shown.multiply(predicted.invert());
            var angle = 2 * Math.acos(Math.min(1, Math.abs(error.w)));
            var sameAxis = prev.axis.dot(next.axis) >= SPIN_AXIS_SNAP_DOT;
            var bound = spinCorrectionBound(next.rate);
            if (!gap && sameAxis && angle <= bound) {
                next.corr.copy(error);
            } else {
                debug("spin: snapped", row.id, {angle: angle, bound: bound, sameAxis: sameAxis, gap: gap});
            }
        }
        entry.spin = next;
    }

    /** The largest correction glided through at this rate; see SPIN_DESYNC_FRACTION. */
    function spinCorrectionBound(rate) {
        var bound = rate * (intervalMs / 1000) * SPIN_DESYNC_FRACTION;
        return Math.min(SPIN_MAX_CORRECTION_RADIANS, Math.max(SPIN_MIN_CORRECTION_RADIANS, bound));
    }

    /**
     * A spin state's rotation at browser time t, written into out: the sample turned on by
     * rate for the time since it was taken, about the world axis (so on the left), with the
     * decaying correction on the left of that.
     */
    function spinRotation(spin, t, out) {
        var elapsedS = Math.max(0, t - spin.t) / 1000;
        out.setFromAxisAngle(spin.axis, (spin.rate * elapsedS) % (Math.PI * 2)).multiply(spin.q);
        var weight = Math.exp(-Math.max(0, t - spin.corrT) / SPIN_CORRECTION_TAU_MS);
        if (weight > 1e-4) {
            _spinCorrection.set(0, 0, 0, 1).slerp(spin.corr, weight);
            out.premultiply(_spinCorrection);
        }
        return out;
    }

    /**
     * The forward direction a single node is driven by, as a unit vector in the object's
     * local (mesh) frame.
     *
     * Not the same derivation for every kind, and that difference is the whole point. A
     * spin or an orbit declares an AXLE: the part turns about it, so the direction that
     * drives it is perpendicular to it, normalize(cross(axis, UP)). An oscillation
     * declares the SLIDE direction itself - a bogey piston's axis is the line it
     * reciprocates along, which already points along the rails - so crossing it with UP
     * would hand back the sideways direction instead, and the part would be driven by the
     * object's lateral wobble rather than by how far it went. That is exactly what used
     * to happen.
     *
     * Returns a zero vector when there is no meaningful direction: an axle within ~6
     * degrees of vertical, where the normalised cross product is dominated by float error
     * and gives a plausible but random direction.
     */
    function nodeForward(node) {
        var forward;
        if (node.kind === KIND_OSCILLATE) {
            forward = node.axis.clone();
        } else {
            forward = node.axis.clone().cross(UP);
        }
        if (forward.lengthSq() < 0.01) {
            return new THREE.Vector3(0, 0, 0);
        }
        return forward.normalize();
    }

    /**
     * The one direction an object's travel is measured along, in its local frame, or null
     * if none of its nodes offers one.
     *
     * Taken from the first node that has a usable forward direction, which for a bogey is
     * a wheel. Any of them would do - what matters is that all the nodes of one object
     * agree on one direction, so their signs (see replaceMesh) are all relative to the
     * same thing.
     */
    function entryRoll(nodes) {
        for (var i = 0; i < nodes.length; i++) {
            if (nodes[i].kind === KIND_RATE) {
                /* Driven by wall-clock time, never by travel, so its axis says nothing
                 * about which way the object goes. */
                continue;
            }
            var forward = nodeForward(nodes[i]);
            if (forward.lengthSq() > 0) {
                return forward;
            }
        }
        return null;
    }

    /* A speed no real vehicle in this mod reaches under its own power. Anything faster
     * over one segment is a teleport or a chunk-load pop, and clamping it to zero travel
     * is what stops that from spinning the wheels hundreds of revolutions. */
    var MAX_PLAUSIBLE_BLOCKS_PER_SECOND = 40;

    /**
     * How far the object moved over the segment (from -> to), in blocks, signed along
     * roll - one number for the object, not one per node.
     *
     * Per object and not per node on purpose, and the shape it replaced looked deliberate
     * enough to be worth saying why. The distance a carriage covered is a property of the
     * carriage; every part that distance drives - wheel, piston, crank pin - has to read
     * the same number, because they are one mechanism and their whole relationship is
     * that they share one drive angle. Deriving a separate travel per node from that
     * node's own axis let each one integrate a different projection of the same
     * displacement, and once the projections differ at all the parts drift apart without
     * bound: a bogey's pistons and wheels ended up hundreds of blocks of travel apart
     * after a few minutes on a loop. Nodes still differ from each other, but only by a
     * constant applied at render time - a sign, and a radius or period - which cannot
     * accumulate.
     *
     * Computed once here from the segment's starting orientation rather than per frame
     * from the interpolated one. writeTransform slerps between from.rot and to.rot, so a
     * per-frame recomputation would make odometer + alpha * travel non-monotonic in alpha
     * and the parts would visibly hunt back and forth through a curve.
     */
    function segmentTravel(roll, from, to) {
        var fromRot = _scratch.set(from.rot[0], from.rot[1], from.rot[2], from.rot[3]);
        var delta = new THREE.Vector3(
            to.pos[0] - from.pos[0],
            to.pos[1] - from.pos[1],
            to.pos[2] - from.pos[2]
        );
        var local = delta.applyQuaternion(fromRot.clone().invert());
        var travel = local.dot(roll);

        /* Clamp implausible segments to zero travel, so a teleport or chunk-load pop
         * does not spin the wheels hundreds of revolutions. */
        var elapsedS = Math.max((to.t - from.t) / 1000, 0.001);
        if (Math.abs(travel) > MAX_PLAUSIBLE_BLOCKS_PER_SECOND * elapsedS) {
            return 0;
        }
        return travel;
    }

    // -----------------------------------------------------------------------------
    // Terrain reload
    // -----------------------------------------------------------------------------

    /**
     * Re-downloads terrain tiles when the server says it re-rendered some.
     *
     * BlueMap's webapp never does this by itself. Its one-second update loop only calls
     * followPlayerMarkerWorld(), and tile urls carry a cache hash that is fixed for the
     * session - so a viewer who leaves the page open keeps seeing the terrain as it was
     * when they opened it, however many times the server re-rendered it. That is what
     * makes a turtle's mined-out tunnel, or the frozen copy of a turtle baked into a
     * tile, appear permanent.
     *
     * clearTileCache() is BlueMap's own method for this: it installs a fresh
     * revalidatedUrls set into every tile loader, which is what lets a repeat request
     * actually reach the server instead of the browser cache.
     */
    function maybeReloadTerrain(version) {
        if (typeof version !== "number") {
            debug("terrain: no tilesVersion in feed (old server?), skipping");
            return;
        }
        if (tileReloadMinMs <= 0) {
            debug("terrain: reloading disabled (tileReloadMinSeconds = 0)");
            return;
        }
        if (tilesVersion === null) {
            /* First feed: nothing has gone stale yet, and reloading on connect would just
             * make every viewer re-download the map for no reason. */
            tilesVersion = version;
            console.info(LOG, "terrain: baseline tilesVersion =", version);
            return;
        }
        if (version === tilesVersion) {
            return;
        }

        var now = Date.now();
        var since = now - lastTileReload;
        if (since < tileReloadMinMs) {
            /* Once per window, not once per poll: at two polls a second this was ten
             * identical lines between every reload. */
            if (!rateLimitNoted) {
                rateLimitNoted = true;
                debug("terrain: changes pending, waiting out the "
                    + tileReloadMinMs + "ms rate limit");
            }
            return;
        }
        rateLimitNoted = false;

        console.info(LOG, "terrain: tilesVersion " + tilesVersion + " -> " + version
            + ", reloading tiles");
        tilesVersion = version;
        reloadTerrain("version " + version);
    }

    /** mapId -> { "x,z": [x, z] } of tiles the server says changed. */
    var dirtyTiles = Object.create(null);

    function collectDirtyTiles(fromFeed) {
        if (!fromFeed) {
            return;
        }
        for (var mapId in fromFeed) {
            var list = fromFeed[mapId];
            if (!list || !list.length) {
                continue;
            }
            var bucket = dirtyTiles[mapId] || (dirtyTiles[mapId] = Object.create(null));
            for (var i = 0; i < list.length; i++) {
                bucket[list[i][0] + "," + list[i][1]] = list[i];
            }
        }
    }

    /**
     * Replaces exactly the tiles the server said changed.
     *
     * Two deliberate restrictions, both learned the hard way:
     *
     * Only the named tiles are touched. Dropping every loaded tile and re-requesting them
     * blanks the map for as long as the round trip takes, which reads as the whole page
     * flashing black several times a minute.
     *
     * Only hires tiles are touched. Lowres is the zoomed-out overview, drawn from three
     * separate LOD managers on a coarser grid, and a turtle-sized edit is invisible at that
     * scale - so unloading them costs a full-screen flash to show nothing. When the viewer
     * is zoomed out far enough that hires is not loaded, this correctly does nothing.
     */
    function reloadTerrain(reason) {
        lastTileReload = Date.now();
        try {
            var map = viewer.map;
            if (!map) {
                return;
            }
            var mapId = map.data ? map.data.id : null;
            var bucket = mapId ? dirtyTiles[mapId] : null;
            var keys = bucket ? Object.keys(bucket) : [];
            if (!keys.length) {
                debug("terrain: nothing dirty on '" + mapId + "', skipping (" + reason + ")");
                return;
            }

            /* Installs a fresh revalidatedUrls set, which is what lets the re-request
             * actually reach the server instead of the browser's cache. */
            viewer.clearTileCache();

            var manager = map.hiresTileManager;
            var hash = window.BlueMap.hashTile;
            var replaced = 0;
            var notLoaded = 0;

            for (var i = 0; i < keys.length; i++) {
                var x = bucket[keys[i]][0];
                var z = bucket[keys[i]][1];
                var tile = manager.tiles.get(hash(x, z));
                if (tile) {
                    tile.unload();
                    manager.tiles.delete(hash(x, z));
                    manager.tryLoadTile(x, z);
                    replaced++;
                } else {
                    /* Off screen, or the viewer is zoomed past hires. Nothing to do - it
                     * will be fetched fresh if they come back to it. */
                    notLoaded++;
                }
            }
            dirtyTiles[mapId] = Object.create(null);

            console.info(LOG, "terrain (" + reason + "):", replaced, "hires tile(s) replaced,",
                notLoaded, "not on screen");
        } catch (e) {
            console.error(LOG, "could not reload terrain tiles", e);
        }
    }

    // -----------------------------------------------------------------------------
    // Visibility
    // -----------------------------------------------------------------------------

    /**
     * Hides objects whose dimension is not rendered by the map currently on screen.
     *
     * The webapp's Map object knows its id but not which world it shows, so the
     * server publishes the dimension-to-map-ids mapping in the feed.
     */
    function applyVisibility() {
        var map = viewer && viewer.map;
        var mapId = map && map.data ? map.data.id : null;

        for (var id in objects) {
            var entry = objects[id];
            if (!entry.mesh) {
                continue;
            }
            var allowed = dimensionMaps[entry.dimension];
            entry.mesh.visible = !mapId || !allowed || allowed.indexOf(mapId) >= 0;
        }
    }

    // -----------------------------------------------------------------------------
    // .bm3d loading
    // -----------------------------------------------------------------------------

    function loadMesh(url) {
        if (!meshCache[url]) {
            meshCache[url] = fetch(url, {cache: "force-cache"})
                .then(function (response) {
                    if (!response.ok) {
                        throw new Error("HTTP " + response.status);
                    }
                    return response.arrayBuffer();
                })
                .then(decode)
                .catch(function (e) {
                    /* Do not cache a failure forever; a re-bake may fix it. */
                    delete meshCache[url];
                    throw e;
                });
        }
        return meshCache[url];
    }

    /**
     * Decodes the .bm3d format written by Bm3dWriter.
     *
     * Layout, little-endian, every typed array 4-byte aligned so it can be wrapped
     * over the buffer with no copying:
     *
     *   0   char[4]     "BM3D"
     *   4   u32         format version (1 to 5)
     *   8   u32         vertex count
     *   12  u32         index count
     *   16  u32         atlas url byte length
     *   20  u8[]        atlas url, utf-8, zero-padded to a 4-byte boundary
     *       f32[v*3]    positions, block units relative to the pivot
     *       f32[v*2]    uvs
     *       u32[i]      indices
     *       u8[v*3]     vertex colours, RGB, zero-padded to a 4-byte boundary
     *
     * v2 and up, immediately after the colour padding:
     *
     *       u32         static index count: the parent's draw range is [0, this)
     *       u32         node count
     *       node[]      one per animated part, in draw order:
     *                     u32     kind (v3+ only; a v2 node is always kind 0), see the
     *                             KIND_* constants below
     *                     u32     index start
     *                     u32     index count
     *                     f32[3]  pivot, block units relative to the object pivot
     *                     f32[3]  axis, normalised
     *                     f32     radius, block units
     *                     f32     period, the divisor in sin(travel / period) /
     *                             travel / period, block units - a full cycle is
     *                             2 * PI * period of travel, not period itself
     *                             (v3+ only; a v2 node has none, and kind 0 ignores
     *                             it anyway)
     *                     f32     rate, radians per second (v4+ only; kinds other than
     *                             KIND_RATE ignore it)
     */
    function decode(buffer) {
        var view = new DataView(buffer);

        if (view.getUint8(0) !== 0x42 || view.getUint8(1) !== 0x4D
            || view.getUint8(2) !== 0x33 || view.getUint8(3) !== 0x44) {
            throw new Error("not a .bm3d file");
        }
        var version = view.getUint32(4, true);
        if (version < 1 || version > 5) {
            throw new Error("unsupported .bm3d version " + version);
        }

        var vertices = view.getUint32(8, true);
        var indexCount = view.getUint32(12, true);
        var urlLength = view.getUint32(16, true);

        var url = new TextDecoder("utf-8").decode(new Uint8Array(buffer, 20, urlLength));
        var offset = 20 + ((urlLength + 3) & ~3);

        var positions = new Float32Array(buffer, offset, vertices * 3);
        offset += vertices * 3 * 4;
        var uvs = new Float32Array(buffer, offset, vertices * 2);
        offset += vertices * 2 * 4;
        var indices = new Uint32Array(buffer, offset, indexCount);
        offset += indexCount * 4;
        var colors = new Uint8Array(buffer, offset, vertices * 3);
        offset += vertices * 3;
        offset = (offset + 3) & ~3;

        /* A v1 file has no trailer. Defaulting staticIndexCount to the whole index buffer
           is what keeps every turtle and ship rendering: a client that clamped the parent
           to an unset field would draw nothing at all. */
        var staticIndexCount = indexCount;
        var nodes = [];
        if (version >= 2) {
            staticIndexCount = view.getUint32(offset, true);
            offset += 4;
            var nodeCount = view.getUint32(offset, true);
            offset += 4;
            for (var i = 0; i < nodeCount; i++) {
                // A v2 file has no kind or period field at all - every one of its nodes
                // was implicitly a spin, and had no period to read.
                var kind = KIND_SPIN;
                if (version >= 3) {
                    kind = view.getUint32(offset, true);
                    offset += 4;
                }
                var indexStart = view.getUint32(offset, true);
                offset += 4;
                var nodeIndexCount = view.getUint32(offset, true);
                offset += 4;
                var pivot = new THREE.Vector3(
                    view.getFloat32(offset, true),
                    view.getFloat32(offset + 4, true),
                    view.getFloat32(offset + 8, true)
                );
                offset += 12;
                var axis = new THREE.Vector3(
                    view.getFloat32(offset, true),
                    view.getFloat32(offset + 4, true),
                    view.getFloat32(offset + 8, true)
                );
                offset += 12;
                var radius = view.getFloat32(offset, true);
                offset += 4;
                var period = 0;
                if (version >= 3) {
                    period = view.getFloat32(offset, true);
                    offset += 4;
                }
                // A v1-v3 file has no rate field at all - KIND_RATE did not exist yet,
                // so there is nothing for an older node to have meant by it.
                var rate = 0;
                if (version >= 4) {
                    rate = view.getFloat32(offset, true);
                    offset += 4;
                }

                var node = {
                    kind: kind,
                    indexStart: indexStart,
                    indexCount: nodeIndexCount,
                    pivot: pivot,
                    axis: axis,
                    radius: radius,
                    period: period,
                    rate: rate
                };
                nodes.push(node);
            }
        }

        var geometry = new THREE.BufferGeometry();
        geometry.setAttribute("position", new THREE.BufferAttribute(positions, 3));
        geometry.setAttribute("uv", new THREE.BufferAttribute(uvs, 2));
        /* normalized: true, so 0..255 arrives in the shader as 0..1. */
        geometry.setAttribute("color", new THREE.BufferAttribute(colors, 3, true));
        geometry.setIndex(new THREE.BufferAttribute(indices, 1));
        geometry.computeBoundingSphere();

        return {
            geometry: geometry,
            material: material(url),
            staticIndexCount: staticIndexCount,
            nodes: nodes,
            nodeGeometries: buildNodeGeometries(geometry, nodes)
        };
    }

    /**
     * Builds one child geometry per spinning node, sharing the parent's attribute and
     * index buffers with setDrawRange rather than copying them - copying per node would
     * re-upload the whole vertex buffer per wheel.
     *
     * Depends only on the file, so this runs once per cached resource and is then shared
     * by every object using that mesh url, including two identical carriages.
     */
    function buildNodeGeometries(geometry, nodes) {
        var position = geometry.attributes.position;
        var index = geometry.index;
        var result = [];

        for (var i = 0; i < nodes.length; i++) {
            var node = nodes[i];
            var nodeGeometry = new THREE.BufferGeometry();
            nodeGeometry.setAttribute("position", position);
            nodeGeometry.setAttribute("uv", geometry.attributes.uv);
            nodeGeometry.setAttribute("color", geometry.attributes.color);
            nodeGeometry.setIndex(index);
            nodeGeometry.setDrawRange(node.indexStart, node.indexCount);

            /* Centred on the pivot rather than fitted to the geometry, because the part
               rotates about that pivot: a sphere fitted to the static pose is swept outside
               by anything whose pivot is off-centre, and the part then gets frustum culled
               while still plainly on screen.

               A KIND_ORBIT or KIND_OSCILLATE node has no pivot point to centre on, so this
               centres on a near-origin vector instead and the sphere comes out larger than
               the part needs. That errs the safe way - an over-large sphere costs a part
               being drawn slightly more often than necessary, never a visible part being
               culled - and these are the smallest nodes in any mesh anyway. */
            var maxDistSq = 0;
            var end = node.indexStart + node.indexCount;
            for (var j = node.indexStart; j < end; j++) {
                var vi = index.array[j];
                var dx = position.array[vi * 3] - node.pivot.x;
                var dy = position.array[vi * 3 + 1] - node.pivot.y;
                var dz = position.array[vi * 3 + 2] - node.pivot.z;
                var distSq = dx * dx + dy * dy + dz * dz;
                if (distSq > maxDistSq) {
                    maxDistSq = distSq;
                }
            }
            nodeGeometry.boundingSphere = new THREE.Sphere(node.pivot.clone(), Math.sqrt(maxDistSq));

            result.push(nodeGeometry);
        }

        return result;
    }

    var materialCache = Object.create(null);

    function material(atlasUrl) {
        if (materialCache[atlasUrl]) {
            return materialCache[atlasUrl];
        }
        var texture = new THREE.TextureLoader().load(atlasUrl);
        texture.magFilter = THREE.NearestFilter;
        texture.minFilter = THREE.NearestFilter;
        texture.generateMipmaps = false;
        /* Minecraft measures v from the top of a texture, and the baker emits uvs in
         * that convention. three.js flips images on upload by default, which would
         * turn every face upside down. */
        texture.flipY = false;
        if (THREE.SRGBColorSpace) {
            texture.colorSpace = THREE.SRGBColorSpace;
        }

        var result = new THREE.MeshBasicMaterial({
            map: texture,
            /* Unlit on purpose. The marker scene contains no lights, so anything
             * light-dependent renders black. Minecraft's own directional face shading
             * is baked into the vertex colours instead, which is also what makes these
             * meshes sit correctly next to BlueMap's shader-lit terrain. */
            vertexColors: true,
            /* Winding is not guaranteed consistent across every model in a pack, and a
             * real depth buffer makes single-sided rendering an unnecessary risk. */
            side: THREE.DoubleSide,
            /* Cutout textures - glass, leaves, the turtle's translucent parts. */
            transparent: false,
            alphaTest: 0.5
        });
        materialCache[atlasUrl] = result;
        return result;
    }

    // -----------------------------------------------------------------------------
    // Teardown
    // -----------------------------------------------------------------------------

    function disposeAll() {
        disposed = true;
        if (pollTimer) {
            clearTimeout(pollTimer);
            pollTimer = null;
        }
        Object.keys(objects).forEach(remove);
        Object.keys(meshCache).forEach(function (url) {
            meshCache[url].then(function (resource) {
                /* Disposed together, never piecemeal: three.js drops the shared index
                 * attribute's GL buffer on any single dispose, which would force the
                 * parent's buffer to be re-uploaded on the next frame. */
                resource.geometry.dispose();
                resource.nodeGeometries.forEach(function (nodeGeometry) {
                    nodeGeometry.dispose();
                });
            }).catch(function () {
            });
        });
        Object.keys(materialCache).forEach(function (url) {
            if (materialCache[url].map) {
                materialCache[url].map.dispose();
            }
            materialCache[url].dispose();
        });
        meshCache = Object.create(null);
        materialCache = Object.create(null);
    }

    // -----------------------------------------------------------------------------

    waitForBlueMap(0);
})();
