package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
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
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class ServerActivityPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final int COLOR_ONLINE = 0x2ECC71;
    private static final int COLOR_SLEEPING = 0x5865F2;
    private static final int COLOR_OFFLINE = 0xE74C3C;
    private static final Pattern MESSAGE_ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"(\\d+)\"");

    private HttpClient httpClient;
    private BukkitTask periodicTask;
    private BukkitTask eventDebounceTask;
    private BukkitTask startupTask;
    private String lastSnapshot = null;
    private String lastMessageId = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.lastSnapshot = null;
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

        this.startupTask = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (Bukkit.getOnlinePlayers().isEmpty()) {
                sendStartupCard();
            } else {
                tickStatus();
            }
        }, 60L);

        schedulePeriodicTask();
    }

    @Override
    public void onDisable() {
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

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        scheduleInstantUpdate();
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        scheduleInstantUpdate();
    }

    private void scheduleInstantUpdate() {
        if (this.eventDebounceTask != null) {
            this.eventDebounceTask.cancel();
        }
        this.eventDebounceTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 20L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("serveractivity.admin") && !sender.isOp()) {
            sender.sendMessage("§cУ тебя нет прав для этой команды.");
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
            schedulePeriodicTask();
            tickStatus();
            sender.sendMessage("§aВебхук сохранён, статус отправлен.");
            return true;
        }

        sender.sendMessage("§eИспользование: /" + label + " reload или /" + label + " load <webhook>");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return List.of("reload", "load").stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase()))
                    .collect(Collectors.toList());
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            return List.of("<webhook>");
        }
        return List.of();
    }

    private void sendStartupCard() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url)) {
            return;
        }
        int maxPlayers = Bukkit.getMaxPlayers();
        String snapshot = "STARTED:" + maxPlayers;
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        String description = "***Server is online*** (`0/" + maxPlayers + "`)";
        String json = buildEmbedJson("**Server Activity**", description, COLOR_ONLINE);
        upsertWebhookMessageAsync(url, json);
    }

    private void sendOfflineCardSync() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url)) {
            return;
        }
        String snapshot = "OFFLINE";
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        int maxPlayers = Bukkit.getMaxPlayers();
        String description = "***Server is offline*** (`0/" + maxPlayers + "`)\n\n"
                + "> *Try joining — status data may be inaccurate.*";
        String json = buildEmbedJson("**Server Activity**", description, COLOR_OFFLINE);
        upsertWebhookMessageSync(url, json);
    }

    private void tickStatus() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (!isValidWebhookUrl(url)) {
            return;
        }

        List<String> onlineNames = Bukkit.getOnlinePlayers().stream()
                .map(Player::getName)
                .sorted()
                .collect(Collectors.toList());

        int online = onlineNames.size();
        int maxPlayers = Bukkit.getMaxPlayers();
        boolean isSleeping = (online == 0);

        String snapshot = isSleeping
                ? "SLEEPING:" + maxPlayers
                : "ONLINE:" + maxPlayers + ":" + String.join(",", onlineNames);

        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        String title = "**Server Activity**";
        String description;
        int color;

        if (isSleeping) {
            color = COLOR_SLEEPING;
            description = "***Server is sleeping*** (`0/" + maxPlayers + "`)";
        } else {
            color = COLOR_ONLINE;
            String playersList = onlineNames.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining("\n"));

            description = "***Online Players:*** `" + online + "/" + maxPlayers + "`\n"
                    + "__*Who is:*__\n"
                    + playersList;
        }

        String json = buildEmbedJson(title, description, color);
        upsertWebhookMessageAsync(url, json);
    }

    private boolean isValidWebhookUrl(String url) {
        return !url.isEmpty()
                && !url.contains("ВСТАВЬ_ССЫЛКУ")
                && (url.startsWith("https://discord.com/api/webhooks/")
                || url.startsWith("https://discordapp.com/api/webhooks/"));
    }

    private String buildEmbedJson(String title, String description, int color) {
        return "{\"embeds\":[{"
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"description\":\"" + escapeJson(description) + "\","
                + "\"color\":" + color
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
