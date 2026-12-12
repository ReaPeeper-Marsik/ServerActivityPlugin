package com.example.serveractivity;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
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
 * Keeps TWO Discord messages (same webhook, same channel) up to date:
 *  - STATUS: online/offline, players, banner
 *  - INFO:   server IP, version, peak players (today / all-time), TPS and RAM
 *
 * Optional join announcements go to a SECOND webhook (announce-webhook), with no mentions at all.
 * A player is announced only after staying online for min-playtime-seconds. Rapid re-joins block the
 * nick temporarily, and a re-join within reconnect-grace-seconds of leaving is not announced at all.
 * Optional airdrop announcements are picked up from the console log (UltimateAirdrops).
 *
 * Threading model:
 *  - Main thread: reads Bukkit state, owns all announcement state, builds immutable snapshots,
 *    hands them to the worker.
 *  - Worker thread ("ServerActivity-Discord"): the ONLY place that sends/edits the two Discord
 *    cards and the only writer of their message IDs. Requests are strictly serialized, pending
 *    updates are coalesced.
 *  - Join and airdrop announcements are sent via the HTTP client's own async path (not the worker
 *    thread), so a slow or failing announcement never delays a card update. An announcement is only
 *    re-sent when Discord has certainly not posted it (HTTP 429 or no connection), never after a timeout.
 *  - On shutdown the worker is stopped first, then both offline cards are sent in parallel.
 *  - Bukkit config is touched only from the main thread.
 *
 * Source is ASCII-only on purpose (independent from the compiler's file encoding).
 */
public class ServerActivityPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final int COLOR_ONLINE = 0x2ECC71;
    private static final int COLOR_OFFLINE = 0xE74C3C;
    private static final int COLOR_INFO = 0x3498DB;
    private static final int COLOR_INFO_OFFLINE = 0x95A5A6;

    private static final String ADMIN_PERMISSION = "serveractivity.admin";
    private static final String HIDE_PERMISSION = "serveractivity.hide";
    private static final String USER_AGENT = "ServerActivity/3.2.6 (Bukkit plugin)";

    private static final String DEFAULT_OFFLINE_TEXT = "Server is sleeping or offline";
    private static final String DEFAULT_OFFLINE_NOTE =
            "Join the server to wake it up. Status data may be inaccurate.";

    // Used when config.yml has no "airdrop-names" section (e.g. an old config after an update).
    private static final Map<Integer, String> DEFAULT_AIRDROP_NAMES = Map.of(
            1, "Common", 2, "Rare", 3, "Epic", 4, "Legendary", 5, "Sphere");

    private static final long JOIN_QUIT_DEBOUNCE_TICKS = 40L; // 2s: gives vanish plugins time to hide a joining player
    private static final int MAX_LIST_CHARS = 3500;           // embed description limit is 4096
    private static final int MAX_ANNOUNCE_LIST_CHARS = 1500;  // message content limit is 2000
    private static final int MAX_IMAGE_URL_LENGTH = 2048;
    private static final int MAX_SERVER_IP_LENGTH = 100;
    private static final int MAX_NAME_CHARS = 32;
    private static final double BYTES_PER_GB = 1024.0 * 1024.0 * 1024.0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ANNOUNCE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);
    private static final long SHUTDOWN_BUDGET_MILLIS = 3500L; // total time onDisable() may block the main thread
    private static final long NO_DEADLINE = Long.MAX_VALUE;

    private static final Pattern WEBHOOK_PATTERN = Pattern.compile(
            "^https://(?:(?:ptb|canary)\\.)?(?:discord|discordapp)\\.com/api(?:/v\\d+)?/webhooks/\\d+/[A-Za-z0-9._-]+/?(?:\\?.*)?$");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    // host or IPv4, optional :port. Letters, digits, dots and hyphens only -> safe to put into the card.
    private static final Pattern SERVER_IP_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.-]*(?::\\d{1,5})?$");
    // Characters that would break Discord formatting; anything else is kept, so offline-mode and
    // Bedrock/Geyser nicknames still get announced. No mention risk: allowed_mentions.parse is always empty.
    private static final Pattern UNSAFE_NAME_CHARS = Pattern.compile("[`\\\\\\r\\n]");
    // UltimateAirdrops console line, e.g. "[UltimateAirdrops] Airdrop with ID 4 has been succesfully summoned at 1842 114 1816"
    private static final Pattern AIRDROP_SPAWN_LOG = Pattern.compile(
            "Airdrop with ID (\\d+) has been succ\\w+ summoned at (-?[0-9.]+) (-?[0-9.]+) (-?[0-9.]+)");

    /** Which of the two Discord messages a request is about. */
    private enum Target { STATUS, INFO }

    private HttpClient httpClient;
    private volatile ScheduledThreadPoolExecutor worker;
    private ScheduledFuture<?> heartbeatFuture;          // main thread only

    private BukkitTask periodicTask;                     // main thread only
    private BukkitTask eventDebounceTask;                // main thread only
    private BukkitTask startupTask;                      // main thread only
    private BukkitTask announceTask;                     // main thread only
    private AirdropLogAppender airdropLogAppender;       // main thread only
    private String lastKey;                              // main thread only
    private String lastInfoKey;                          // main thread only
    private ZoneId zone = ZoneId.systemDefault();        // main thread only
    private LocalDate peakDate = null;                   // main thread only

    // ---- join announcement state (main thread only) ----
    private final Map<String, Session> sessions = new HashMap<>();          // lowercase name -> current join
    private final Map<String, Deque<Long>> joinHistory = new HashMap<>();   // lowercase name -> recent join times (millis)
    private final Map<String, Long> blockedUntil = new HashMap<>();         // lowercase name -> epoch millis
    private final Map<String, Long> lastQuitAt = new HashMap<>();           // lowercase name -> epoch millis of last quit
    private final Set<String> pendingAnnounce = new LinkedHashSet<>();      // verified nicks waiting for the batch
    private long lastAnnounceAt = 0L;
    private long sessionCounter = 0L;

    private volatile boolean shuttingDown = false;
    private volatile String webhookUrl = "";             // written by main thread, read by worker
    private volatile String announceUrl = "";            // written by main thread only
    private volatile String statusMessageId = null;      // written by worker (and by shutdown threads after worker stopped)
    private volatile String infoMessageId = null;        // written by worker (and by shutdown threads after worker stopped)
    private volatile Status latest = null;               // last status to show
    private volatile Info latestInfo = null;             // last info snapshot (TPS, peaks)
    private volatile long notBefore = 0L;                // rate-limit / backoff deadline (epoch millis)
    private volatile int failures = 0;
    private final AtomicBoolean dirtyStatus = new AtomicBoolean(false);
    private final AtomicBoolean dirtyInfo = new AtomicBoolean(false);

    private volatile String offlineText = DEFAULT_OFFLINE_TEXT;
    private volatile String offlineNote = DEFAULT_OFFLINE_NOTE;
    private volatile String onlineBannerUrl = "";        // empty = no banner
    private volatile String offlineBannerUrl = "";       // empty = no banner
    private volatile String rejectedBanner = null;       // banner URL Discord refused (cleared on reload)
    private volatile String serverIp = "";               // empty = no "Server IP" line

    private volatile boolean infoEnabled = true;
    private volatile boolean showVersion = true;
    private volatile boolean showPeak = true;
    private volatile boolean showAllTimePeak = true;
    private volatile boolean showPerformance = true;
    private volatile String versionText = "";
    private volatile int peakToday = 0;
    private volatile int peakAllTime = 0;

    // announcement settings (main thread only, read in loadSettings)
    private int annMinPlaytimeSec = 60;
    private int annBatchSec = 10;
    private int annMinGapSec = 300;
    private int annRapidLimit = 3;
    private int annRapidWindowSec = 10;
    private int annChurnLimit = 5;
    private int annChurnWindowSec = 60;
    private int annBlockSec = 600;
    private int annReconnectGraceSec = 600;

    /** One join of one player. A check only counts if its session is still the current one. */
    private static final class Session {
        final UUID uuid;
        final String name;
        final long id;

        Session(UUID uuid, String name, long id) {
            this.uuid = uuid;
            this.name = name;
            this.id = id;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        this.shuttingDown = false;
        this.failures = 0;
        this.notBefore = 0L;
        this.latest = null;
        this.latestInfo = null;
        this.lastKey = null;
        this.lastInfoKey = null;
        this.dirtyStatus.set(false);
        this.dirtyInfo.set(false);

        saveDefaultConfig();
        loadSettings();
        this.versionText = detectVersion();
        loadPeak();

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
        this.statusMessageId = loadMessageId(Target.STATUS);
        this.infoMessageId = loadMessageId(Target.INFO);

        Bukkit.getPluginManager().registerEvents(this, this);
        attachAirdropLogListener();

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
        detachAirdropLogListener();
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

        // Nobody else sends now, so the offline cards are guaranteed to be the last writes.
        // Both cards are sent at the same time; the whole shutdown is limited by SHUTDOWN_BUDGET_MILLIS.
        if (this.httpClient != null && isValidWebhookUrl(this.webhookUrl)) {
            sendOfflineCards(deadline);
        }

        // Release the HTTP client's own threads/connections (matters for plugin reloads).
        if (this.httpClient != null) {
            this.httpClient.shutdownNow();
        }
    }

    /** Sends the red main card on this thread and the grey info card on a short-lived helper thread, at the same time. */
    private void sendOfflineCards(long deadline) {
        final Status offlineStatus = new Status(false, Bukkit.getMaxPlayers(), List.of());

        Thread infoThread = null;
        if (this.infoEnabled) {
            final Info offlineInfo = new Info(Double.NaN, this.peakToday, this.peakAllTime);
            infoThread = new Thread(
                    () -> deliverInfo(offlineInfo, false, SHUTDOWN_TIMEOUT, deadline),
                    "ServerActivity-Shutdown");
            infoThread.setDaemon(true);
            infoThread.start();
        }

        deliverStatus(offlineStatus, SHUTDOWN_TIMEOUT, deadline);

        if (infoThread != null) {
            try {
                infoThread.join(Math.max(1L, deadline - System.currentTimeMillis()));
                if (infoThread.isAlive()) {
                    infoThread.interrupt(); // out of time
                }
            } catch (InterruptedException e) {
                infoThread.interrupt();
                Thread.currentThread().interrupt();
            }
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
        if (this.announceTask != null) {
            this.announceTask.cancel();
            this.announceTask = null;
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
     * Reads texts, banners, server IP, time zone, info-card and announcement options from config.yml (main thread only).
     * Missing, empty or invalid values = feature off (old configs keep working as before).
     */
    private void loadSettings() {
        String text = getConfig().getString("offline-text", "");
        String note = getConfig().getString("offline-note", "");
        this.offlineText = (text == null || text.isBlank()) ? DEFAULT_OFFLINE_TEXT : text.trim();
        this.offlineNote = (note == null || note.isBlank()) ? DEFAULT_OFFLINE_NOTE : note.trim();

        this.onlineBannerUrl = readBanner("banners.online");
        this.offlineBannerUrl = readBanner("banners.offline");
        this.rejectedBanner = null; // give banners another chance after a reload

        this.serverIp = readServerIp();

        this.infoEnabled = getConfig().getBoolean("info-card.enabled", true);
        this.showVersion = getConfig().getBoolean("info-card.show-version", true);
        this.showPeak = getConfig().getBoolean("info-card.show-peak", true);
        this.showAllTimePeak = getConfig().getBoolean("info-card.show-all-time-peak", true);
        this.showPerformance = getConfig().getBoolean("info-card.show-performance", true);

        this.annMinPlaytimeSec = Math.max(0, getConfig().getInt("announce.min-playtime-seconds", 60));
        this.annBatchSec = Math.max(1, getConfig().getInt("announce.batch-seconds", 10));
        this.annMinGapSec = Math.max(0, getConfig().getInt("announce.min-gap-seconds", 300));
        this.annRapidLimit = Math.max(2, getConfig().getInt("announce.rapid-join-limit", 3));
        this.annRapidWindowSec = Math.max(1, getConfig().getInt("announce.rapid-window-seconds", 10));
        this.annChurnLimit = Math.max(2, getConfig().getInt("announce.churn-join-limit", 5));
        this.annChurnWindowSec = Math.max(1, getConfig().getInt("announce.churn-window-seconds", 60));
        this.annBlockSec = Math.max(0, getConfig().getInt("announce.block-seconds", 600));
        this.annReconnectGraceSec = Math.max(0, getConfig().getInt("announce.reconnect-grace-seconds", 600));
        this.announceUrl = readAnnounceWebhook();

        loadZone();
    }

    private void loadZone() {
        String tz = getConfig().getString("timezone", "");
        tz = tz == null ? "" : tz.trim();
        if (tz.isEmpty()) {
            this.zone = ZoneId.systemDefault();
            return;
        }
        try {
            this.zone = ZoneId.of(tz);
        } catch (DateTimeException e) {
            getLogger().warning("Unknown 'timezone' value '" + tz + "', using the server's time zone instead.");
            this.zone = ZoneId.systemDefault();
        }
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

    private String readAnnounceWebhook() {
        String value = getConfig().getString("announce-webhook", "");
        value = value == null ? "" : value.trim();
        if (value.isEmpty()) {
            return "";
        }
        if (!isValidWebhookUrl(value)) {
            getLogger().warning("Ignoring 'announce-webhook': expected a https://discord.com/api/webhooks/ URL.");
            return "";
        }
        return value;
    }

    private static String onOff(String bannerUrl) {
        return bannerUrl.isEmpty() ? "off" : "on";
    }

    // ------------------------------------------------------------------ version / TPS / RAM / peaks

    /** "Paper 26.3": server name + Minecraft version taken from the Bukkit API version string. */
    private static String detectVersion() {
        try {
            String bukkitVersion = Bukkit.getBukkitVersion(); // e.g. "26.3-R0.1-SNAPSHOT"
            int dash = bukkitVersion.indexOf('-');
            String mc = dash > 0 ? bukkitVersion.substring(0, dash) : bukkitVersion;
            return (Bukkit.getName() + " " + mc).replace('`', '\'').trim();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** 1-minute TPS average (Paper), capped at 20. NaN if the server can't tell. */
    private static double readTps() {
        try {
            double[] tps = Bukkit.getTPS();
            if (tps != null && tps.length > 0) {
                return Math.min(20.0, tps[0]);
            }
        } catch (Throwable ignored) {
        }
        return Double.NaN;
    }

    private static String formatTps(double tps) {
        return Double.isNaN(tps) ? "n/a" : String.format(Locale.ROOT, "%.1f", tps);
    }

    /** JVM heap usage (what the Java process uses), not the RAM of the whole host. */
    private static String formatRam() {
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory() == Long.MAX_VALUE ? rt.totalMemory() : rt.maxMemory();
        long used = rt.totalMemory() - rt.freeMemory();
        return String.format(Locale.ROOT, "%.1f / %.1f GB", used / BYTES_PER_GB, max / BYTES_PER_GB);
    }

    /** "0 players", "1 player", "7 players" - so nobody mistakes a peak for something else. */
    private static String playersText(int count) {
        return count + (count == 1 ? " player" : " players");
    }

    private Path peakFile() {
        return getDataFolder().toPath().resolve("peak.txt");
    }

    /**
     * Loads the peaks from peak.txt ("yyyy-MM-dd today allTime").
     * Older files without the all-time value ("yyyy-MM-dd today") are accepted: that day's peak becomes the start value.
     * A "today" value saved on another day is ignored, the all-time record is always kept.
     */
    private void loadPeak() {
        this.peakDate = LocalDate.now(this.zone);
        this.peakToday = 0;
        this.peakAllTime = 0;
        try {
            Path file = peakFile();
            if (!Files.isRegularFile(file)) {
                return;
            }
            String[] parts = Files.readString(file, StandardCharsets.UTF_8).trim().split("\\s+");
            if (parts.length < 2) {
                return;
            }
            LocalDate savedDate = LocalDate.parse(parts[0]);
            int savedToday = Math.max(0, Integer.parseInt(parts[1]));
            int savedAllTime = savedToday;
            if (parts.length >= 3) {
                savedAllTime = Math.max(savedToday, Math.max(0, Integer.parseInt(parts[2])));
            }
            this.peakAllTime = savedAllTime;
            if (savedDate.equals(this.peakDate)) {
                this.peakToday = savedToday;
            }
        } catch (IOException | RuntimeException e) {
            getLogger().warning("Could not read peak.txt, starting from 0: " + e);
        }
    }

    /** Called on the main thread with the number of VISIBLE players. */
    private void updatePeak(int visiblePlayers) {
        LocalDate today = LocalDate.now(this.zone);
        boolean changed = false;
        if (!today.equals(this.peakDate)) {
            this.peakDate = today;
            this.peakToday = visiblePlayers; // new day: players that are already online count
            changed = true;
        } else if (visiblePlayers > this.peakToday) {
            this.peakToday = visiblePlayers;
            changed = true;
        }
        if (visiblePlayers > this.peakAllTime) {
            this.peakAllTime = visiblePlayers;
            changed = true;
        }
        if (changed) {
            try {
                getDataFolder().mkdirs();
                Files.writeString(peakFile(),
                        this.peakDate + " " + this.peakToday + " " + this.peakAllTime,
                        StandardCharsets.UTF_8);
            } catch (IOException e) {
                getLogger().warning("Could not save peak.txt: " + e);
            }
        }
    }

    // ------------------------------------------------------------------ events

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        scheduleInstantUpdate();
        trackJoinForAnnouncement(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        scheduleInstantUpdate();
        Player player = event.getPlayer();
        String key = player.getName().toLowerCase(Locale.ROOT);
        Session session = this.sessions.get(key);
        if (session != null && session.uuid.equals(player.getUniqueId())) {
            this.sessions.remove(key); // left before the minute was over: nothing to announce
        }
        this.lastQuitAt.put(key, System.currentTimeMillis()); // used to recognise a quick re-join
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

    // ------------------------------------------------------------------ join announcements (main thread only)

    /**
     * Called on every join. Blocks the nick if it joins too often. A re-join within reconnect-grace-seconds
     * of the last quit is not announced at all. Otherwise a new session starts: after min-playtime-seconds
     * the session is checked and, if the player is still online, announced.
     */
    private void trackJoinForAnnouncement(Player player) {
        if (this.shuttingDown || !isEnabled() || !isValidWebhookUrl(this.announceUrl)) {
            return;
        }
        String name = player.getName();
        String key = name.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();

        Long until = this.blockedUntil.get(key);
        if (until != null && now < until) {
            return; // blocked for join spam: never announced until the block expires
        }

        Deque<Long> history = this.joinHistory.computeIfAbsent(key, k -> new ArrayDeque<>());
        history.addLast(now);
        long keep = Math.max(this.annRapidWindowSec, this.annChurnWindowSec) * 1000L;
        while (!history.isEmpty() && now - history.peekFirst() > keep) {
            history.pollFirst();
        }

        int rapid = countSince(history, now - this.annRapidWindowSec * 1000L);
        int churn = countSince(history, now - this.annChurnWindowSec * 1000L);
        if (rapid >= this.annRapidLimit || churn >= this.annChurnLimit) {
            this.blockedUntil.put(key, now + this.annBlockSec * 1000L);
            this.sessions.remove(key);
            this.pendingAnnounce.removeIf(n -> n.equalsIgnoreCase(name));
            getLogger().warning("Join announcements paused for '" + name + "' for " + this.annBlockSec
                    + "s: too many joins in a short time.");
            return;
        }

        Long quitAt = this.lastQuitAt.get(key);
        if (quitAt != null && now - quitAt < this.annReconnectGraceSec * 1000L) {
            return; // came back within the grace period: a reconnect, not a new arrival
        }

        long id = ++this.sessionCounter;
        this.sessions.put(key, new Session(player.getUniqueId(), name, id));
        // Playtime is counted from this join. A later re-join creates a new session and makes this check outdated.
        Bukkit.getScheduler().runTaskLater(this, () -> verifyPlaytime(key, id), this.annMinPlaytimeSec * 20L);
    }

    private static int countSince(Deque<Long> history, long since) {
        int n = 0;
        for (long t : history) {
            if (t >= since) {
                n++;
            }
        }
        return n;
    }

    /** Runs min-playtime-seconds after a join. Announces the player only if this session is still current and they are still online. */
    private void verifyPlaytime(String key, long id) {
        Session session = this.sessions.get(key);
        if (this.shuttingDown || session == null || session.id != id) {
            return; // left, re-joined or was blocked since: this check is outdated
        }
        this.sessions.remove(key);

        Player player = Bukkit.getPlayer(session.uuid);
        if (player == null || !player.isOnline()) {
            return;
        }
        if (isHidden(player, Bukkit.getOnlinePlayers())) {
            return; // hidden / vanished players are never announced
        }
        this.pendingAnnounce.add(session.name);
        scheduleAnnounceBatch(this.annBatchSec * 20L);
    }

    /** The first verified player opens a batch window; everyone verified inside it goes into one message. */
    private void scheduleAnnounceBatch(long delayTicks) {
        if (this.announceTask != null) {
            return;
        }
        this.announceTask = Bukkit.getScheduler().runTaskLater(this, this::flushAnnouncements, Math.max(1L, delayTicks));
    }

    private void flushAnnouncements() {
        this.announceTask = null;
        if (this.shuttingDown || this.pendingAnnounce.isEmpty()) {
            return;
        }
        if (!isValidWebhookUrl(this.announceUrl)) {
            this.pendingAnnounce.clear();
            return;
        }

        long now = System.currentTimeMillis();
        long readyAt = this.lastAnnounceAt + this.annMinGapSec * 1000L;
        if (now < readyAt) {
            // Too soon after the last message: wait, names keep collecting in pendingAnnounce.
            scheduleAnnounceBatch(millisToTicks(readyAt - now));
            return;
        }

        List<String> names = new ArrayList<>();
        for (String name : this.pendingAnnounce) {
            if (!name.isEmpty() && name.length() <= MAX_NAME_CHARS && !UNSAFE_NAME_CHARS.matcher(name).find()) {
                names.add(name);
            } else {
                getLogger().warning("Skipped a join announcement for a name with unsupported characters: " + name);
            }
        }
        this.pendingAnnounce.clear();
        if (names.isEmpty()) {
            return;
        }

        this.lastAnnounceAt = now;
        String text = buildAnnounceText(names);
        postAnnouncement(this.announceUrl, text, true);
    }

    private static long millisToTicks(long millis) {
        return Math.max(1L, (millis + 49L) / 50L);
    }

    /** "`X` joined the server" or "Players joined: `A`, `B`" (with "and N more" if the list is too long). No mentions at all. */
    private static String buildAnnounceText(List<String> names) {
        if (names.size() == 1) {
            return "`" + names.get(0) + "` joined the server";
        }
        StringBuilder list = new StringBuilder();
        int shown = 0;
        for (String name : names) {
            String part = (shown == 0 ? "" : ", ") + "`" + name + "`";
            if (list.length() + part.length() > MAX_ANNOUNCE_LIST_CHARS) {
                break;
            }
            list.append(part);
            shown++;
        }
        String text = "Players joined: " + list;
        if (shown < names.size()) {
            text += " and " + (names.size() - shown) + " more";
        }
        return text;
    }

    /** Removes expired blocks, old join records and old quit times so the maps don't grow forever. Main thread. */
    private void pruneAnnounceState() {
        long now = System.currentTimeMillis();
        this.blockedUntil.values().removeIf(until -> until <= now);
        long keep = Math.max(this.annRapidWindowSec, this.annChurnWindowSec) * 1000L;
        this.joinHistory.values().forEach(history -> {
            while (!history.isEmpty() && now - history.peekFirst() > keep) {
                history.pollFirst();
            }
        });
        this.joinHistory.values().removeIf(Deque::isEmpty);
        long grace = this.annReconnectGraceSec * 1000L;
        this.lastQuitAt.values().removeIf(quit -> now - quit >= grace);
    }

    /** Drops everything that is waiting to be announced (used when the announce channel is removed). */
    private void clearPendingAnnouncements() {
        this.pendingAnnounce.clear();
        this.sessions.clear();
        if (this.announceTask != null) {
            this.announceTask.cancel();
            this.announceTask = null;
        }
    }

    // ------------------------------------------------------------------ airdrop spawn announcements (UltimateAirdrops)

    /** Watches the server console for UltimateAirdrops' spawn line. Config is read on enable only. */
    private void attachAirdropLogListener() {
        if (!getConfig().getBoolean("airdrop-announce", true)) {
            return;
        }
        try {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            AirdropLogAppender appender = new AirdropLogAppender(this);
            appender.start();
            ctx.getConfiguration().getRootLogger().addAppender(appender, null, null);
            ctx.updateLoggers();
            this.airdropLogAppender = appender;
        } catch (RuntimeException e) {
            getLogger().warning("Airdrop announcements are disabled: could not attach to the console log: " + e);
        }
    }

    private void detachAirdropLogListener() {
        AirdropLogAppender appender = this.airdropLogAppender;
        if (appender == null) {
            return;
        }
        this.airdropLogAppender = null;
        try {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            ctx.getConfiguration().getRootLogger().removeAppender(appender.getName());
            ctx.updateLoggers();
        } catch (RuntimeException ignored) {
        }
        appender.stop();
    }

    /** Called from the logging thread: only hands the work over to the main thread. */
    private void onAirdropLog(int airdropId, String x, String y, String z) {
        try {
            Bukkit.getScheduler().runTask(this, () -> announceAirdrop(airdropId, x, y, z));
        } catch (RuntimeException ignored) {
            // plugin is disabling: nothing to announce
        }
    }

    /** Main thread. Sends "`Legendary` airdrop has spawned at X, Y, Z" to the announce channel. */
    private void announceAirdrop(int airdropId, String x, String y, String z) {
        if (this.shuttingDown || !isValidWebhookUrl(this.announceUrl)) {
            return;
        }
        String name = getConfig().getString("airdrop-names." + airdropId, "");
        if (name == null || name.isBlank()) {
            name = DEFAULT_AIRDROP_NAMES.getOrDefault(airdropId, ""); // old config without the section
        }
        name = UNSAFE_NAME_CHARS.matcher(name.trim()).replaceAll("");
        String where = " at " + Math.round(parseCoord(x)) + ", " + Math.round(parseCoord(y)) + ", " + Math.round(parseCoord(z));
        String text = name.isEmpty()
                ? "Airdrop #" + airdropId + " has spawned" + where
                : "`" + name + "` airdrop has spawned" + where;
        postAnnouncement(this.announceUrl, text, true);
    }

    private static double parseCoord(String value) {
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    /** Receives every console line and picks out the airdrop spawn messages. Runs on any thread. */
    private static final class AirdropLogAppender extends AbstractAppender {
        private final ServerActivityPlugin plugin;

        AirdropLogAppender(ServerActivityPlugin plugin) {
            super("ServerActivityAirdrop", null, null, true, Property.EMPTY_ARRAY);
            this.plugin = plugin;
        }

        @Override
        public void append(LogEvent event) {
            if (event == null || event.getMessage() == null || !plugin.isEnabled()) {
                return;
            }
            Matcher m = AIRDROP_SPAWN_LOG.matcher(event.getMessage().getFormattedMessage());
            if (m.find()) {
                try {
                    plugin.onAirdropLog(Integer.parseInt(m.group(1)), m.group(2), m.group(3), m.group(4));
                } catch (NumberFormatException ignored) {
                }
            }
        }
    }

    /**
     * Sends one announcement, fully async (never blocks the card-update worker thread).
     * It is re-sent once ONLY when Discord has certainly not posted it: HTTP 429, or the connection could
     * not be opened at all. A timeout after the request was sent is NOT retried, because the message may
     * already be posted and a retry would show it twice.
     */
    private void postAnnouncement(String url, String text, boolean allowRetry) {
        if (this.httpClient == null || !isValidWebhookUrl(url)) {
            return;
        }
        JsonObject allowedMentions = new JsonObject();
        allowedMentions.add("parse", new JsonArray()); // no mentions at all: nobody gets pinged

        JsonObject root = new JsonObject();
        root.addProperty("content", text);
        root.add("allowed_mentions", allowedMentions);

        HttpRequest req;
        try {
            req = request("POST", announceUri(url), root.toString(), ANNOUNCE_TIMEOUT);
        } catch (RuntimeException e) {
            getLogger().warning("Announcement request could not be built: " + e);
            return;
        }

        this.httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .whenComplete((resp, err) -> {
                    if (this.shuttingDown) {
                        return;
                    }
                    if (err != null) {
                        Throwable cause = unwrap(err);
                        if (allowRetry && requestNeverSent(cause)) {
                            getLogger().info("Announcement could not connect, retrying once: " + cause);
                            scheduleAnnounceRetry(url, text, 2000L);
                        } else {
                            getLogger().warning("Announcement request failed (not retried): " + cause);
                        }
                        return;
                    }
                    int code = resp.statusCode();
                    if (code >= 200 && code < 300) {
                        return;
                    }
                    if (code == 429 && allowRetry) {
                        long delay = announceRetryDelayMillis(resp);
                        getLogger().info("Announcement rate limited by Discord, retrying once in " + delay + " ms");
                        scheduleAnnounceRetry(url, text, delay);
                        return;
                    }
                    String body = resp.body() == null ? "" : resp.body();
                    getLogger().warning("Announcement failed: HTTP " + code + " "
                            + body.substring(0, Math.min(body.length(), 200)));
                });
    }

    private void scheduleAnnounceRetry(String url, String text, long delayMillis) {
        ScheduledThreadPoolExecutor w = this.worker;
        if (w == null || this.shuttingDown) {
            return;
        }
        try {
            w.schedule(() -> postAnnouncement(url, text, false), delayMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private static long announceRetryDelayMillis(HttpResponse<String> response) {
        try {
            String header = response.headers().firstValue("Retry-After").orElse("2");
            return Math.min(10_000L, Math.max(500L, (long) (Double.parseDouble(header.trim()) * 1000)));
        } catch (NumberFormatException e) {
            return 2000L;
        }
    }

    private static Throwable unwrap(Throwable err) {
        Throwable t = err;
        while (t instanceof CompletionException && t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    /** True when the request certainly never reached Discord, so sending it again cannot create a duplicate. */
    private static boolean requestNeverSent(Throwable t) {
        return t instanceof ConnectException
                || t instanceof HttpConnectTimeoutException
                || t instanceof UnknownHostException;
    }

    // ------------------------------------------------------------------ visibility

    private boolean isHidden(Player player, Collection<? extends Player> online) {
        // NOTE: serveractivity.hide must be declared with "default: false" in plugin.yml, otherwise OPs count as hidden.
        // With a permissions plugin, a wildcard (*) may still grant it: set serveractivity.hide to false for those players.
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
            sender.sendMessage("\u00a7aServer status cards update queued.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            loadSettings();
            applyWebhook(readWebhookFromConfig());
            schedulePeriodicTask();
            scheduleHeartbeat();
            sender.sendMessage("\u00a77Banners: online " + onOff(this.onlineBannerUrl)
                    + ", offline " + onOff(this.offlineBannerUrl) + ".");
            sender.sendMessage("\u00a77Server IP: " + (this.serverIp.isEmpty() ? "not set" : this.serverIp) + ".");
            sender.sendMessage("\u00a77Info card: " + (this.infoEnabled ? "on" : "off") + ".");
            sender.sendMessage("\u00a77Join announcements: " + (isValidWebhookUrl(this.announceUrl) ? "on" : "off") + ".");
            sender.sendMessage("\u00a77Airdrop announcements: the on/off switch is read on server start only.");
            if (isValidWebhookUrl(this.webhookUrl)) {
                tickStatus(true);
                sender.sendMessage("\u00a7aConfig reloaded, status cards update queued.");
            } else {
                sender.sendMessage("\u00a7eConfig reloaded, but webhook-url is empty or invalid. Updates are paused.");
            }
            return true;
        }

        if (args.length >= 1 && args[0].equalsIgnoreCase("ip")) {
            return handleIpCommand(sender, label, args);
        }

        if (args.length >= 1 && args[0].equalsIgnoreCase("ann")) {
            return handleAnnCommand(sender, label, args);
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("clear")) {
            getConfig().set("webhook-url", "");
            saveConfig();
            this.webhookUrl = "";
            this.latest = null;
            this.latestInfo = null;
            this.lastKey = null;
            this.lastInfoKey = null;
            this.dirtyStatus.set(false);
            this.dirtyInfo.set(false);
            resetMessagesAsync();
            sender.sendMessage("\u00a7eWebhook URL and message IDs cleared. Updates paused until /" + label + " load <webhook>.");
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
            sender.sendMessage("\u00a7aWebhook saved, status cards update queued.");
            return true;
        }

        sender.sendMessage("\u00a7eUsage: /" + label + " <update|reload|clear|ip <address|clear>|ann <webhook|clear>|load <webhook>>");
        return true;
    }

    /** /activity ann               -> show whether join announcements are on
     *  /activity ann <webhook>     -> save the announcement channel's webhook (console only, the URL contains a secret)
     *  /activity ann clear         -> turn announcements off and remove the webhook */
    private boolean handleAnnCommand(CommandSender sender, String label, String[] args) {
        if (args.length == 1) {
            sender.sendMessage(isValidWebhookUrl(this.announceUrl)
                    ? "\u00a7aJoin announcements: on."
                    : "\u00a7eJoin announcements: off. Set a channel from the console: /" + label + " ann <webhook>");
            return true;
        }
        if (args.length != 2) {
            sender.sendMessage("\u00a7eUsage: /" + label + " ann <webhook|clear>");
            return true;
        }

        String value = args[1].trim();
        if (value.equalsIgnoreCase("clear") || value.equalsIgnoreCase("off")) {
            getConfig().set("announce-webhook", "");
            saveConfig();
            this.announceUrl = "";
            clearPendingAnnouncements();
            sender.sendMessage("\u00a7eJoin announcements turned off, channel removed.");
            return true;
        }

        if (sender instanceof Player) {
            // The webhook URL contains a secret token; do not put it into chat/command logs.
            sender.sendMessage("\u00a7cFor security reasons run this command from the server console.");
            return true;
        }
        if (!isValidWebhookUrl(value)) {
            sender.sendMessage("\u00a7cInvalid URL. Expected a https://discord.com/api/webhooks/<id>/<token> URL.");
            return true;
        }
        getConfig().set("announce-webhook", value);
        saveConfig();
        this.announceUrl = value;
        sender.sendMessage("\u00a7aJoin announcements saved and turned on.");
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
            refreshCardsAfterIpChange();
            sender.sendMessage("\u00a7eServer IP removed from the status cards.");
            return true;
        }

        if (!isValidServerIp(value)) {
            sender.sendMessage("\u00a7cInvalid address. Use a host name or IPv4 address with an optional port, e.g. play.example.com or 1.2.3.4:25565");
            return true;
        }

        getConfig().set("server-ip", value);
        saveConfig();
        this.serverIp = value;
        refreshCardsAfterIpChange();
        sender.sendMessage("\u00a7aServer IP saved: \u00a7f" + value);
        return true;
    }

    private void refreshCardsAfterIpChange() {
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
            return List.of("update", "reload", "clear", "ip", "ann", "load").stream()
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
        if (args.length == 2 && args[0].equalsIgnoreCase("ann")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return List.of("clear", "<webhook>").stream()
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
            this.lastInfoKey = null;
            this.latest = null;
            this.latestInfo = null;
            resetMessagesAsync(); // message IDs belong to one webhook
        }
    }

    private String readWebhookFromConfig() {
        String value = getConfig().getString("webhook-url", "");
        return value == null ? "" : value.trim();
    }

    // ------------------------------------------------------------------ main thread: collect state

    private void tickStatus(boolean force) {
        if (this.shuttingDown || !isEnabled()) {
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

        // Peaks (and the midnight reset) are tracked even when no webhook is configured.
        updatePeak(names.size());
        pruneAnnounceState();

        if (!isValidWebhookUrl(this.webhookUrl)) {
            return;
        }

        boolean queued = false;

        Status status = new Status(true, Bukkit.getMaxPlayers(), names);
        String key = status.key();
        if (force || !key.equals(this.lastKey)) {
            this.lastKey = key;
            this.latest = status;
            this.dirtyStatus.set(true);
            queued = true;
        }

        if (this.infoEnabled) {
            // TPS changes constantly, so it is only stored here and sent with the next update/heartbeat.
            this.latestInfo = new Info(readTps(), this.peakToday, this.peakAllTime);
            String infoKey = this.peakToday + "|" + this.peakAllTime + "|" + this.serverIp + "|" + this.versionText + "|"
                    + this.showVersion + this.showPeak + this.showAllTimePeak + this.showPerformance;
            if (force || !infoKey.equals(this.lastInfoKey)) {
                this.lastInfoKey = infoKey;
                this.dirtyInfo.set(true);
                queued = true;
            }
        }

        if (queued) {
            scheduleFlush(0L);
        }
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
            // re-send the current state with a fresh "Updated" time (and fresh RAM / last known TPS)
            this.dirtyStatus.set(true);
            if (this.infoEnabled && this.latestInfo != null) {
                this.dirtyInfo.set(true);
            }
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
            boolean sendStatus = this.dirtyStatus.getAndSet(false);
            boolean sendInfo = this.dirtyInfo.getAndSet(false);
            if (!sendStatus && !sendInfo) {
                return;
            }

            long wait = this.notBefore - System.currentTimeMillis();
            if (wait > 0) {
                if (sendStatus) {
                    this.dirtyStatus.set(true);
                }
                if (sendInfo) {
                    this.dirtyInfo.set(true);
                }
                scheduleFlush(wait);
                return;
            }

            long retrySeconds = 0L;

            if (sendStatus) {
                Status status = this.latest;
                if (status != null) {
                    retrySeconds = deliverStatus(status, REQUEST_TIMEOUT, NO_DEADLINE);
                }
                if (retrySeconds > 0) {
                    this.dirtyStatus.set(true);
                }
            }

            if (sendInfo) {
                Info info = this.latestInfo;
                if (retrySeconds > 0) {
                    this.dirtyInfo.set(true); // do not hammer Discord right after a failure
                } else if (info != null && this.infoEnabled) {
                    retrySeconds = deliverInfo(info, true, REQUEST_TIMEOUT, NO_DEADLINE);
                    if (retrySeconds > 0) {
                        this.dirtyInfo.set(true);
                    }
                }
            }

            if (retrySeconds > 0) {
                this.notBefore = System.currentTimeMillis() + retrySeconds * 1000L;
                scheduleFlush(retrySeconds * 1000L);
            }
        } catch (Throwable t) {
            getLogger().log(Level.WARNING, "Unexpected error while updating the status cards", t);
        }
    }

    private long deliverStatus(Status status, Duration timeout, long deadlineMillis) {
        return send(Target.STATUS,
                () -> buildStatusJson(status),
                body -> dropRejectedBanner(status, body),
                timeout, deadlineMillis);
    }

    private long deliverInfo(Info info, boolean online, Duration timeout, long deadlineMillis) {
        return send(Target.INFO,
                () -> buildInfoJson(info, online),
                body -> false,
                timeout, deadlineMillis);
    }

    /**
     * Sends one card (PATCH the existing message, POST if there is none or it was deleted).
     * Blocking. Returns 0 on success (or when there is nothing to do), otherwise seconds to wait before retrying.
     * deadlineMillis (epoch millis) limits the total time; use NO_DEADLINE for normal updates.
     * retryOnBadRequest is asked once on HTTP 400; when it returns true the payload is rebuilt and sent again.
     */
    private long send(Target target, Supplier<String> jsonSupplier, Predicate<String> retryOnBadRequest,
                      Duration timeout, long deadlineMillis) {
        final String url = this.webhookUrl;
        if (this.httpClient == null || !isValidWebhookUrl(url)) {
            return 0L;
        }
        final String json = jsonSupplier.get();
        final String name = target == Target.STATUS ? "status" : "info";

        try {
            String id = getMessageId(target);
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
                if (code == 400 && retryOnBadRequest.test(patchResp.body())) {
                    return send(target, jsonSupplier, retryOnBadRequest, timeout, deadlineMillis);
                }
                if (code != 404) {
                    return failed("PATCH (" + name + ")", code, patchResp.body());
                }
                getLogger().info("The " + name + " message was not found anymore, creating a new one.");
                setMessageId(target, null);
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
                    setMessageId(target, newId);
                } else {
                    getLogger().warning("Discord accepted the " + name + " message but no message ID was found in the response.");
                }
                this.failures = 0;
                return 0L;
            }
            if (code == 429) {
                return rateLimited(postResp);
            }
            if (code == 400 && retryOnBadRequest.test(postResp.body())) {
                return send(target, jsonSupplier, retryOnBadRequest, timeout, deadlineMillis);
            }
            return failed("POST (" + name + ")", code, postResp.body());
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

    /** Announcements do not need Discord's response body, so no "wait=true": Discord answers right away. Keeps ?thread_id=... */
    private static URI announceUri(String webhookUrl) {
        String[] parts = splitUrl(webhookUrl);
        return URI.create(parts[1].isEmpty() ? parts[0] : parts[0] + "?" + parts[1]);
    }

    private String buildStatusJson(Status status) {
        long epochSec = Instant.now().getEpochSecond();
        String description;
        int color;
        final String bannerUrl = bannerFor(status);
        final String ip = this.serverIp;
        // With the info card enabled the IP lives there; otherwise it stays in the main card.
        final String ipLine = (ip.isEmpty() || this.infoEnabled) ? "" : "***Server IP:*** `" + ip + "`\n";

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

        return wrapEmbed(embed);
    }

    private String buildInfoJson(Info info, boolean online) {
        long epochSec = Instant.now().getEpochSecond();
        final String ip = this.serverIp;

        StringBuilder d = new StringBuilder();
        if (!ip.isEmpty()) {
            d.append("***Server IP:*** `").append(ip).append("`\n");
        }
        if (this.showVersion && !this.versionText.isEmpty()) {
            d.append("***Version:*** `").append(this.versionText).append("`\n");
        }
        if (this.showPeak) {
            d.append("***Peak today:*** `").append(playersText(info.peak)).append("`\n");
        }
        if (this.showAllTimePeak) {
            d.append("***All-time peak:*** `").append(playersText(info.allTimePeak)).append("`\n");
        }
        if (this.showPerformance) {
            if (online) {
                d.append("***TPS:*** `").append(formatTps(info.tps)).append("`  ")
                        .append("***RAM:*** `").append(formatRam()).append("`\n");
            } else {
                d.append("***TPS / RAM:*** unavailable while offline\n");
            }
        }
        d.append("*Updated:* <t:").append(epochSec).append(":R>");

        JsonObject embed = new JsonObject();
        embed.addProperty("title", "**Server Info**");
        embed.addProperty("description", d.toString());
        embed.addProperty("color", online ? COLOR_INFO : COLOR_INFO_OFFLINE);
        embed.addProperty("timestamp", Instant.ofEpochSecond(epochSec).toString());

        return wrapEmbed(embed);
    }

    private static String wrapEmbed(JsonObject embed) {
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

    // ------------------------------------------------------------------ message id persistence (own files, no config writes from other threads)

    private Path idFile(Target target) {
        return getDataFolder().toPath().resolve(target == Target.STATUS ? "message-id.txt" : "info-message-id.txt");
    }

    private String getMessageId(Target target) {
        return target == Target.STATUS ? this.statusMessageId : this.infoMessageId;
    }

    /** Updates the in-memory ID and the file (null = forget). Worker thread, or a shutdown thread after the worker stopped. */
    private void setMessageId(Target target, String id) {
        if (target == Target.STATUS) {
            this.statusMessageId = id;
        } else {
            this.infoMessageId = id;
        }
        if (id == null) {
            try {
                Files.deleteIfExists(idFile(target));
            } catch (IOException e) {
                getLogger().warning("Could not delete " + idFile(target).getFileName() + ": " + e);
            }
        } else {
            try {
                getDataFolder().mkdirs();
                Files.writeString(idFile(target), id, StandardCharsets.UTF_8);
            } catch (IOException e) {
                getLogger().warning("Could not save " + idFile(target).getFileName() + ": " + e);
            }
        }
    }

    private String loadMessageId(Target target) {
        String id = null;
        try {
            Path file = idFile(target);
            if (Files.isRegularFile(file)) {
                id = Files.readString(file, StandardCharsets.UTF_8).trim();
            }
        } catch (IOException e) {
            getLogger().warning("Could not read " + idFile(target).getFileName() + ": " + e);
        }
        if ((id == null || id.isEmpty()) && target == Target.STATUS) {
            id = getConfig().getString("last-message-id", ""); // legacy location
        }
        id = id == null ? "" : id.trim();
        return DIGITS.matcher(id).matches() ? id : null;
    }

    private void resetMessagesAsync() {
        ScheduledThreadPoolExecutor w = this.worker;
        if (w == null) {
            return;
        }
        try {
            w.execute(() -> {
                setMessageId(Target.STATUS, null);
                setMessageId(Target.INFO, null);
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    // ------------------------------------------------------------------ models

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

    private static final class Info {
        final double tps;      // NaN = unknown
        final int peak;        // peak today
        final int allTimePeak; // all-time record

        Info(double tps, int peak, int allTimePeak) {
            this.tps = tps;
            this.peak = peak;
            this.allTimePeak = allTimePeak;
        }
    }
}