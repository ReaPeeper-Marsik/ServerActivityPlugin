package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
    private static final int COLOR_OFFLINE = 0xE74C3C;
    private static final Pattern MESSAGE_ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"");

    private HttpClient httpClient;
    private BukkitTask periodicTask;
    private BukkitTask eventDebounceTask;
    private BukkitTask startupTask;
    private String lastSnapshot = null;
    private String lastMessageId = null;
    private boolean shuttingDown = false;

    @Override
    public void onEnable() {
        this.shuttingDown = false;
        saveDefaultConfig();
        getConfig().addDefault("webhook-url", "");
        getConfig().addDefault("last-message-id", "");
        getConfig().addDefault("last-state", "");
        getConfig().addDefault("interval-seconds", 60);
        getConfig().options().copyDefaults(true);
        saveConfig();

        this.lastMessageId = getConfig().getString("last-message-id", "").trim();
        if (this.lastMessageId.isEmpty()) {
            this.lastMessageId = null;
        }

        String savedState = getConfig().getString("last-state", "").trim();
        this.lastSnapshot = savedState.isEmpty() ? null : savedState;

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();

        Bukkit.getPluginManager().registerEvents(this, this);

        if (getCommand("activity") != null) {
            getCommand("activity").setExecutor(this);
            getCommand("activity").setTabCompleter(this);
        }

        this.startupTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 40L);
        schedulePeriodicTask();
    }

    @Override
    public void onDisable() {
        this.shuttingDown = true;
        cancelTasks();
        sendOfflineCardSync();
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
        if (!this.shuttingDown) {
            scheduleInstantUpdate();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (!this.shuttingDown) {
            scheduleInstantUpdate();
        }
    }

    private void scheduleInstantUpdate() {
        if (this.eventDebounceTask != null) {
            this.eventDebounceTask.cancel();
        }
        if (!isEnabled() || this.shuttingDown) {
            return;
        }
        this.eventDebounceTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 15L);
    }

    private boolean isShownInTab(Player player) {
        if (player == null) {
            return false;
        }
        if (player.hasPermission("serveractivity.hide") || player.hasMetadata("vanished")) {
            return false;
        }
        try {
            return player.isListed();
        } catch (NoSuchMethodError | AbstractMethodError ignored) {
            return true;
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("serveractivity.admin") && !sender.isOp()) {
            sender.sendMessage("§cYou do not have permission to use this command.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("update")) {
            this.lastSnapshot = null;
            persistState("");
            tickStatus();
            sender.sendMessage("§aServer status card updated.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            getConfig().set("webhook-url", "");
            getConfig().set("last-message-id", "");
            getConfig().set("last-state", "");
            saveConfig();
            this.lastSnapshot = null;
            this.lastMessageId = null;
            sender.sendMessage("§eWebhook URL and message ID cleared. Updates paused until /" + label + " load <webhook>.");
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            String newUrl = args[1].trim();
            if (!isValidWebhookUrl(newUrl)) {
                sender.sendMessage("§cInvalid URL. Expected a https://discord.com/api/webhooks/ URL.");
                return true;
            }
            getConfig().set("webhook-url", newUrl);
            getConfig().set("last-message-id", "");
            getConfig().set("last-state", "");
            saveConfig();
            this.lastSnapshot = null;
            this.lastMessageId = null;
            schedulePeriodicTask();
            tickStatus();
            sender.sendMessage("§aWebhook saved and status card updated.");
            return true;
        }

        sender.sendMessage("§eUsage: /" + label + " <update|reload|load <webhook>>");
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

    private void sendOfflineCardSync() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url) || this.httpClient == null) {
            return;
        }

        String snapshot = "OFFLINE";
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        int maxPlayers = Bukkit.getMaxPlayers();
        long epochSec = Instant.now().getEpochSecond();
        String description = "***Server is offline*** (`0/" + maxPlayers + "`)\n"
                + "*Updated:* <t:" + epochSec + ":R>\n\n"
                + "> *Try joining — status data may be inaccurate.*";
        String json = buildEmbedJson("**Server Activity**", description, COLOR_OFFLINE, Instant.now().toString());
        upsertWebhookMessageSync(url, json);
    }

    private void tickStatus() {
        if (this.shuttingDown || !isEnabled() || this.httpClient == null) {
            return;
        }

        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url)) {
            return;
        }

        List<String> onlineNames = Bukkit.getOnlinePlayers().stream()
                .filter(this::isShownInTab)
                .map(Player::getName)
                .filter(name -> name != null && !name.isBlank())
                .sorted()
                .collect(Collectors.toList());

        int online = onlineNames.size();
        int maxPlayers = Bukkit.getMaxPlayers();

        String snapshot = (online == 0)
                ? "ONLINE_EMPTY:" + maxPlayers
                : "ONLINE_PLAYERS:" + maxPlayers + ":" + String.join(",", onlineNames);

        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;
        persistState(snapshot);

        long epochSec = Instant.now().getEpochSecond();
        String title = "**Server Activity**";
        String description;

        if (online == 0) {
            description = "***Server is online*** (`0/" + maxPlayers + "`)\n"
                    + "*Updated:* <t:" + epochSec + ":R>";
        } else {
            String playersList = onlineNames.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining("\n"));

            description = "***Online Players:*** `" + online + "/" + maxPlayers + "`\n"
                    + "__*Who is:*__\n"
                    + playersList + "\n"
                    + "*Updated:* <t:" + epochSec + ":R>";
        }

        String json = buildEmbedJson(title, description, COLOR_ONLINE, Instant.now().toString());
        upsertWebhookMessageAsync(url, json);
    }

    private boolean isValidWebhookUrl(String url) {
        if (url == null || url.isEmpty() || url.contains("ВСТАВЬ_ССЫЛКУ")) {
            return false;
        }
        return url.startsWith("https://discord.com/api/webhooks/")
                || url.startsWith("https://discordapp.com/api/webhooks/");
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
        if (this.shuttingDown || !isEnabled()) {
            return;
        }

        if (this.lastMessageId != null && !this.lastMessageId.isEmpty()) {
            HttpRequest patchRequest = HttpRequest.newBuilder()
                    .uri(URI.create(webhookUrl + "/messages/" + this.lastMessageId))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(4))
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                    .build();

            httpClient.sendAsync(patchRequest, HttpResponse.BodyHandlers.ofString())
                    .thenAccept(resp -> {
                        if (this.shuttingDown) {
                            return;
                        }
                        if (resp.statusCode() == 404) {
                            this.lastMessageId = null;
                            persistMessageId("");
                            createWebhookMessageAsync(webhookUrl, json);
                        }
                    })
                    .exceptionally(ex -> null);
            return;
        }
        createWebhookMessageAsync(webhookUrl, json);
    }

    private void createWebhookMessageAsync(String webhookUrl, String json) {
        if (this.shuttingDown || !isEnabled()) {
            return;
        }

        String waitUrl = webhookUrl.contains("?") ? webhookUrl + "&wait=true" : webhookUrl + "?wait=true";
        HttpRequest postRequest = HttpRequest.newBuilder()
                .uri(URI.create(waitUrl))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(4))
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        httpClient.sendAsync(postRequest, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> {
                    if (this.shuttingDown) {
                        return;
                    }
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        String id = extractMessageId(resp.body());
                        if (id != null && !id.isEmpty()) {
                            this.lastMessageId = id;
                            persistMessageId(id);
                        }
                    }
                })
                .exceptionally(ex -> null);
    }

    private void upsertWebhookMessageSync(String webhookUrl, String json) {
        try {
            if (this.lastMessageId != null && !this.lastMessageId.isEmpty()) {
                HttpRequest patchRequest = HttpRequest.newBuilder()
                        .uri(URI.create(webhookUrl + "/messages/" + this.lastMessageId))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofMillis(2000))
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
                    .timeout(Duration.ofMillis(2000))
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            httpClient.send(postRequest, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
        }
    }

    private void persistMessageId(String id) {
        if (this.shuttingDown || !isEnabled()) {
            return;
        }
        getConfig().set("last-message-id", id);
        saveConfig();
    }

    private void persistState(String state) {
        if (this.shuttingDown || !isEnabled()) {
            return;
        }
        getConfig().set("last-state", state);
        saveConfig();
    }

    private String extractMessageId(String responseBody) {
        if (responseBody == null) {
            return null;
        }
        Matcher matcher = MESSAGE_ID_PATTERN.matcher(responseBody);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }
}
