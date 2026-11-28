package es.david.minecraftia;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class GameActions implements Listener {
    private static final long REFERENCE_DURATION = Duration.ofMinutes(5).toNanos();
    private final MinecraftIaPlugin plugin;
    private final MapMarkers markers;
    private final Map<UUID, DeathReference> references = new HashMap<>();
    private final Set<UUID> teleporting = new HashSet<>();
    private Set<UUID> allowed = Set.of();
    private boolean enabled;

    private record DeathReference(Location location, long created) {}

    GameActions(MinecraftIaPlugin plugin) {
        this.plugin = plugin;
        markers = new MapMarkers(plugin);
    }

    void start() { markers.start(); }

    void configure(boolean enabled, List<String> configuredPlayers) {
        this.enabled = enabled;
        Set<UUID> ids = new HashSet<>();
        for (String player : configuredPlayers) {
            try { ids.add(UUID.fromString(player.strip())); }
            catch (IllegalArgumentException ignored) { plugin.getLogger().warning("UUID inválido en actions.allowed-players."); }
        }
        allowed = Set.copyOf(ids);
        if (!enabled) references.clear();
    }

    String status() {
        return "Acciones: " + (enabled ? "activadas" : "desactivadas")
                + " (" + allowed.size() + " UUID autorizados). " + markers.status();
    }

    void expire() {
        long now = System.nanoTime();
        references.values().removeIf(reference -> now - reference.created() >= REFERENCE_DURATION);
    }

    void close() { markers.close(); }

    @EventHandler
    public void playerLeft(PlayerQuitEvent event) {
        references.remove(event.getPlayer().getUniqueId());
    }

    boolean handle(Player player, String text) {
        GameActionRequest request;
        try { request = GameActionRequest.parse(text); }
        catch (IllegalArgumentException error) {
            plugin.say(player, error.getMessage());
            return true;
        }
        if (request == null) return false;
        if (!canRun(player, request)) {
            plugin.say(player, "Esta acción requiere permiso de MinecraftIA.");
            return true;
        }

        Location origin = request.kind() == GameActionRequest.Kind.MARKER ? player.getLocation() : null;
        plugin.say(player, switch (request.kind()) {
            case MARKER -> "Te he leído. Voy a marcar este punto en los dos mapas.";
            case DEATH -> "Te he leído. Voy a consultar tu última muerte.";
            case RETURN, RETURN_THERE -> "Te he leído. Voy a comprobar el punto de regreso.";
        });
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!sameSession(player)) return;
            if (!canRun(player, request)) {
                plugin.say(player, "El permiso de esta acción ya no está disponible.");
                return;
            }
            try {
                switch (request.kind()) {
                    case MARKER -> place(player, origin, request);
                    case DEATH -> readDeath(player);
                    case RETURN, RETURN_THERE -> returnToDeath(player, request.kind());
                }
            } catch (IllegalStateException error) {
                plugin.say(player, error.getMessage());
            } catch (IOException | RuntimeException error) {
                plugin.getLogger().warning("Falló la acción " + request.kind() + ": " + error.getClass().getSimpleName());
                plugin.say(player, "No se pudo completar la acción. Revisa el registro del servidor.");
            }
        });
        return true;
    }

    private boolean canRun(Player player, GameActionRequest request) {
        return enabled && (allowed.contains(player.getUniqueId()) || player.hasPermission(request.kind().permission));
    }

    boolean canMarkOnWeb(UUID account) {
        Player player = Bukkit.getPlayer(account);
        return enabled && (allowed.contains(account)
                || (player != null && player.hasPermission(GameActionRequest.Kind.MARKER.permission)));
    }

    void markOnWeb(UUID account, WebMapEditor.Marker marker) throws IOException {
        if (!canMarkOnWeb(account)) throw new SecurityException();
        World world = Bukkit.getWorld(NamespacedKey.minecraft(marker.world()));
        if (world == null) throw new IllegalStateException("El mundo aún no está disponible.");
        if (marker.y() < world.getMinHeight() || marker.y() >= world.getMaxHeight()) throw new IllegalArgumentException();
        Location target = new Location(world, marker.x(), marker.y(), marker.z());
        var request = new GameActionRequest(GameActionRequest.Kind.MARKER, marker.label(),
                GameActionRequest.Counterpart.NONE, true, marker.icon());
        markers.mark(target, request);
    }

    private static boolean sameSession(Player player) {
        return player.isOnline() && Bukkit.getPlayer(player.getUniqueId()) == player;
    }

    private void place(Player player, Location origin, GameActionRequest request) throws IOException {
        var points = markers.mark(origin, request);
        references.remove(player.getUniqueId());
        String counterpart = request.counterpart() == GameActionRequest.Counterpart.OVERWORLD ? "Overworld" : "Nether";
        String location = request.includeOrigin() ? "" : counterpart + " · ";
        plugin.say(player, "«" + request.label() + "» está en Dynmap y BlueMap. " + location + points.getFirst().coordinates()
                + (points.size() == 2 ? ". " + counterpart + ": " + points.getLast().coordinates() : "") + ".");
    }

    private void readDeath(Player player) {
        Location death = deathOf(player);
        references.put(player.getUniqueId(), new DeathReference(death.clone(), System.nanoTime()));
        plugin.say(player, "Tu última muerte fue en " + death.getWorld().getName() + ", X " + death.getBlockX()
                + ", Y " + death.getBlockY() + ", Z " + death.getBlockZ() + ".");
    }

    private static Location deathOf(Player player) {
        Location death = player.getLastDeathLocation();
        if (death == null) throw new IllegalStateException("No hay una última muerte registrada para tu jugador.");
        if (!death.isWorldLoaded()) throw new IllegalStateException("El mundo de tu última muerte no está disponible.");
        return death;
    }

    private void returnToDeath(Player player, GameActionRequest.Kind kind) {
        UUID id = player.getUniqueId();
        Location death = deathOf(player);
        if (kind == GameActionRequest.Kind.RETURN_THERE) {
            DeathReference reference = references.get(id);
            if (reference == null || System.nanoTime() - reference.created() >= REFERENCE_DURATION
                    || !sameBlock(reference.location(), death)) {
                throw new IllegalStateException("Pregunta dónde has muerto o pide volver a tu última muerte.");
            }
        }
        if (!teleporting.add(id)) {
            plugin.say(player, "Ya hay un teletransporte en curso para tu jugador.");
            return;
        }
        var target = new Location(death.getWorld(), death.getBlockX() + 0.5, death.getBlockY(), death.getBlockZ() + 0.5,
                player.getYaw(), player.getPitch());
        try {
            player.teleportAsync(target, PlayerTeleportEvent.TeleportCause.PLUGIN).whenComplete((success, error) -> {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    teleporting.remove(id);
                    if (!sameSession(player)) return;
                    if (error == null && Boolean.TRUE.equals(success)) {
                        references.remove(id);
                        plugin.say(player, "Ya estás en el punto de tu última muerte, en " + death.getWorld().getName() + ".");
                    } else plugin.say(player, "El servidor no pudo completar el teletransporte.");
                });
            });
        } catch (RuntimeException error) {
            teleporting.remove(id);
            throw error;
        }
    }

    private static boolean sameBlock(Location a, Location b) {
        return a.isWorldLoaded() && a.getWorld().equals(b.getWorld())
                && a.getBlockX() == b.getBlockX() && a.getBlockY() == b.getBlockY() && a.getBlockZ() == b.getBlockZ();
    }
}
