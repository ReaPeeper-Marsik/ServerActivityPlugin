package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class ServerActivityPlugin extends JavaPlugin {

    private HttpClient httpClient;
    private BukkitTask task;
    private String lastSnapshot = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.lastSnapshot = null;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        int intervalSeconds = Math.max(15, getConfig().getInt("interval-seconds", 60));
        long ticks = intervalSeconds * 20L;

        this.task = Bukkit.getScheduler().runTaskTimer(this, this::tickStatus, 40L, ticks);
    }

    @Override
    public void onDisable() {
        if (this.task != null) {
            this.task.cancel();
        }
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

        // Формируем слепок текущего состояния (либо SLEEPING, либо список ников)
        String snapshot = isSleeping ? "SLEEPING" : String.join(",", onlineNames);

        // Если состояние и список игроков не менялись с прошлого раза — не спамим
        if (snapshot.equals(this.lastSnapshot)) {
            return;
        }
        this.lastSnapshot = snapshot;

        String content;
        if (isSleeping) {
            content = "**Server Activity**\n\n"
                    + "***Server is sleeping*** (`0/20`)\n\n"
                    + "*Next update:* `Every 1 minute.`";
        } else {
            String playersList = onlineNames.stream()
                    .map(name -> "`" + name + "`")
                    .collect(Collectors.joining("\n"));

            content = "**Server Activity**\n\n"
                    + "***Online Players:*** `" + online + "/10000`\n"
                    + "__*Who is:*__\n"
                    + playersList + "\n\n"
                    + "*Next update:* `Every 1 minute.`";
        }

        String json = "{\"content\":\"" + escapeJson(content) + "\"}";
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
