package es.david.minecraftia;

import com.flowpowered.math.vector.Vector2i;
import com.flowpowered.math.vector.Vector3d;
import com.google.gson.Gson;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.markers.POIMarker;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.dynmap.DynmapCommonAPI;
import org.dynmap.DynmapCommonAPIListener;
import org.dynmap.markers.Marker;
import org.dynmap.markers.MarkerAPI;
import org.dynmap.markers.MarkerIcon;
import org.dynmap.markers.MarkerSet;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

final class MapMarkers {
    private static final String GROUP = "minecraftia_puntos";
    private static final String GROUP_LABEL = "Marcadores de MinecraftIA";
    private static final NamespacedKey OVERWORLD = NamespacedKey.minecraft("overworld");
    private static final NamespacedKey NETHER = NamespacedKey.minecraft("the_nether");
    private static final Gson JSON = new Gson();
    private final MinecraftIaPlugin plugin;
    private final Path file;
    private List<Pin> pins = List.of();
    private final List<Backend> maps = new ArrayList<>();
    private boolean storageReady;

    record Pin(String id, String world, String label, GameActionRequest.Icon icon, double x, double y, double z) {
        String coordinates() {
            return String.format(Locale.ROOT, "X %.2f, Y %.2f, Z %.2f", x, y, z);
        }
        World loadedWorld() {
            return Bukkit.getWorld(Objects.requireNonNull(NamespacedKey.fromString(world)));
        }
    }

    private interface Backend {
        String name();
        boolean available(World world);
        void put(Pin pin, World world) throws IOException;
        void remove(Pin pin, World world);
        void close();
    }

    private record Placement(Backend map, Pin pin, World world) {}

    MapMarkers(MinecraftIaPlugin plugin) {
        this.plugin = plugin;
        file = plugin.getDataFolder().toPath().resolve("marcadores.json");
    }

    void start() {
        try {
            if (Files.exists(file)) {
                Pin[] saved = JSON.fromJson(Files.readString(file), Pin[].class);
                if (saved == null || !Arrays.stream(saved).allMatch(MapMarkers::valid))
                    throw new IOException("Formato de marcadores inválido");
                pins = List.of(saved);
            }
            storageReady = true;
        } catch (IOException | RuntimeException error) {
            plugin.getLogger().warning("No se pudo cargar marcadores.json. Revisa su formato antes de crear más marcadores.");
        }
        if (Bukkit.getPluginManager().isPluginEnabled("dynmap")) connect("Dynmap", DynmapBackend::new);
        if (Bukkit.getPluginManager().isPluginEnabled("BlueMap")) connect("BlueMap", BlueMapBackend::new);
    }

    private void connect(String name, java.util.function.Supplier<Backend> backend) {
        try { maps.add(backend.get()); }
        catch (LinkageError | RuntimeException e) {
            plugin.getLogger().warning("No se pudo conectar con " + name + ": " + e.getClass().getSimpleName());
        }
    }

    private static boolean valid(Pin pin) {
        return pin != null && pin.id() != null && pin.id().matches("[a-f0-9-]{36}") && pin.world() != null
                && NamespacedKey.fromString(pin.world()) != null && GameActionRequest.validLabel(pin.label())
                && pin.icon() != null && Double.isFinite(pin.x()) && Double.isFinite(pin.y()) && Double.isFinite(pin.z());
    }

