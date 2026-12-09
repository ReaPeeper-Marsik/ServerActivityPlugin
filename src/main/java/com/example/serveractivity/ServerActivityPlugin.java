package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class ServerActivityPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final int COLOR_ONLINE = 0x2ECC71;
    private static final int COLOR_LOW_TPS = 0xF1C40F;
    private static final int COLOR_SLEEPING = 0x5865F2;
    private static final long MIN_REQUEST_INTERVAL_MS = 2000L;
    private static final Pattern MESSAGE_ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"");

    private HttpClient httpClient;
    private BukkitTask periodicTask;
    private BukkitTask eventDebounceTask;
    private BukkitTask retryTask;
    private BukkitTask startupTask;
    private String lastSnapshot = null;
    private String lastMessageId = null;
    private long lastRequestMillis = 0L;

    private int peakOnline = 0;
    private int joinCount = 0;
    private final Set<UUID> sessionPlayers = new HashSet<>();
    private String lastActivity = "`none`";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getConfig().addDefault("server-address", "");
        getConfig().options().copyDefaults(true);
        saveConfig();

        this.lastSnapshot = null;
        this.peakOnline = 0;
        this.joinCount = 0;
        this.sessionPlayers.clear();
        this.lastActivity = "`none`";
        this.lastMessageId = getConfig().getString("last-message-id", "").trim();
        if (this.lastMessageId.isEmpty()) {
            this.lastMessageId = null;
        }

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        Bukkit.getPluginManager().registerEvents(this, this);

        if (getCommand("activity") != null) {
            getCommand("activity").setExecutor(this);
            getCommand("activity").setTabCompleter(this);
        }

        long initialDelay = (this.lastMessageId == null && isValidWebhookUrl(getConfig().getString("webhook-url", "").trim()))
                ? 20L
                : 60L;
        this.startupTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, initialDelay);

        schedulePeriodicTask();
    }

    @Override
    public void onDisable() {
        cancelTasks();
        sendSleepingCardSync();
    }

    private void cancelTasks() {
        if (this.startupTask != null) {
            this.startupTask.cancel();
            this.startupTask = null;
        }
        if (this.periodicTask != null) {
            this.periodicTask.cancel();
            this.periodicTask = null;
        }
        if (this.eventDebounceTask != null) {
            this.eventDebounceTask.cancel();
            this.eventDebounceTask = null;
        }
        if (this.retryTask != null) {
            this.retryTask.cancel();
            this.retryTask = null;
        }
    }

    private void schedulePeriodicTask() {
        if (this.periodicTask != null) {
            this.periodicTask.cancel();
        }
        int intervalSeconds = Math.max(15, getConfig().getInt("interval-seconds", 60));
        long ticks = intervalSeconds * 20L;
        this.periodicTask = Bukkit.getScheduler().runTaskTimer(this, this::tickStatus, 100L, ticks);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player != null) {
            this.joinCount++;
            this.sessionPlayers.add(player.getUniqueId());
            if (!isHiddenPlayer(player)) {
                this.lastActivity = "Joined: `" + player.getName() + "`";
            }
        }
        scheduleInstantUpdate();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (player != null && !isHiddenPlayer(player)) {
            this.lastActivity = "Left: `" + player.getName() + "`";
        }
        scheduleInstantUpdate();
    }

    private boolean isHiddenPlayer(Player player) {
        return player.hasPermission("serveractivity.hide") || player.hasMetadata("vanished");
    }

    private void scheduleInstantUpdate() {
        if (this.eventDebounceTask != null) {
            this.eventDebounceTask.cancel();
        }
        this.eventDebounceTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 10L);
    }

    private void scheduleRetryAfterCooldown() {
        if (this.retryTask != null) {
            this.retryTask.cancel();
        }
        this.retryTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 45L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("serveractivity.admin") && !sender.isOp()) {
            sender.sendMessage("§cУ тебя нет прав для этой команды.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("update")) {
            this.lastSnapshot = null;
            this.lastRequestMillis = 0L;
            tickStatus();
            sender.sendMessage("§aСтатус принудительно обновлён.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            getConfig().set("webhook-url", "");
            getConfig().set("last-message-id", "");
            saveConfig();
            this.lastSnapshot = null;
            this.lastMessageId = null;
            sender.sendMessage("§eВебхук и ID сообщения удалены. Отправка остановлена до /" + label + " load <webhook>.");
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            String newUrl = args[1].trim();
            if (!newUrl.startsWith("https://discord.com/api/webhooks/")
                    && !newUrl.startsWith("https://discordapp.com/api/webhooks/")) {
                sender.sendMessage("§cНеверная ссылка. Нужен вебхук с https://discord.com/api/webhooks/");
                return true;
            }
            getConfig().set("webhook-url", newUrl);
            getConfig().set("last-message-id", "");
            saveConfig();
            this.lastSnapshot = null;
            this.lastMessageId = null;
            this.lastRequestMillis = 0L;
            schedulePeriodicTask();
            tickStatus();
            sender.sendMessage("§aВебхук сохранён, статус отправлен.");
            return true;
        }

        sender.sendMessage("§eИспользование: /" + label + " <update|reload|load <webhook>>");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return List.of("update", "reload", "load").stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase()))
                    .collect(Collectors.toList());
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            return List.of("<webhook>");
        }
        return List.of();
    }

    private String resolveServerAddress() {
        String configured = getConfig().getString("server-address", "").trim();
        if (!configured.isEmpty()) {
            return "`" + configured + "`";
        }

        String ip = Bukkit.getIp().trim();
        int port = Bukkit.getPort();
        if (ip.isEmpty()) {
            ip = "0.0.0.0";
        }
        String combined = (port == 25565) ? ip : ip + ":" + port;
        return "`" + combined + "`";
    }

    private void sendSleepingCardSync() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url)) {
            return;
        }
        String snapshot = "SLEEPING_SHUTDOWN:" + resolveServerAddress();
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        int maxPlayers = Bukkit.getMaxPlayers();
        long epochSec = Instant.now().getEpochSecond();
        String description = "***Server is sleeping*** (`0/" + maxPlayers + "`)\n"
                + "**IP:** " + resolveServerAddress() + "\n"
                + "*Updated:* <t:" + epochSec + ":R>\n"
                + "**Peak online:** `" + this.peakOnline + "` | **Joins:** `" + this.joinCount + "` (`" + this.sessionPlayers.size() + "` unique)\n"
                + "**Last activity:** " + this.lastActivity + "\n\n"
                + "> *Try joining — status data may be inaccurate.*";

        String json = buildEmbedJson("**Server Activity**", description, COLOR_SLEEPING, Instant.now().toString());
        upsertWebhookMessageSync(url, json);
    }

    private void tickStatus() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url)) {
            return;
        }

        List<String> onlineNames = Bukkit.getOnlinePlayers().stream()
                .filter(p -> !isHiddenPlayer(p))
                .map(Player::getName)
                .sorted()
                .collect(Collectors.toList());

        int online = onlineNames.size();
        int maxPlayers = Bukkit.getMaxPlayers();
        if (online > this.peakOnline) {
            this.peakOnline = online;
        }

        double[] tpsArray = Bukkit.getTPS();
        double rawTps = (tpsArray.length > 0) ? tpsArray[0] : 20.0;
        double tps = Math.min(20.0, Math.round(rawTps * 10.0) / 10.0);

        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long maxMb = rt.maxMemory() / (1024L * 1024L);

        String address = resolveServerAddress();
        String bucket = (online == 0) ? "EMPTY" : "PLAYERS";
        String snapshot = bucket + ":" + online + "/" + maxPlayers + ":" + address + ":" + String.join(",", onlineNames)
                + ":peak=" + this.peakOnline + ":joins=" + this.joinCount + ":uniq=" + this.sessionPlayers.size()
                + ":act=" + this.lastActivity + ":tps=" + tps + ":ram=" + usedMb;

        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        if (!canSendNow()) {
            scheduleRetryAfterCooldown();
            return;
        }
        this.lastSnapshot = snapshot;

        int color;
        if (online == 0) {
            color = COLOR_SLEEPING;
        } else if (tps < 18.0) {
            color = COLOR_LOW_TPS;
        } else {
            color = COLOR_ONLINE;
        }

        long epochSec = Instant.now().getEpochSecond();
        String statusBlock;
        if (online == 0) {
            statusBlock = "***Server is online*** (`0/" + maxPlayers + "`)";
        } else {
            String playersList = onlineNames.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining("\n"));
            statusBlock = "***Online Players:*** `" + online + "/" + maxPlayers + "`\n"
                    + "__*Who is:*__\n"
                    + playersList;
        }

        String description = statusBlock + "\n"
                + "**IP:** " + address + "\n"
                + "*Updated:* <t:" + epochSec + ":R>\n"
                + "**TPS:** `" + tps + "` | **RAM:** `" + usedMb + "/" + maxMb + " MB`\n"
                + "**Peak online:** `" + this.peakOnline + "` | **Joins:** `" + this.joinCount + "` (`" + this.sessionPlayers.size() + "` unique)\n"
                + "**Last activity:** " + this.lastActivity;

        String json = buildEmbedJson("**Server Activity**", description, color, Instant.now().toString());
        upsertWebhookMessageAsync(url, json);
    }

    private boolean canSendNow() {
        long now = System.currentTimeMillis();
        if (now - this.lastRequestMillis < MIN_REQUEST_INTERVAL_MS) {
            return false;
        }
        this.lastRequestMillis = now;
        return true;
    }

    private boolean isValidWebhookUrl(String url) {
        return !url.isEmpty()
                && !url.contains("ВСТАВЬ_ССЫЛКУ")
                && (url.startsWith("https://discord.com/api/webhooks/")
                || url.startsWith("https://discordapp.com/api/webhooks/"));
    }

    private String buildEmbedJson(String title, String description, int color, String isoTimestamp) {
        return "{\"embeds\":[{"
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"description\":\"" + escapeJson(description) + "\","
                + "\"color\":" + color + ","
                + "\"timestamp\":\"" + escapeJson(isoTimestamp) + "\""
                + "}]}";
    }

    private void upsertWebhookMessageAsync(String webhookUrl, String json) {
        if (this.lastMessageId != null && !this.lastMessageId.isEmpty()) {
            HttpRequest patchRequest = HttpRequest.newBuilder()
                    .uri(URI.create(webhookUrl + "/messages/" + this.lastMessageId))
                    .header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                    .build();

            httpClient.sendAsync(patchRequest, HttpResponse.BodyHandlers.ofString())
                    .thenAccept(resp -> {
                        if (resp.statusCode() == 404) {
                            this.lastMessageId = null;
                            saveMessageId("");
                            createWebhookMessageAsync(webhookUrl, json);
                        }
                    });
            return;
        }
        createWebhookMessageAsync(webhookUrl, json);
    }

    private void createWebhookMessageAsync(String webhookUrl, String json) {
        String waitUrl = webhookUrl.contains("?") ? webhookUrl + "&wait=true" : webhookUrl + "?wait=true";
        HttpRequest postRequest = HttpRequest.newBuilder()
                .uri(URI.create(waitUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        httpClient.sendAsync(postRequest, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> {
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        String id = extractMessageId(resp.body());
                        if (id != null && !id.isEmpty()) {
                            this.lastMessageId = id;
                            saveMessageId(id);
                        }
                    }
                });
    }

    private void upsertWebhookMessageSync(String webhookUrl, String json) {
        try {
            if (this.lastMessageId != null && !this.lastMessageId.isEmpty()) {
                HttpRequest patchRequest = HttpRequest.newBuilder()
                        .uri(URI.create(webhookUrl + "/messages/" + this.lastMessageId))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofMillis(1500))
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                        .build();

                HttpResponse<String> patchResp = httpClient.send(patchRequest, HttpResponse.BodyHandlers.ofString());
                if (patchResp.statusCode() != 404) {
                    return;
                }
            }

            String waitUrl = webhookUrl.contains("?") ? webhookUrl + "&wait=true" : webhookUrl + "?wait=true";
            HttpRequest postRequest = HttpRequest.newBuilder()
                    .uri(URI.create(waitUrl))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMillis(1500))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            httpClient.send(postRequest, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
        }
    }

    private void saveMessageId(String id) {
        if (!isEnabled()) {
            return;
        }
        Bukkit.getScheduler().runTask(this, () -> {
            getConfig().set("last-message-id", id);
            saveConfig();
        });
    }

    private String extractMessageId(String responseBody) {
        if (responseBody == null) {
            return null;
        }
        Matcher matcher = MESSAGE_ID_PATTERN.matcher(responseBody);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }
}
