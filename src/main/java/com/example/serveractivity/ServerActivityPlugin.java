package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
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

    private static final int COLOR_ONLINE = 0x2ECC71;   // Зелёный
    private static final int COLOR_SLEEPING = 0x5865F2; // Сине-фиолетовый

    private HttpClient httpClient;
    private BukkitTask periodicTask;
    private BukkitTask eventDebounceTask;
    private String lastSnapshot = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.lastSnapshot = null;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        Bukkit.getPluginManager().registerEvents(this, this);

        if (getCommand("activity") != null) {
            getCommand("activity").setExecutor(this);
            getCommand("activity").setTabCompleter(this);
        }

        schedulePeriodicTask();
    }

    @Override
    public void onDisable() {
        cancelTasks();
    }

    private void cancelTasks() {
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
        this.periodicTask = Bukkit.getScheduler().runTaskTimer(this, this::tickStatus, 40L, ticks);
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
        this.eventDebounceTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 40L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("serveractivity.admin") && !sender.isOp()) {
            sender.sendMessage("§cУ тебя нет прав для этой команды.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            getConfig().set("webhook-url", "");
            saveConfig();
            this.lastSnapshot = null;
            sender.sendMessage("§eВебхук удалён. Отправка уведомлений остановлена до ввода /" + label + " load <webhook>.");
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            String newUrl = args[1].trim();
            if (!newUrl.startsWith("https://discord.com/api/webhooks/")
                    && !newUrl.startsWith("https://discordapp.com/api/webhooks/")) {
                sender.sendMessage("§cНеверная ссылка. Она должна начинаться с https://discord.com/api/webhooks/");
                return true;
            }
            getConfig().set("webhook-url", newUrl);
            saveConfig();
            this.lastSnapshot = null;
            schedulePeriodicTask();
            tickStatus();
            sender.sendMessage("§aВебхук загружен и сохранён! Статус отправлен в Discord.");
            return true;
        }

        sender.sendMessage("§eИспользование:");
        sender.sendMessage("§7/" + label + " reload §f— удалить текущий вебхук");
        sender.sendMessage("§7/" + label + " load <webhook> §f— установить новый вебхук");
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

    private void tickStatus() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (url.isEmpty() || url.contains("ВСТАВЬ_ССЫЛКУ")) {
            return;
        }

        List<String> onlineNames = Bukkit.getOnlinePlayers().stream()
                .map(Player::getName)
                .sorted()
                .collect(Collectors.toList());

        int online = onlineNames.size();
        boolean isSleeping = (online == 0);

        String snapshot = isSleeping ? "SLEEPING" : String.join(",", onlineNames);
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        String title = "**Server Activity**";
        String description;
        int color;

        if (isSleeping) {
            color = COLOR_SLEEPING;
            description = "***Server is sleeping*** (`0/20`)\n\n"
                    + "*Next update:* `Every 1 minute.`";
        } else {
            color = COLOR_ONLINE;
            String playersList = onlineNames.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining("\n"));

            description = "***Online Players:*** `" + online + "/10000`\n"
                    + "__*Who is:*__\n"
                    + playersList + "\n\n"
                    + "*Next update:* `Every 1 minute.`";
        }

        String json = "{\"embeds\":[{"
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"description\":\"" + escapeJson(description) + "\","
                + "\"color\":" + color
                + "}]}";

        sendWebhookAsync(url, json);
    }

    private void sendWebhookAsync(String url, String json) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding());
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }
}package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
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

    private static final int COLOR_ONLINE = 0x2ECC71;   // Зелёный
    private static final int COLOR_SLEEPING = 0x5865F2; // Мягкий сине-фиолетовый (Discord blurple)

    private HttpClient httpClient;
    private BukkitTask periodicTask;
    private BukkitTask eventDebounceTask;
    private String lastSnapshot = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.lastSnapshot = null;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        Bukkit.getPluginManager().registerEvents(this, this);

        if (getCommand("activity") != null) {
            getCommand("activity").setExecutor(this);
            getCommand("activity").setTabCompleter(this);
        }

        schedulePeriodicTask();
    }

    @Override
    public void onDisable() {
        cancelTasks();
    }

    private void cancelTasks() {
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
        this.periodicTask = Bukkit.getScheduler().runTaskTimer(this, this::tickStatus, 40L, ticks);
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
        // Небольшая задержка 2 сек (40 тиков), чтобы список игроков успел обновиться
        this.eventDebounceTask = Bukkit.getScheduler().runTaskLater(this, this::tickStatus, 40L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("serveractivity.reload") && !sender.isOp()) {
                sender.sendMessage("§cУ тебя нет прав для этой команды.");
                return true;
            }
            reloadConfig();
            this.lastSnapshot = null;
            schedulePeriodicTask();
            tickStatus();
            sender.sendMessage("§aServerActivityPlugin перезагружен, конфиг обновлён.");
            return true;
        }
        sender.sendMessage("§eИспользование: /" + label + " reload");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return List.of("reload");
        }
        return List.of();
    }

    private void tickStatus() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (url.isEmpty() || url.contains("ВСТАВЬ_ССЫЛКУ")) {
            return;
        }

        List<String> onlineNames = Bukkit.getOnlinePlayers().stream()
                .map(Player::getName)
                .sorted()
                .collect(Collectors.toList());

        int online = onlineNames.size();
        boolean isSleeping = (online == 0);

        String snapshot = isSleeping ? "SLEEPING" : String.join(",", onlineNames);
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        String title = "**Server Activity**";
        String description;
        int color;

        if (isSleeping) {
            color = COLOR_SLEEPING;
            description = "***Server is sleeping*** (`0/20`)\n\n"
                    + "*Next update:* `Every 1 minute.`";
        } else {
            color = COLOR_ONLINE;
            String playersList = onlineNames.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining("\n"));

            description = "***Online Players:*** `" + online + "/10000`\n"
                    + "__*Who is:*__\n"
                    + playersList + "\n\n"
                    + "*Next update:* `Every 1 minute.`";
        }

        String json = "{\"embeds\":[{"
                + "\"title\":\"" + escapeJson(title) + "\","
                + "\"description\":\"" + escapeJson(description) + "\","
                + "\"color\":" + color
                + "}]}";

        sendWebhookAsync(url, json);
    }

    private void sendWebhookAsync(String url, String json) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding());
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "");
    }
}
