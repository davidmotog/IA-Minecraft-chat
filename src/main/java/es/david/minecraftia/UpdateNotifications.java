package es.david.minecraftia;

import java.time.Duration;
import java.util.Optional;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.scheduler.BukkitTask;

final class UpdateNotifications implements Listener, AutoCloseable {
    private static final long MANUAL_COOLDOWN = Duration.ofMinutes(1).toNanos();
    private final MinecraftIaPlugin plugin;
    private final GitHubUpdates github = new GitHubUpdates();
    private final String installed;
    private BukkitTask schedule;
    private GitHubUpdates.Release available;
    private boolean pending;
    private boolean checked;
    private boolean lastCheckFailed;
    private long lastStarted;
    private long generation;

    UpdateNotifications(MinecraftIaPlugin plugin, String installed) {
        this.plugin = plugin;
        this.installed = installed;
    }

    void configure(boolean enabled, int intervalHours) {
        if (schedule != null) schedule.cancel();
        generation++;
        pending = false;
        checked = false;
        lastCheckFailed = false;
        available = null;
        schedule = enabled ? Bukkit.getScheduler().runTaskTimer(plugin, () -> check(null),
                40L, intervalHours * 72_000L) : null;
    }

    void check(CommandSender requester) {
        if (schedule == null) {
            if (requester != null) plugin.say(requester, "La búsqueda de actualizaciones está desactivada en config.yml.");
            return;
        }
        if (pending) {
            if (requester != null) plugin.say(requester, "Ya se está buscando una actualización.");
            return;
        }
        long now = System.nanoTime();
        if (requester != null && checked && now - lastStarted < MANUAL_COOLDOWN) {
            reportCheck(requester);
            return;
        }
        if (requester != null) plugin.say(requester, "Buscando actualizaciones de MinecraftIA en GitHub…");
        pending = true;
        lastStarted = now;
        long checkGeneration = generation;
        github.check(installed).whenComplete((result, failure) -> {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> finish(requester, checkGeneration, result, failure));
            } catch (IllegalPluginAccessException ignored) { /* Paper is stopping. */ }
        });
    }

    private void finish(CommandSender requester, long checkGeneration,
                        Optional<GitHubUpdates.Release> result, Throwable failure) {
        if (checkGeneration != generation) return;
        pending = false;
        checked = true;
        lastCheckFailed = failure != null;
        if (failure != null) {
            if (canNotify(requester)) reportCheck(requester);
            return;
        }
        GitHubUpdates.Release previous = available;
        available = result.orElse(null);
        if (available != null && !available.equals(previous)) {
            plugin.getLogger().info("Actualización disponible de MinecraftIA: " + available.tag() + " · " + available.url());
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player != requester && canNotify(player)) report(player);
            }
        }
        if (canNotify(requester)) report(requester);
    }

    private boolean canNotify(CommandSender sender) {
        return sender != null && sender.hasPermission("minecraftia.admin")
                && (!(sender instanceof Player player) || player.isOnline());
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (available != null && canNotify(event.getPlayer())) report(event.getPlayer());
    }

    private void reportCheck(CommandSender sender) {
        if (lastCheckFailed) plugin.say(sender, "No se pudo comprobar la última versión en GitHub. Inténtalo más tarde.");
        else report(sender);
    }

    private void report(CommandSender sender) {
        if (available == null) {
            plugin.say(sender, "MinecraftIA " + installed + ": no hay una versión más reciente publicada.");
            return;
        }
        plugin.say(sender, "Actualización de MinecraftIA disponible: " + available.tag() + " (instalada " + installed + ").");
        Component link = Component.text(available.url(), NamedTextColor.GREEN);
        sender.sendMessage(link.clickEvent(ClickEvent.openUrl(available.url())));
    }

    @Override public void close() {
        if (schedule != null) schedule.cancel();
        generation++;
        github.close();
    }
}
