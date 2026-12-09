package com.example.serveractivity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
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
import org.bukkit.metadata.MetadataValue;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Keeps ONE Discord webhook message up to date.
 *
 * Threading model:
 *  - Main thread: reads Bukkit state, builds an immutable Status, hands it to the worker.
 *  - Worker thread ("ServerActivity-Discord"): the ONLY place that talks to Discord and the only
 *    writer of messageId. Requests are strictly serialized, pending updates are coalesced.
 *  - Bukkit config is touched only from the main thread.
 *
 * Source is ASCII-only on purpose (independent from the compiler's file encoding).
 */
public class ServerActivityPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final int COLOR_ONLINE = 0x2ECC71;
    private static final int COLOR_OFFLINE = 0xE74C3C;

    private static final String ADMIN_PERMISSION = "serveractivity.admin";
    private static final String HIDE_PERMISSION = "serveractivity.hide";
    private static final String USER_AGENT = "ServerActivity/1.0 (Bukkit plugin)";

    private static final String DEFAULT_OFFLINE_TEXT = "Server is sleeping or offline";
    private static final String DEFAULT_OFFLINE_NOTE =
            "Join the server to wake it up. Status data may be inaccurate.";

    private static final long JOIN_QUIT_DEBOUNCE_TICKS = 40L; // 2s: gives vanish plugins time to hide a joining player
    private static final int MAX_LIST_CHARS = 3500;           // embed description limit is 4096
    private static final int MAX_IMAGE_URL_LENGTH = 2048;
    private static final int MAX_SERVER_IP_LENGTH = 100;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);
    private static final long SHUTDOWN_BUDGET_MILLIS = 3500L; // total time onDisable() may block the main thread
    private static final long NO_DEADLINE = Long.MAX_VALUE;

    private static final Pattern WEBHOOK_PATTERN = Pattern.compile(
            "^https://(?:(?:ptb|canary)\\.)?(?:discord|discordapp)\\.com/api(?:/v\\d+)?/webhooks/\\d+/[A-Za-z0-9._-]+/?(?:\\?.*)?$");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    // host or IPv4, optional :port. Letters, digits, dots and hyphens only -> safe to put into the card.
    private static final Pattern SERVER_IP_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.-]*(?::\\d{1,5})?$");

    private HttpClient httpClient;
    private volatile ScheduledThreadPoolExecutor worker;
    private ScheduledFuture<?> heartbeatFuture;          // main thread only

    private BukkitTask periodicTask;                     // main thread only
    private BukkitTask eventDebounceTask;                // main thread only
    private BukkitTask startupTask;                      // main thread only
    private String lastKey;                              // main thread only

    private volatile boolean shuttingDown = false;
    private volatile String webhookUrl = "";             // written by main thread, read by worker
    private volatile String messageId = null;            // written by worker (and by main after worker stopped)
    private volatile Status latest = null;               // last status to show
    private volatile long notBefore = 0L;                // rate-limit / backoff deadline (epoch millis)
    private volatile int failures = 0;
    private final AtomicBoolean dirty = new AtomicBoolean(false);

    private volatile String offlineText = DEFAULT_OFFLINE_TEXT;
    private volatile String offlineNote = DEFAULT_OFFLINE_NOTE;
    private volatile String onlineBannerUrl = "";        // empty = no banner
    private volatile String offlineBannerUrl = "";       // empty = no banner
    private volatile String rejectedBanner = null;       // banner URL Discord refused (cleared on reload)
    private volatile String serverIp = "";               // empty = no "Server IP" line

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        this.shuttingDown = false;
        this.failures = 0;
        this.notBefore = 0L;
        this.latest = null;
        this.lastKey = null;
        this.dirty.set(false);

        saveDefaultConfig();
        loadTextsAndBanners();

        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "ServerActivity-Discord");
            t.setDaemon(true);
            return t;
        });
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setRemoveOnCancelPolicy(true);
        this.worker = executor;

        this.webhookUrl = readWebhookFromConfig();
        this.messageId = loadMessageId();

        Bukkit.getPluginManager().registerEvents(this, this);

        if (getCommand("activity") != null) {
            getCommand("activity").setExecutor(this);
            getCommand("activity").setTabCompleter(this);
        } else {
            getLogger().warning("Command 'activity' is not declared in plugin.yml");
        }

        this.startupTask = Bukkit.getScheduler().runTaskLater(this, () -> tickStatus(true), 40L);
        schedulePeriodicTask();
        scheduleHeartbeat();
    }

    @Override
    public void onDisable() {
        final long deadline = System.currentTimeMillis() + SHUTDOWN_BUDGET_MILLIS;
        this.shuttingDown = true;
        cancelBukkitTasks();
        if (this.heartbeatFuture != null) {
            this.heartbeatFuture.cancel(false);
            this.heartbeatFuture = null;
        }

        // Let a request that is already in flight finish briefly, drop everything queued.
        ScheduledThreadPoolExecutor w = this.worker;
        if (w != null) {
            w.shutdown();
            try {
                if (!w.awaitTermination(800, TimeUnit.MILLISECONDS)) {
                    w.shutdownNow(); // interrupts the blocking HttpClient.send
                    w.awaitTermination(200, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                w.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // Nobody else sends now, so the offline card is guaranteed to be the last write.
        // The whole shutdown is limited by SHUTDOWN_BUDGET_MILLIS.
        if (this.httpClient != null && isValidWebhookUrl(this.webhookUrl)) {
            deliver(new Status(false, Bukkit.getMaxPlayers(), List.of()), SHUTDOWN_TIMEOUT, deadline);
        }

        // Release the HTTP client's own threads/connections (matters for plugin reloads).
        if (this.httpClient != null) {
            this.httpClient.shutdownNow();
        }
    }

    private void cancelBukkitTasks() {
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
        this.periodicTask = Bukkit.getScheduler().runTaskTimer(this, () -> tickStatus(false), 100L, ticks);
    }

    /** Heartbeat runs on the worker thread (not on the Bukkit scheduler): it must keep working even if the server isn't ticking. */
    private void scheduleHeartbeat() {
        if (this.heartbeatFuture != null) {
            this.heartbeatFuture.cancel(false);
            this.heartbeatFuture = null;
        }
        ScheduledThreadPoolExecutor w = this.worker;
        int seconds = getConfig().getInt("heartbeat-seconds", 300);
        if (w == null || seconds <= 0) {
            return;
        }
        seconds = Math.max(60, seconds);
        try {
            this.heartbeatFuture = w.scheduleWithFixedDelay(this::heartbeat, seconds, seconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    /**
     * Reads the offline texts, banner URLs and server IP from config.yml (main thread only).
     * Missing, empty or invalid banner / IP = not shown (old configs without these keys keep working as before).
     */
    private void loadTextsAndBanners() {
        String text = getConfig().getString("offline-text", "");
        String note = getConfig().getString("offline-note", "");
        this.offlineText = (text == null || text.isBlank()) ? DEFAULT_OFFLINE_TEXT : text.trim();
        this.offlineNote = (note == null || note.isBlank()) ? DEFAULT_OFFLINE_NOTE : note.trim();

        this.onlineBannerUrl = readBanner("banners.online");
        this.offlineBannerUrl = readBanner("banners.offline");
        this.rejectedBanner = null; // give banners another chance after a reload

        this.serverIp = readServerIp();
    }

    private String readBanner(String path) {
        String value = getConfig().getString(path, "");
        value = value == null ? "" : value.trim();
        if (value.isEmpty()) {
            return "";
        }
        if (!isValidImageUrl(value)) {
            getLogger().warning("Ignoring '" + path + "': expected an http(s) image URL of at most "
                    + MAX_IMAGE_URL_LENGTH + " characters.");
            return "";
        }
        return value;
    }

    private String readServerIp() {
        String value = getConfig().getString("server-ip", "");
        value = value == null ? "" : value.trim();
        if (value.isEmpty()) {
            return "";
        }
        if (!isValidServerIp(value)) {
            getLogger().warning("Ignoring 'server-ip': expected a host name or IPv4 address with an optional :port.");
            return "";
        }
        return value;
    }

    private static String onOff(String bannerUrl) {
        return bannerUrl.isEmpty() ? "off" : "on";
    }

    // ------------------------------------------------------------------ events

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        scheduleInstantUpdate();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        scheduleInstantUpdate();
    }

    private void scheduleInstantUpdate() {
        if (this.shuttingDown || !isEnabled()) {
            return;
        }
        if (this.eventDebounceTask != null) {
            this.eventDebounceTask.cancel();
        }
        this.eventDebounceTask = Bukkit.getScheduler().runTaskLater(this, () -> tickStatus(false), JOIN_QUIT_DEBOUNCE_TICKS);
    }

    // ------------------------------------------------------------------ visibility

    private boolean isHidden(Player player, Collection<? extends Player> online) {
        // NOTE: serveractivity.hide must be declared with "default: false" in plugin.yml, otherwise OPs count as hidden.
        if (player.hasPermission(HIDE_PERMISSION)) {
            return true;
        }
        // Some vanish plugins keep the key and set it to false when unvanished -> check the value.
        for (MetadataValue value : player.getMetadata("vanished")) {
            if (value.asBoolean()) {
                return true;
            }
        }
        // Heuristic: hidden if at least half of the other online players can't see this player.
        int viewers = 0;
        int cannotSee = 0;
        for (Player viewer : online) {
            if (viewer.getUniqueId().equals(player.getUniqueId())) {
                continue;
            }
            viewers++;
            if (!viewer.canSee(player)) {
                cannotSee++;
            }
        }
        return viewers > 0 && cannotSee * 2 >= viewers;
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage("\u00a7cYou do not have permission to use this command.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("update")) {
            if (!isValidWebhookUrl(this.webhookUrl)) {
                sender.sendMessage("\u00a7cWebhook is not set. Use /" + label + " load <webhook> from the console.");
                return true;
            }
            tickStatus(true);
            sender.sendMessage("\u00a7aServer status card update queued.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            loadTextsAndBanners();
            applyWebhook(readWebhookFromConfig());
            schedulePeriodicTask();
            scheduleHeartbeat();
            sender.sendMessage("\u00a77Banners: online " + onOff(this.onlineBannerUrl)
                    + ", offline " + onOff(this.offlineBannerUrl) + ".");
            sender.sendMessage("\u00a77Server IP: " + (this.serverIp.isEmpty() ? "not set" : this.serverIp) + ".");
            if (isValidWebhookUrl(this.webhookUrl)) {
                tickStatus(true);
                sender.sendMessage("\u00a7aConfig reloaded, status card update queued.");
            } else {
                sender.sendMessage("\u00a7eConfig reloaded, but webhook-url is empty or invalid. Updates are paused.");
            }
            return true;
        }

        if (args.length >= 1 && args[0].equalsIgnoreCase("ip")) {
            return handleIpCommand(sender, label, args);
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("clear")) {
            getConfig().set("webhook-url", "");
            saveConfig();
            this.webhookUrl = "";
            this.latest = null;
            this.lastKey = null;
            this.dirty.set(false);
            resetMessageAsync();
            sender.sendMessage("\u00a7eWebhook URL and message ID cleared. Updates paused until /" + label + " load <webhook>.");
            return true;
        }

        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            if (sender instanceof Player) {
                // The webhook URL contains a secret token; do not put it into chat/command logs.
                sender.sendMessage("\u00a7cFor security reasons run this command from the server console.");
                return true;
            }
            String newUrl = args[1].trim();
            if (!isValidWebhookUrl(newUrl)) {
                sender.sendMessage("\u00a7cInvalid URL. Expected a https://discord.com/api/webhooks/<id>/<token> URL.");
                return true;
            }
            getConfig().set("webhook-url", newUrl);
            saveConfig();
            applyWebhook(newUrl);
            schedulePeriodicTask();
            tickStatus(true);
            sender.sendMessage("\u00a7aWebhook saved, status card update queued.");
            return true;
        }

        sender.sendMessage("\u00a7eUsage: /" + label + " <update|reload|clear|ip <address|clear>|load <webhook>>");
        return true;
    }

    /** /activity ip            -> show the current address
     *  /activity ip <address>  -> save it and show it in the card
     *  /activity ip clear      -> remove it from the card */
    private boolean handleIpCommand(CommandSender sender, String label, String[] args) {
        if (args.length == 1) {
            sender.sendMessage(this.serverIp.isEmpty()
                    ? "\u00a7eServer IP is not set. Usage: /" + label + " ip <address>"
                    : "\u00a7aServer IP: \u00a7f" + this.serverIp);
            return true;
        }
        if (args.length != 2) {
            sender.sendMessage("\u00a7eUsage: /" + label + " ip <address|clear>");
            return true;
        }

        String value = args[1].trim();
        if (value.equalsIgnoreCase("clear") || value.equalsIgnoreCase("off")) {
            getConfig().set("server-ip", "");
            saveConfig();
            this.serverIp = "";
            refreshCardAfterIpChange();
            sender.sendMessage("\u00a7eServer IP removed from the status card.");
            return true;
        }

        if (!isValidServerIp(value)) {
            sender.sendMessage("\u00a7cInvalid address. Use a host name or IPv4 address with an optional port, e.g. play.example.com or 1.2.3.4:25565");
            return true;
        }

        getConfig().set("server-ip", value);
        saveConfig();
        this.serverIp = value;
        refreshCardAfterIpChange();
        sender.sendMessage("\u00a7aServer IP saved: \u00a7f" + value);
        return true;
    }

    private void refreshCardAfterIpChange() {
        if (isValidWebhookUrl(this.webhookUrl)) {
            tickStatus(true);
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return List.of("update", "reload", "clear", "ip", "load").stream()
                    .filter(s -> s.startsWith(prefix))
                    .collect(Collectors.toList());
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("load")) {
            return List.of("<webhook>");
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("ip")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return List.of("clear", "<address>").stream()
                    .filter(s -> s.startsWith(prefix))
                    .collect(Collectors.toList());
        }
        return List.of();
    }

    private void applyWebhook(String newUrl) {
        String old = this.webhookUrl;
        this.webhookUrl = newUrl;
        if (!newUrl.equals(old)) {
            this.lastKey = null;
            this.latest = null;
            resetMessageAsync(); // a message ID belongs to one webhook
        }
    }

    private String readWebhookFromConfig() {
        String value = getConfig().getString("webhook-url", "");
        return value == null ? "" : value.trim();
    }

    // ------------------------------------------------------------------ main thread: collect state

    private void tickStatus(boolean force) {
        if (this.shuttingDown || !isEnabled() || !isValidWebhookUrl(this.webhookUrl)) {
            return;
        }

        Collection<? extends Player> online = Bukkit.getOnlinePlayers();
        List<String> names = new ArrayList<>();
        for (Player player : online) {
            if (!isHidden(player, online)) {
                names.add(player.getName());
            }
        }
        names.sort(String.CASE_INSENSITIVE_ORDER);

        Status status = new Status(true, Bukkit.getMaxPlayers(), names);
        String key = status.key();
        if (!force && key.equals(this.lastKey)) {
            return;
        }
        this.lastKey = key;
        enqueue(status);
    }

    private void enqueue(Status status) {
        this.latest = status;
        this.dirty.set(true);
        scheduleFlush(0L);
    }

    // ------------------------------------------------------------------ worker thread

    private void scheduleFlush(long delayMillis) {
        ScheduledThreadPoolExecutor w = this.worker;
        if (w == null || this.shuttingDown) {
            return;
        }
        try {
            w.schedule(this::flush, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void heartbeat() {
        try {
            if (this.shuttingDown || this.latest == null) {
                return;
            }
            this.dirty.set(true); // re-send the current state with a fresh "Updated" time
            flush();
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Heartbeat failed", t);
        }
    }

    private void flush() {
        try {
            if (this.shuttingDown) {
                return;
            }
            if (!this.dirty.getAndSet(false)) {
                return;
            }
            long wait = this.notBefore - System.currentTimeMillis();
            if (wait > 0) {
                this.dirty.set(true);
                scheduleFlush(wait);
                return;
            }
            Status status = this.latest;
            if (status == null) {
                return;
            }
            long retrySeconds = deliver(status, REQUEST_TIMEOUT, NO_DEADLINE);
            if (retrySeconds > 0) {
                this.notBefore = System.currentTimeMillis() + retrySeconds * 1000L;
                this.dirty.set(true);
                scheduleFlush(retrySeconds * 1000L);
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Unexpected error while updating the status card", t);
        }
    }

    /**
     * Sends the status (PATCH existing message, POST if there is none or it was deleted).
     * Blocking. Returns 0 on success (or when there is nothing to do), otherwise seconds to wait before retrying.
     * deadlineMillis (epoch millis) limits the total time; use NO_DEADLINE for normal updates.
     */
    private long deliver(Status status, Duration timeout, long deadlineMillis) {
        final String url = this.webhookUrl;
        if (this.httpClient == null || !isValidWebhookUrl(url)) {
            return 0L;
        }
        final String json = buildPayloadJson(status);

        try {
            String id = this.messageId;
            if (id != null && !id.isEmpty()) {
                Duration patchTimeout = limit(timeout, deadlineMillis);
                if (patchTimeout == null) {
                    return 0L; // out of time (shutdown only)
                }
                HttpResponse<String> patchResp = this.httpClient.send(
                        request("PATCH", messageUri(url, id), json, patchTimeout),
                        HttpResponse.BodyHandlers.ofString());
                int code = patchResp.statusCode();
                if (code >= 200 && code < 300) {
                    this.failures = 0;
                    return 0L;
                }
                if (code == 429) {
                    return rateLimited(patchResp);
                }
                if (code == 400 && dropRejectedBanner(status, patchResp.body())) {
                    return deliver(status, timeout, deadlineMillis); // retry once without the banner
                }
                if (code != 404) {
                    return failed("PATCH", code, patchResp.body());
                }
                getLogger().info("Status message not found anymore, creating a new one.");
                this.messageId = null;
                deleteMessageIdFile();
            }

            Duration postTimeout = limit(timeout, deadlineMillis);
            if (postTimeout == null) {
                return 0L; // out of time (shutdown only)
            }
            HttpResponse<String> postResp = this.httpClient.send(
                    request("POST", createUri(url), json, postTimeout),
                    HttpResponse.BodyHandlers.ofString());
            int code = postResp.statusCode();
            if (code >= 200 && code < 300) {
                String newId = extractMessageId(postResp.body());
                if (newId != null) {
                    this.messageId = newId;
                    saveMessageIdFile(newId);
                } else {
                    getLogger().warning("Discord accepted the message but no message ID was found in the response.");
                }
                this.failures = 0;
                return 0L;
            }
            if (code == 429) {
                return rateLimited(postResp);
            }
            if (code == 400 && dropRejectedBanner(status, postResp.body())) {
                return deliver(status, timeout, deadlineMillis); // retry once without the banner
            }
            return failed("POST", code, postResp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // only happens while stopping
            return 0L;
        } catch (IOException | RuntimeException e) {
            getLogger().warning("Discord request failed: " + e);
            return backoffSeconds();
        }
    }

    /** Remaining time for one request, or null when the deadline is (almost) reached. */
    private static Duration limit(Duration timeout, long deadlineMillis) {
        if (deadlineMillis == NO_DEADLINE) {
            return timeout;
        }
        long left = deadlineMillis - System.currentTimeMillis();
        if (left < 250L) {
            return null;
        }
        return Duration.ofMillis(Math.min(timeout.toMillis(), left));
    }

    /**
     * If Discord answered 400 and the error mentions the image, stop using this banner until /activity reload,
     * so a bad banner can never freeze the card. Returns true when the request should be retried without it.
     */
    private boolean dropRejectedBanner(Status status, String body) {
        String banner = bannerFor(status);
        if (banner.isEmpty() || banner.equals(this.rejectedBanner)) {
            return false;
        }
        if (body == null || !body.contains("image")) {
            return false;
        }
        this.rejectedBanner = banner;
        getLogger().warning("Discord rejected the banner image, sending the card without it until /activity reload: " + banner);
        return true;
    }

    private String bannerFor(Status status) {
        return status.online ? this.onlineBannerUrl : this.offlineBannerUrl;
    }

    private long rateLimited(HttpResponse<String> response) {
        long seconds = 5L;
        try {
            String header = response.headers().firstValue("Retry-After").orElse("5");
            seconds = (long) Math.ceil(Double.parseDouble(header.trim()));
        } catch (NumberFormatException ignored) {
        }
        seconds = Math.min(300L, Math.max(1L, seconds));
        getLogger().warning("Discord rate limit hit, retrying in " + seconds + "s");
        return seconds;
    }

    private long failed(String operation, int code, String body) {
        String snippet = body == null ? "" : body.substring(0, Math.min(body.length(), 200));
        getLogger().warning("Discord " + operation + " returned HTTP " + code + ": " + snippet);
        return backoffSeconds();
    }

    private long backoffSeconds() {
        int n = ++this.failures;
        return Math.min(300L, 5L << Math.min(n - 1, 6));
    }

    private HttpRequest request(String method, URI uri, String json, Duration timeout) {
        return HttpRequest.newBuilder()
                .uri(uri)
                .header("Content-Type", "application/json")
                .header("User-Agent", USER_AGENT)
                .timeout(timeout)
                .method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
    }

    // ------------------------------------------------------------------ URLs / JSON

    private boolean isValidWebhookUrl(String url) {
        if (url == null || url.isEmpty() || !WEBHOOK_PATTERN.matcher(url).matches()) {
            return false;
        }
        try {
            URI.create(url);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isValidImageUrl(String url) {
        if (url == null || url.isEmpty() || url.length() > MAX_IMAGE_URL_LENGTH) {
            return false;
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            return ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    && uri.getHost() != null
                    && !uri.getHost().isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Host name or IPv4 with an optional :port (1-65535). Only characters that are safe inside the card. */
    private static boolean isValidServerIp(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_SERVER_IP_LENGTH) {
            return false;
        }
        if (!SERVER_IP_PATTERN.matcher(value).matches()) {
            return false;
        }
        int colon = value.lastIndexOf(':');
        if (colon >= 0) {
            try {
                int port = Integer.parseInt(value.substring(colon + 1));
                return port >= 1 && port <= 65535;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    /** Splits "base?query" into {base without trailing slash, query without '?'}. */
    private static String[] splitUrl(String url) {
        int q = url.indexOf('?');
        String base = q >= 0 ? url.substring(0, q) : url;
        String query = q >= 0 ? url.substring(q + 1) : "";
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return new String[] {base, query};
    }

    private static URI messageUri(String webhookUrl, String id) {
        String[] parts = splitUrl(webhookUrl);
        String query = parts[1].isEmpty() ? "" : "?" + parts[1]; // keeps ?thread_id=...
        return URI.create(parts[0] + "/messages/" + id + query);
    }

    private static URI createUri(String webhookUrl) {
        String[] parts = splitUrl(webhookUrl);
        String query = "?" + (parts[1].isEmpty() ? "" : parts[1] + "&") + "wait=true";
        return URI.create(parts[0] + query);
    }

    private String buildPayloadJson(Status status) {
        long epochSec = Instant.now().getEpochSecond();
        String description;
        int color;
        final String bannerUrl = bannerFor(status);
        final String ip = this.serverIp;
        final String ipLine = ip.isEmpty() ? "" : "***Server IP:*** `" + ip + "`\n";

        if (!status.online) {
            color = COLOR_OFFLINE;
            description = "***" + this.offlineText + "*** (`0/" + status.maxPlayers + "`)\n"
                    + ipLine
                    + "*Updated:* <t:" + epochSec + ":R>\n\n"
                    + "> *" + this.offlineNote + "*";
        } else if (status.names.isEmpty()) {
            color = COLOR_ONLINE;
            description = "***Server is online*** (`0/" + status.maxPlayers + "`)\n"
                    + ipLine
                    + "*Updated:* <t:" + epochSec + ":R>";
        } else {
            color = COLOR_ONLINE;
            StringBuilder list = new StringBuilder();
            int shown = 0;
            for (String name : status.names) {
                String line = "`" + name + "`\n";
                if (list.length() + line.length() > MAX_LIST_CHARS) {
                    break;
                }
                list.append(line);
                shown++;
            }
            if (shown < status.names.size()) {
                list.append("*...and ").append(status.names.size() - shown).append(" more*\n");
            }
            description = "***Online Players:*** `" + status.names.size() + "/" + status.maxPlayers + "`\n"
                    + ipLine
                    + "__*Who is:*__\n"
                    + list
                    + "*Updated:* <t:" + epochSec + ":R>";
        }

        JsonObject embed = new JsonObject();
        embed.addProperty("title", "**Server Activity**");
        embed.addProperty("description", description);
        embed.addProperty("color", color);
        embed.addProperty("timestamp", Instant.ofEpochSecond(epochSec).toString());

        if (!bannerUrl.isEmpty() && !bannerUrl.equals(this.rejectedBanner)) {
            JsonObject image = new JsonObject();
            image.addProperty("url", bannerUrl);
            embed.add("image", image);
        }

        JsonArray embeds = new JsonArray();
        embeds.add(embed);

        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray());

        JsonObject root = new JsonObject();
        root.add("embeds", embeds);
        root.add("allowed_mentions", allowedMentions);
        return root.toString();
    }

    @SuppressWarnings("deprecation")
    private String extractMessageId(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        try {
            JsonElement element = new JsonParser().parse(body);
            if (element.isJsonObject()) {
                JsonElement id = element.getAsJsonObject().get("id"); // top-level id only
                if (id != null && id.isJsonPrimitive()) {
                    String value = id.getAsString();
                    if (DIGITS.matcher(value).matches()) {
                        return value;
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ message id persistence (own file, no config writes from other threads)

    private Path stateFile() {
        return getDataFolder().toPath().resolve("message-id.txt");
    }

    private String loadMessageId() {
        String id = null;
        try {
            Path file = stateFile();
            if (Files.isRegularFile(file)) {
                id = Files.readString(file, StandardCharsets.UTF_8).trim();
            }
        } catch (IOException e) {
            getLogger().warning("Could not read message-id.txt: " + e);
        }
        if (id == null || id.isEmpty()) {
            id = getConfig().getString("last-message-id", ""); // legacy location
        }
        id = id == null ? "" : id.trim();
        return DIGITS.matcher(id).matches() ? id : null;
    }

    private void saveMessageIdFile(String id) {
        try {
            getDataFolder().mkdirs();
            Files.writeString(stateFile(), id, StandardCharsets.UTF_8);
        } catch (IOException e) {
            getLogger().warning("Could not save message-id.txt: " + e);
        }
    }

    private void deleteMessageIdFile() {
        try {
            Files.deleteIfExists(stateFile());
        } catch (IOException e) {
            getLogger().warning("Could not delete message-id.txt: " + e);
        }
    }

    private void resetMessageAsync() {
        ScheduledThreadPoolExecutor w = this.worker;
        if (w == null) {
            return;
        }
        try {
            w.execute(() -> {
                this.messageId = null;
                deleteMessageIdFile();
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    // ------------------------------------------------------------------ model

    private static final class Status {
        final boolean online;
        final int maxPlayers;
        final List<String> names;

        Status(boolean online, int maxPlayers, List<String> names) {
            this.online = online;
            this.maxPlayers = maxPlayers;
            this.names = List.copyOf(names);
        }

        String key() {
            return online
                    ? "ONLINE:" + maxPlayers + ":" + String.join(",", names)
                    : "OFFLINE:" + maxPlayers;
        }
    }
}
