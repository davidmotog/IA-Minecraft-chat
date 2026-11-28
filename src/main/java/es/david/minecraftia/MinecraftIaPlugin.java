package es.david.minecraftia;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import java.util.concurrent.*;
import java.nio.file.*;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;

public final class MinecraftIaPlugin extends JavaPlugin implements Listener, TabExecutor {
    private final RequestGate gate = new RequestGate();
    private final ConversationMemory memory = new ConversationMemory();
    private AiClient ai;
    private DailyBudget budget;
    private RecipeBook recipes;
    private UpdateNotifications updates;
    private GameActions actions;
    private WebMapEditor webMap;
    private ExecutorService workers;
    private volatile boolean stopping;
    private volatile String chatPrefix = "@ia";
    private volatile boolean chatEnabled;
    private AiClient.Settings settings;
    private int cooldown, concurrency, perMinute, maxQuestion, maxAnswer;
    private boolean imagesEnabled;
    private boolean memoryEnabled;

    @Override public void onEnable() {
        saveDefaultConfig();
        budget = new DailyBudget(getDataFolder().toPath().resolve("cuota"), Clock.systemUTC());
        ai = new AiClient(budget);
        workers = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16),
                Thread.ofPlatform().name("MinecraftIA-", 0).daemon(true).factory(), new ThreadPoolExecutor.AbortPolicy());
        recipes = new RecipeBook(this);
        updates = new UpdateNotifications(this, getPluginMeta().getVersion());
        actions = new GameActions(this);
        loadSettings();
        actions.start();
        startWebMap();
        PluginCommand command = Objects.requireNonNull(getCommand("ia"));
        command.setExecutor(this); command.setTabCompleter(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(recipes, this);
        getServer().getPluginManager().registerEvents(updates, this);
        getServer().getPluginManager().registerEvents(actions, this);
        getServer().getScheduler().runTaskTimer(this, () -> {
            memory.expire(System.nanoTime());
            actions.expire();
        }, 1200, 1200);
        getLogger().info("MinecraftIA activo. Recetas disponibles; IA " + (settings.key().isBlank() ? "pendiente de clave API." : "configurada (sin comprobar conexión)."));
    }
    private void loadSettings() {
        String key = loadKey();
        settings = new AiClient.Settings(key, getConfig().getString("openai.model", "gpt-5.4-mini"),
                bounded("openai.timeout-seconds", 40, 5, 120), bounded("openai.max-output-tokens", 1200, 256, 4096));
        cooldown = bounded("limits.cooldown-seconds", 8, 1, 3600);
        concurrency = bounded("limits.concurrent-requests", 4, 1, 4);
        perMinute = bounded("limits.requests-per-minute", 20, 1, 1000);
        maxQuestion = bounded("limits.max-question-characters", 1000, 50, 4000);
        maxAnswer = bounded("limits.max-answer-characters", 1800, 200, 4000);
        imagesEnabled = getConfig().getBoolean("images.enabled", true);
        memoryEnabled = getConfig().getBoolean("memory.enabled", true);
        if (!memoryEnabled) memory.clear();
        chatPrefix = getConfig().getString("chat.prefix", "@ia").strip();
        if (chatPrefix.isEmpty()) chatPrefix = "@ia";
        chatEnabled = getConfig().getBoolean("chat.enabled", true);
        recipes.loadAliases(getConfig().getConfigurationSection("aliases"));
        updates.configure(getConfig().getBoolean("updates.enabled", true), bounded("updates.interval-hours", 12, 1, 168));
        actions.configure(getConfig().getBoolean("actions.enabled", true), getConfig().getStringList("actions.allowed-players"));
    }
    private String loadKey() {
        String configured = getConfig().getString("openai.env-file", ".env");
        try {
            Path path = Path.of(configured);
            if (!path.isAbsolute()) path = getDataFolder().toPath().resolve(configured);
            if (!Files.notExists(path)) return KeyFile.read(path);
            Path local = getDataFolder().toPath().resolve(".env");
            if (!Files.notExists(local)) return KeyFile.read(local);
        } catch (IOException | InvalidPathException e) {
            getLogger().warning("No se ha podido leer el archivo .env de MinecraftIA.");
            return "";
        }
        String env = System.getenv("OPENAI_API_KEY");
        return env != null && !env.isBlank() ? env.strip() : getConfig().getString("openai.api-key", "").strip();
    }
    private String quotaStatus() {
        try { return budget.today() + " / 2.000.000 tokens usados o reservados hoy (UTC)."; }
        catch (IOException e) { return "No se puede leer la cuota."; }
    }
    private int bounded(String path, int fallback, int min, int max) {
        return Math.clamp(getConfig().getInt(path, fallback), min, max);
    }

    private void startWebMap() {
        if (webMap != null) {
            webMap.close();
            webMap = null;
        }
        if (!getConfig().getBoolean("web-markers.enabled")) return;
        if (!Bukkit.getOnlineMode()) {
            getLogger().warning("El editor web requiere cuentas autenticadas por el servidor.");
            return;
        }
        try {
            URI publicUrl = URI.create(getConfig().getString("web-markers.public-url", ""));
            int port = bounded("web-markers.port", 8756, 1024, 65535);
            webMap = new WebMapEditor(publicUrl, port, this::saveWebMarker);
            getLogger().info("Editor web de marcadores disponible en 127.0.0.1:" + webMap.port());
        } catch (IOException | IllegalArgumentException error) {
            getLogger().warning("El editor web no pudo iniciarse. Revisa la URL pública y el puerto local.");
        }
    }

    private void saveWebMarker(UUID player, WebMapEditor.Marker marker) throws IOException {
        if (stopping) throw new IllegalStateException();
        Future<Void> task = Bukkit.getScheduler().callSyncMethod(this, () -> {
            actions.markOnWeb(player, marker);
            return null;
        });
        try {
            task.get(8, TimeUnit.SECONDS);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof IOException io) throw io;
            throw new IOException(cause);
        } catch (InterruptedException error) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new IOException(error);
        } catch (TimeoutException error) {
            task.cancel(false);
            throw new IOException(error);
        }
    }

    @Override public void onDisable() {
        stopping = true;
        if (webMap != null) webMap.close();
        memory.clear();
        if (recipes != null) recipes.closeViewers();
        if (workers != null) workers.shutdownNow();
        if (ai != null) ai.close();
        if (updates != null) updates.close();
        if (actions != null) actions.close();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        handle(sender, args);
        return true;
    }
    private void handle(CommandSender sender, String[] args) {
        String sub = args.length == 0 ? "ayuda" : RecipeBook.normalize(args[0]);
        if (sub.equals("estado") || sub.equals("recargar") || sub.equals("actualizacion")) {
            if (!sender.hasPermission("minecraftia.admin")) { say(sender, "No tienes permiso de administración."); return; }
            if (sub.equals("recargar")) { reloadConfig(); loadSettings(); startWebMap(); say(sender, "Configuración recargada."); }
            else if (sub.equals("actualizacion")) updates.check(sender);
            else say(sender, "MinecraftIA " + getPluginMeta().getVersion() + ". Modelo: " + settings.model()
                    + ". Clave: " + (settings.key().isBlank() ? "sin configurar" : "configurada, no verificada")
                    + ". Consultas activas: " + gate.active() + ". " + quotaStatus() + " Imágenes: " + (imagesEnabled ? "sí" : "no")
                    + ". Memoria: " + (memoryEnabled ? "activada (4 intercambios, 30 min)" : "desactivada") + ". "
                    + actions.status() + " Editor web: " + (webMap != null ? "activo" : "desactivado") + ".");
            return;
        }
        if (!sender.hasPermission("minecraftia.use")) { say(sender, "No tienes permiso para usar MinecraftIA."); return; }
        if (sub.equals("ayuda")) { help(sender); return; }
        if (!(sender instanceof Player player)) { say(sender, "Usa este comando desde Minecraft con un jugador."); return; }
        if (sub.equals("mapa") && args.length == 1) {
            if (webMap == null) { say(player, "El editor web no está disponible."); return; }
            if (!actions.canMarkOnWeb(player.getUniqueId())) { say(player, "Tu cuenta no tiene permiso para crear marcadores."); return; }
            try {
                String code = webMap.issue(player.getUniqueId());
                say(player, "Abre Dynmap o BlueMap y pulsa «Añadir marcador». El código dura 5 minutos.");
                player.sendMessage(Component.text("[Copiar código] ", NamedTextColor.GREEN)
                        .append(Component.text(code, NamedTextColor.WHITE))
                        .clickEvent(ClickEvent.copyToClipboard(code)));
            } catch (IllegalStateException error) { say(player, error.getMessage()); }
        } else if (sub.equals("olvidar")) {
            memory.forget(player.getUniqueId());
            say(player, "He borrado tu conversación.");
        } else if (sub.equals("receta")) {
            if (args.length < 2) { say(player, "Ejemplo: /ia receta pistón"); return; }
            String name = join(args, 1);
            if (name.length() > maxQuestion) { say(player, "El nombre del objeto es demasiado largo."); return; }
            Material material = recipes.resolve(name);
            if (material != null) recipes.show(player, material);
            else ask(player, "Identifica este objeto para consultar su receta: " + name, null, true);
        } else if (sub.equals("foto")) {
            if (!imagesEnabled || !player.hasPermission("minecraftia.image")) { say(player, "Las consultas con imágenes no están habilitadas para ti."); return; }
            if (args.length < 2) { say(player, "Uso: /ia foto https://ejemplo.com/imagen.png ¿Cómo se fabrica esto?"); return; }
            try {
                String url = AiClient.validateImageUrl(args[1]);
                String question = args.length > 2 ? join(args, 2) : "¿Qué objeto de Minecraft aparece y cómo se fabrica?";
                ask(player, question, url, false);
            } catch (IllegalArgumentException e) { say(player, e.getMessage()); }
        } else {
            String text = join(args, 0);
            if (!actions.handle(player, text)) ask(player, text, null, false);
        }
    }
    private static String join(String[] args, int start) { return String.join(" ", Arrays.copyOfRange(args, start, args.length)); }

    private void ask(Player player, String question, String imageUrl, boolean recipeOnly) {
        if (question.isBlank() || question.length() > maxQuestion) { say(player, "La pregunta debe tener entre 1 y " + maxQuestion + " caracteres."); return; }
        if (settings.key().isBlank()) {
            say(player, "La IA aún no tiene clave API. El administrador debe configurarla. Puedes usar /ia receta piston o un identificador del juego."); return;
        }
        UUID id = player.getUniqueId();
        String rejected = gate.acquire(id, System.nanoTime() / 1_000_000L, cooldown, concurrency, perMinute);
        if (rejected != null) { say(player, rejected); return; }
        AiClient.Settings currentSettings = settings;
        ConversationMemory.Turn turn = memoryEnabled ? memory.begin(id, System.nanoTime()) : null;
        List<ConversationMemory.Exchange> history = turn == null ? List.of() : turn.history();
        String version = Bukkit.getMinecraftVersion();
        int responseLimit = maxAnswer;
        if (imageUrl == null) player.sendActionBar(Component.text("MinecraftIA está escribiendo…", NamedTextColor.GRAY));
        else say(player, "Enviando el enlace a la IA para analizar la imagen…");
        try {
            workers.execute(() -> {
                AiClient.Answer answer = null;
                String failure = null;
                try { answer = ai.ask(currentSettings, question, imageUrl, version, history); }
                catch (AiClient.AiException e) { failure = e.getMessage(); }
                catch (RuntimeException e) {
                    failure = "No se ha podido completar la consulta. Revisa la configuración.";
                    getLogger().warning("Consulta fallida: " + e.getClass().getSimpleName());
                }
                AiClient.Answer result = answer;
                String error = failure;
                if (stopping) return;
                try {
                    Bukkit.getScheduler().runTask(this, () -> {
                        gate.finish(id);
                        // Avoid delivering a previous session's response after a player reconnects.
                        if (stopping || !player.isOnline() || Bukkit.getPlayer(id) != player) return;
                        if (error != null) { say(player, error); return; }
                        if (result == null) { say(player, "La IA no devolvió una respuesta."); return; }
                        String visibleAnswer = cleanAnswer(result.text(), responseLimit);
                        if (turn != null && memoryEnabled) {
                            memory.remember(turn, question, visibleAnswer, result.itemId(), System.nanoTime());
                        }
                        say(player, visibleAnswer);
                        if (!result.itemId().isEmpty()) {
                            Material material = recipes.resolve(result.itemId());
                            if (material != null) {
                                if (recipeOnly) recipes.show(player, material);
                                else player.sendMessage(Component.text("[Ver receta de " + material.getKey().getKey() + "]", NamedTextColor.GREEN)
                                        .clickEvent(ClickEvent.runCommand("/ia receta " + material.getKey()))
                                        .hoverEvent(Component.text("Consultar los ingredientes reales del servidor")));
                            } else say(player, "El objeto identificado no existe en este servidor.");
                        } else if (recipeOnly) say(player, "Prueba con el identificador del objeto, por ejemplo: /ia receta minecraft:piston");
                    });
                } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { /* Server is stopping. */ }
            });
        } catch (RejectedExecutionException e) { gate.finish(id); say(player, "La IA está ocupada. Vuelve a intentarlo en unos segundos."); }
    }
    static String cleanAnswer(String text, int limit) {
        String clean = text.replaceAll("[\\p{Cc}&&[^\\n\\t]]", "").replace('\u00a7', ' ').strip();
        return clean.length() <= limit ? clean : clean.substring(0, limit) + "…";
    }
    void say(CommandSender recipient, String text) {
        recipient.sendMessage(Component.text("[IA] ", NamedTextColor.AQUA).append(Component.text(text, NamedTextColor.WHITE)));
    }
    private void help(CommandSender sender) {
        say(sender, "/ia <mensaje> — charla con MinecraftIA o pregunta sobre cualquier tema.");
        say(sender, "/ia receta <objeto> — muestra su receta; ejemplo: pistón.");
        say(sender, "/ia foto <enlace HTTPS> [pregunta] — reconoce una imagen.");
        if (chatEnabled) say(sender, "También puedes escribir " + chatPrefix + " seguido de tu mensaje en el chat.");
        say(sender, "Las respuestas son privadas. Los mensajes dirigidos a MinecraftIA se envían a OpenAI.");
        say(sender, "Acciones con permiso: /ia marca aquí como Mirador · /ia ¿dónde he muerto? · /ia llévame allí.");
        if (webMap != null) say(sender, "/ia mapa — genera un código para añadir marcadores desde el mapa web.");
        if (memoryEnabled) say(sender, "La consulta incluye hasta 4 intercambios recientes tuyos. Usa /ia olvidar para borrarlos.");
        if (sender.hasPermission("minecraftia.admin")) say(sender, "/ia estado · /ia recargar · /ia actualizacion");
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!chatEnabled || stopping) return;
        String text = PlainTextComponentSerializer.plainText().serialize(event.message()).strip();
        String prefix = chatPrefix;
        if (!text.equalsIgnoreCase(prefix) && !text.regionMatches(true, 0, prefix + " ", 0, prefix.length() + 1)) return;
        event.setCancelled(true);
        Player player = event.getPlayer();
        String query = text.substring(prefix.length()).strip();
        try {
            Bukkit.getScheduler().runTask(this, () -> {
                if (player.isOnline() && !stopping) handle(player, query.isEmpty() ? new String[0] : query.split("\\s+"));
            });
        } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { }
    }
    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("minecraftia.use")) return List.of();
        if (args.length == 1) return (sender.hasPermission("minecraftia.admin")
                ? List.of("ayuda", "receta", "foto", "olvidar", "mapa", "estado", "recargar", "actualizacion")
                : List.of("ayuda", "receta", "foto", "olvidar", "mapa"))
                .stream().filter(s -> s.startsWith(RecipeBook.normalize(args[0]))).toList();
        if (args.length >= 2 && args[0].equalsIgnoreCase("receta")) {
            String whole = join(args, 1);
            int used = whole.length() - args[args.length - 1].length();
            return recipes.suggestions(whole).stream().map(s -> s.substring(Math.min(used, s.length()))).toList();
        }
        return List.of();
    }
}
