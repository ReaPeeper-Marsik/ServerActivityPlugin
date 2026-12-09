package com.example.serveractivity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.stream.Collectors;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public class ServerActivityPlugin extends JavaPlugin {

    private HttpClient httpClient;
    private BukkitTask task;
    private Boolean lastWasSleeping = null;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.lastWasSleeping = null;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        int intervalSeconds = Math.max(15, getConfig().getInt("interval-seconds", 60));
        long ticks = intervalSeconds * 20L;

        // Вызываем на основном потоке, чтобы безопасно читать список игроков Bukkit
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

        int online = Bukkit.getOnlinePlayers().size();
        int max = Bukkit.getMaxPlayers();
        boolean isSleeping = (online == 0);

        // Если сервер уже в состоянии сна (0 игроков), не спамим повторно
        if (isSleeping && Boolean.TRUE.equals(this.lastWasSleeping)) {
            return;
        }
        this.lastWasSleeping = isSleeping;

        String content;
        if (isSleeping) {
            content = "**Server Activity**\n\n"
                    + "Server is sleeping (`0/" + max + "`)\n\n"
                    + "_Next update: every 1 minute._";
        } else {
            String playersList = Bukkit.getOnlinePlayers().stream()
                    .map(Player::getName)
                    .collect(Collectors.joining("\n"));

            content = "**Server Activity**\n\n"
                    + "Online Players: `" + online + "/" + max + "`\n"
                    + "Who is:\n"
                    + playersList + "\n\n"
                    + "_Next update: every 1 minute._";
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