    List<Pin> mark(Location origin, GameActionRequest request) throws IOException {
        if (!storageReady) throw new IllegalStateException("El archivo de marcadores necesita revisión.");
        if (maps.size() != 2) throw new IllegalStateException("Dynmap y BlueMap deben estar activos para marcar el punto.");
        World world = Objects.requireNonNull(origin.getWorld());
        var targets = new ArrayList<Location>();
        if (request.includeOrigin()) targets.add(origin);
        if (request.counterpart() != GameActionRequest.Counterpart.NONE) {
            boolean toOverworld = request.counterpart() == GameActionRequest.Counterpart.OVERWORLD;
            NamespacedKey sourceKey = toOverworld ? NETHER : OVERWORLD;
            NamespacedKey destinationKey = toOverworld ? OVERWORLD : NETHER;
            if (!world.getKey().equals(sourceKey) && (request.includeOrigin() || !world.getKey().equals(destinationKey)))
                throw new IllegalStateException(toOverworld
                        ? "Pide el punto equivalente del Overworld desde el Nether."
                        : "Pide el punto equivalente del Nether desde el Overworld.");
            World destination = Bukkit.getWorld(destinationKey);
            if (destination == null)
                throw new IllegalStateException(toOverworld
                        ? "El Overworld todavía no está disponible."
                        : "El Nether todavía no está disponible.");
            double scale = world.getCoordinateScale() / destination.getCoordinateScale();
            double y = Math.clamp(origin.getY(), destination.getMinHeight(), destination.getMaxHeight() - 1);
            targets.add(new Location(destination, origin.getX() * scale, y, origin.getZ() * scale));
        }

        var selected = new ArrayList<Pin>();
        var additions = new ArrayList<Pin>();
        for (Location target : targets) {
            World targetWorld = Objects.requireNonNull(target.getWorld());
            for (Backend map : maps) {
                if (!map.available(targetWorld))
                    throw new IllegalStateException(map.name() + " aún no tiene listo el mapa de " + targetWorld.getName() + ".");
            }
            Pin point = pin(target, request);
            Pin existing = pins.stream().filter(saved -> saved.id().equals(point.id())).findFirst().orElse(null);
            selected.add(existing == null ? point : existing);
            if (existing == null) additions.add(point);
        }
        if (additions.isEmpty()) return List.copyOf(selected);

        var placed = new ArrayList<Placement>();
        try {
            for (Pin pin : additions) {
                World target = Objects.requireNonNull(pin.loadedWorld());
                for (Backend map : maps) {
                    placed.add(new Placement(map, pin, target));
                    map.put(pin, target);
                }
            }
            var all = new ArrayList<>(pins);
            all.addAll(additions);
            save(all);
            pins = List.copyOf(all);
        } catch (IOException | RuntimeException e) {
            for (Placement placement : placed.reversed()) {
                try { placement.map().remove(placement.pin(), placement.world()); }
                catch (RuntimeException rollback) { e.addSuppressed(rollback); }
            }
            throw e;
        }
        return List.copyOf(selected);
    }

    private static Pin pin(Location at, GameActionRequest request) {
        String world = Objects.requireNonNull(at.getWorld()).getKey().toString();
        String value = world + ":" + at.getBlockX() + ":" + at.getBlockY() + ":" + at.getBlockZ() + ":" + request.label();
        String id = UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
        return new Pin(id, world, request.label(), request.icon(), at.getX(), at.getY(), at.getZ());
    }

