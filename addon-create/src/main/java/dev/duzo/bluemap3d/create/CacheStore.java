package dev.duzo.bluemap3d.create;

import de.bluecolored.bluemap.api.BlueMapAPI;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the Create providers' {@link SavedCache} files live, and when they are written.
 *
 * <h2>Where</h2>
 * Under BlueMap's own data directory, {@code <data>/bluemap3d/cache/<dimension>/<file>},
 * resolved the same way core finds that directory: the parent of
 * {@code BlueMapAPI.getWebApp().getWebRoot()} - see core's {@code BlueMap3DMod}. That is
 * where everything else this mod writes already lives, rather than in the world save. The
 * dimension folder is {@code <namespace>+<path>} with every {@code /} of the path turned
 * into {@code +}: neither character can appear in a resource location otherwise, so the
 * name is unambiguous, and it is a single path segment, so a path like {@code a/../b}
 * cannot climb out of the cache folder.
 *
 * <p>The web root itself is served to anyone who can reach the map, so a resolved
 * directory inside it is refused outright. If BlueMap's API or web root is not available
 * when a level first needs its caches, that level runs without persistence for the rest
 * of the run - in memory only, logged once - and nothing falls back to any other
 * location. A resolved directory is remembered until the server stops, because BlueMap disables its
 * API on {@code ServerStoppingEvent}, before the final world save this has to follow.
 *
 * <p>Since the files are outside the world save, they are not part of a world backup.
 * After restoring an older world, a cached entry may describe a contraption, bearing or
 * station that the restored world does not have, or has somewhere else; it is published
 * until its chunk loads and the providers' ordinary checks drop or replace it. A spin
 * sampled at a game time later than the restored world's simply holds still until then.
 *
 * <h2>When</h2>
 * Each level's caches are written, if dirty, on that level's {@link LevelEvent.Save}:
 * Forge posts it at the end of {@code ServerLevel.save}, which runs for every autosave,
 * {@code /save-all}, and the final save in {@code MinecraftServer.stopServer} - after
 * {@code ServerStoppingEvent} and before {@code ServerStoppedEvent}. {@link #saveAll} runs
 * once more on {@code ServerStoppedEvent}, ahead of the providers' {@code clear()}, so
 * nothing marked dirty after that last level save is dropped either. A level with saving
 * turned off ({@code /save-off}) gets no {@code LevelEvent.Save} from an autosave, and so
 * its caches are not written then either.
 *
 * <p>All of it runs on the server thread, the same thread providers mark caches dirty on.
 */
public final class CacheStore {

    private static final Logger LOGGER = LoggerFactory.getLogger("BlueMap3D/Create");

    private final Map<ServerLevel, List<SavedCache>> caches = new ConcurrentHashMap<>();

    /** The resolved cache directory; {@code null} until it has been resolved. */
    private Path directory;
    /** Whether "unavailable" has been logged this run, so it is logged once. */
    private boolean unavailableLogged;

    /**
     * Opens a level's cache file {@code fileName}, reading it if it exists. Returns a
     * memory-only cache if no directory can be resolved; see the class header.
     */
    SavedCache open(ServerLevel level, String fileName, int version) {
        Path dir = directory();
        Path file = dir == null ? null : dir.resolve(dimensionFolder(level)).resolve(fileName).normalize();
        if (file != null && !file.startsWith(dir)) {
            file = null;
        }
        SavedCache cache = new SavedCache(file, version);
        caches.computeIfAbsent(level, l -> new ArrayList<>()).add(cache);
        return cache;
    }

    @SubscribeEvent
    public void onLevelSave(LevelEvent.Save event) {
        if (event.getLevel() instanceof ServerLevel level) {
            List<SavedCache> list = caches.get(level);
            if (list != null) {
                list.forEach(SavedCache::save);
            }
        }
    }

    /** Writes every dirty cache of every level. */
    public void saveAll() {
        caches.values().forEach(list -> list.forEach(SavedCache::save));
    }

    /** Forgets every open cache and the resolved directory. Called once the server has stopped. */
    public void clear() {
        caches.clear();
        directory = null;
        unavailableLogged = false;
    }

    /**
     * The cache directory, resolving it if that has not succeeded yet this run. A failure
     * is not remembered, so a level opened once BlueMap is up still gets persistence; only
     * the first failure is logged.
     */
    private Path directory() {
        if (directory == null) {
            String problem;
            try {
                Optional<BlueMapAPI> api = BlueMapAPI.getInstance();
                problem = api.isEmpty() ? "BlueMap's API is not enabled" : null;
                if (api.isPresent()) {
                    Path webRoot = api.get().getWebApp().getWebRoot();
                    Path dir = cacheDirectoryFor(webRoot);
                    if (dir == null) {
                        problem = "no usable directory beside BlueMap's web root " + webRoot;
                    } else {
                        directory = dir;
                    }
                }
            } catch (RuntimeException e) {
                problem = e.toString();
            }
            if (problem != null && !unavailableLogged) {
                unavailableLogged = true;
                LOGGER.warn("Create caches of levels opened now are kept in memory only, not saved: {}", problem);
            }
        }
        return directory;
    }

    /**
     * {@code <parent of webRoot>/bluemap3d/cache}, or {@code null} if the web root has no
     * parent or the result would land inside the publicly served web root.
     */
    private static Path cacheDirectoryFor(Path webRoot) {
        if (webRoot == null) {
            return null;
        }
        Path served = webRoot.toAbsolutePath().normalize();
        Path dataRoot = served.getParent();
        if (dataRoot == null) {
            return null;
        }
        Path dir = dataRoot.resolve("bluemap3d").resolve("cache").normalize();
        return dir.startsWith(served) ? null : dir;
    }

    private static String dimensionFolder(ServerLevel level) {
        ResourceLocation dim = level.dimension().location();
        return dim.getNamespace() + "+" + dim.getPath().replace('/', '+');
    }
}
