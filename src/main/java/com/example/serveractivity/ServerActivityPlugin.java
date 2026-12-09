package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class ServerActivityPlugin extends JavaPlugin {

    private HttpClient httpClient;
    private BukkitTask task;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        int intervalSeconds = Math.max(15, getConfig().getInt("interval-seconds", 60));
        long ticks = intervalSeconds * 20L;

        this.task = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::sendStatus, 40L, ticks);
    }

    @Override
    public void onDisable() {
        if (this.task != null) {
            this.task.cancel();
        }
    }

    private void sendStatus() {
        String url = getConfig().getString("webhook-url", "").trim();
        if (url.isEmpty() || url.contains("ВСТАВЬ_ССЫЛКУ")) {
            return;
        }

        int online = Bukkit.getOnlinePlayers().size();
        int max = Bukkit.getMaxPlayers();
        int nextSec = Math.max(0, getConfig().getInt("interval-seconds", 60) - 1);

        String content = "**Server activity**\\n\\n"
                + "Players online: `" + online + "/" + max + "`\\n"
                + "Next update: `" + nextSec + " seconds.`";

        String json = "{\"content\":\"" + escapeJson(content) + "\"}";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding());
    }

    private String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}