    private void save(List<Pin> entries) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), "marcadores-", ".tmp");
        try {
            Files.writeString(temporary, JSON.toJson(entries));
            try { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void restore(Backend map) {
        for (Pin point : pins) {
            World world = point.loadedWorld();
            if (world == null || !map.available(world)) continue;
            try { map.put(point, world); }
            catch (IOException | RuntimeException error) {
                plugin.getLogger().warning("No se pudo restaurar el marcador " + point.id() + " en " + map.name() + ".");
            }
        }
    }

    String status() {
        return "Integraciones de mapas: " + maps.size() + "/2. Marcadores guardados: " + pins.size() + ".";
    }

    void close() {
        for (Backend map : maps) map.close();
    }

    private InputStream asset(GameActionRequest.Icon icon) throws IOException {
        InputStream resource = plugin.getResource("map-icons/" + icon.name().toLowerCase(Locale.ROOT) + ".png");
        if (resource == null) throw new IOException("Falta un icono de MinecraftIA.");
        return resource;
    }

    private final class DynmapBackend implements Backend {
        private volatile DynmapCommonAPI api;
        private final DynmapCommonAPIListener listener = new DynmapCommonAPIListener() {
            @Override public void apiEnabled(DynmapCommonAPI connected) {
                api = connected;
                Bukkit.getScheduler().runTask(plugin, () -> { if (api == connected) restore(DynmapBackend.this); });
            }
            @Override public void apiDisabled(DynmapCommonAPI disconnected) { if (api == disconnected) api = null; }
        };

        DynmapBackend() { DynmapCommonAPIListener.register(listener); }
        public String name() { return "Dynmap"; }
        private MarkerAPI api() {
            DynmapCommonAPI connected = api;
            return connected != null && connected.markerAPIInitialized() ? connected.getMarkerAPI() : null;
        }
        public boolean available(World world) { return api() != null; }
        public void put(Pin pin, World world) throws IOException {
            MarkerAPI markers = api();
            if (markers == null) throw new IOException("Dynmap ya no está disponible.");
            MarkerSet group = markers.getMarkerSet(GROUP);
            if (group == null) group = markers.createMarkerSet(GROUP, GROUP_LABEL, null, false);
            if (group == null) throw new IOException("No se pudo crear el grupo de Dynmap.");
            if (group.findMarker(pin.id()) != null) return;
            String iconId = "minecraftia_" + pin.icon().name().toLowerCase(Locale.ROOT);
            MarkerIcon icon = markers.getMarkerIcon(iconId);
            if (icon == null) try (InputStream resource = asset(pin.icon())) {
                icon = markers.createMarkerIcon(iconId, iconId, resource);
            }
            if (icon == null || group.createMarker(pin.id(), pin.label(), false, world.getName(),
                    pin.x(), pin.y(), pin.z(), icon, false) == null)
                throw new IOException("Dynmap no aceptó el marcador.");
        }
        public void remove(Pin pin, World world) {
            MarkerAPI markers = api();
            MarkerSet group = markers == null ? null : markers.getMarkerSet(GROUP);
            Marker marker = group == null ? null : group.findMarker(pin.id());
            if (marker != null) marker.deleteMarker();
        }
        public void close() {
            DynmapCommonAPIListener.unregister(listener);
            MarkerAPI markers = api();
            MarkerSet group = markers == null ? null : markers.getMarkerSet(GROUP);
            if (group != null) group.deleteMarkerSet();
        }
    }

    private final class BlueMapBackend implements Backend {
        private final Consumer<BlueMapAPI> listener = connected -> {
            if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> {
                if (BlueMapAPI.getInstance().orElse(null) == connected) restore(this);
            });
        };

        BlueMapBackend() { BlueMapAPI.onEnable(listener); }
        public String name() { return "BlueMap"; }
        private Collection<BlueMapMap> mapsFor(BlueMapAPI api, World world) {
            if (api == null) return List.of();
            return api.getWorld(world).<Collection<BlueMapMap>>map(blueWorld -> blueWorld.getMaps()).orElse(List.of());
        }
        public boolean available(World world) { return !mapsFor(BlueMapAPI.getInstance().orElse(null), world).isEmpty(); }
        public void put(Pin pin, World world) throws IOException {
            BlueMapAPI api = BlueMapAPI.getInstance().orElse(null);
            Collection<BlueMapMap> maps = mapsFor(api, world);
            if (maps.isEmpty()) throw new IOException("BlueMap ya no tiene disponible ese mapa.");
            String url = "assets/minecraftia/" + pin.icon().name().toLowerCase(Locale.ROOT) + ".png";
            Path icon = Objects.requireNonNull(api).getWebApp().getWebRoot().resolve(url);
            if (Files.notExists(icon)) {
                Files.createDirectories(icon.getParent());
                try (InputStream resource = asset(pin.icon())) { Files.copy(resource, icon); }
                catch (FileAlreadyExistsException ignored) { }
            }
            for (BlueMapMap map : maps) {
                var group = map.getMarkerSets().computeIfAbsent(GROUP,
                        ignored -> new de.bluecolored.bluemap.api.markers.MarkerSet(GROUP_LABEL));
                group.getMarkers().put(pin.id(), new POIMarker(pin.label(), new Vector3d(pin.x(), pin.y(), pin.z()),
                        url, new Vector2i(8, 15)));
            }
        }
        public void remove(Pin pin, World world) {
            for (BlueMapMap map : mapsFor(BlueMapAPI.getInstance().orElse(null), world)) {
                var group = map.getMarkerSets().get(GROUP);
                if (group != null) group.getMarkers().remove(pin.id());
            }
        }
        public void close() {
            BlueMapAPI.unregisterListener(listener);
            BlueMapAPI.getInstance().ifPresent(api -> api.getMaps().forEach(map -> map.getMarkerSets().remove(GROUP)));
        }
    }
}
