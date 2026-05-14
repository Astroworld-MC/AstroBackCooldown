package com.astroworld.backcooldown;

import com.earth2me.essentials.Essentials;
import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class AstroBackCooldown extends JavaPlugin implements Listener, CommandExecutor {
    private static final long PENDING_TIMEOUT_MS = 5000L;

    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, Long> pendingBacks = new ConcurrentHashMap<>();

    private boolean luckPermsAvailable;
    private net.luckperms.api.LuckPerms luckPerms;
    private Essentials essentials;
    private File dataFile;
    private YamlConfiguration dataConfig;

    // Config values
    private volatile Map<String, Long> groupCooldowns = Map.of();
    private volatile long defaultCooldownMillis = 2700_000L;
    private volatile String bypassPermission = "astrobackcooldown.bypass";
    private volatile String messageFormat = "&cYou can use /back again in {minutes} minutes and {seconds} seconds.";
    private volatile Set<String> commandAliases = Set.of("back", "essentials:back");

    @Override
    public void onEnable() {
        saveDefaultConfig();

        // Soft-depend: try to hook LuckPerms
        this.luckPermsAvailable = Bukkit.getPluginManager().getPlugin("LuckPerms") != null;
        if (this.luckPermsAvailable) {
            try {
                this.luckPerms = net.luckperms.api.LuckPermsProvider.get();
                getLogger().info("Hooked into LuckPerms for group-based cooldowns.");
            } catch (IllegalStateException e) {
                this.luckPermsAvailable = false;
                getLogger().warning("LuckPerms found but not ready. Using default cooldown for all players.");
            }
        } else {
            getLogger().info("LuckPerms not found. Using default cooldown for all players.");
        }

        this.essentials = (Essentials) getServer().getPluginManager().getPlugin("Essentials");
        this.dataFile = new File(getDataFolder(), "cooldowns.yml");

        loadRuntimeConfig();
        loadCooldowns();

        getServer().getPluginManager().registerEvents(this, this);

        if (getCommand("backcooldown") != null) {
            getCommand("backcooldown").setExecutor(this);
        }
    }

    @Override
    public void onDisable() {
        saveCooldowns();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("astrobackcooldown.admin")) {
                sender.sendMessage(color("&cYou do not have permission to reload AstroBackCooldown."));
                return true;
            }

            reloadConfig();
            loadRuntimeConfig();
            sender.sendMessage(color("&aAstroBackCooldown config reloaded."));
            return true;
        }

        sender.sendMessage(color("&cUsage: /backcooldown reload"));
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBackCommand(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        String message = event.getMessage();
        if (message.length() < 2 || message.charAt(0) != '/') {
            return;
        }

        String body = message.substring(1);
        String[] parts = body.split(" ", 2);
        String cmdLabel = parts[0].toLowerCase(Locale.ROOT);
        if (!this.commandAliases.contains(cmdLabel)) {
            return;
        }

        // Bypass permission check
        if (player.hasPermission(this.bypassPermission)) {
            return;
        }

        UUID uuid = player.getUniqueId();
        if (this.pendingBacks.containsKey(uuid)) {
            return;
        }

        long cooldownMillis = resolveCooldownMillis(player);
        if (cooldownMillis <= 0L) {
            return;
        }

        long now = System.currentTimeMillis();
        long availableAt = this.cooldowns.getOrDefault(uuid, 0L);
        if (availableAt > now) {
            event.setCancelled(true);
            long remainingSeconds = (availableAt - now + 999L) / 1000L;
            long minutes = remainingSeconds / 60L;
            long seconds = remainingSeconds % 60L;
            String msg = this.messageFormat
                    .replace("{minutes}", String.valueOf(minutes))
                    .replace("{seconds}", String.valueOf(seconds));
            player.sendMessage(color(msg));
            return;
        }

        event.setCancelled(true);
        this.pendingBacks.put(uuid, now);

        String dispatched = parts.length > 1 ? "essentials:back " + parts[1] : "essentials:back";
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                Bukkit.dispatchCommand(player, dispatched);
            } finally {
                Bukkit.getScheduler().runTaskLater(this, () -> expirePending(uuid), 100L);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        Long requestedAt = this.pendingBacks.get(uuid);
        if (requestedAt == null) {
            return;
        }

        if (System.currentTimeMillis() - requestedAt > PENDING_TIMEOUT_MS) {
            this.pendingBacks.remove(uuid);
            return;
        }

        long cooldownMillis = resolveCooldownMillis(event.getPlayer());
        this.pendingBacks.remove(uuid);
        if (cooldownMillis <= 0L) {
            this.cooldowns.remove(uuid);
            return;
        }

        this.cooldowns.put(uuid, System.currentTimeMillis() + cooldownMillis);
        saveCooldowns();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        expirePending(event.getPlayer().getUniqueId());
    }

    private void expirePending(UUID uuid) {
        Long requestedAt = this.pendingBacks.get(uuid);
        if (requestedAt == null) {
            return;
        }
        if (System.currentTimeMillis() - requestedAt >= PENDING_TIMEOUT_MS) {
            this.pendingBacks.remove(uuid);
        }
    }

    private long resolveCooldownMillis(Player player) {
        if (!this.luckPermsAvailable || this.luckPerms == null) {
            return this.defaultCooldownMillis;
        }

        String primaryGroup;
        try {
            primaryGroup = this.luckPerms.getPlayerAdapter(Player.class)
                    .getUser(player).getPrimaryGroup();
        } catch (Exception e) {
            return this.defaultCooldownMillis;
        }

        String normalized = primaryGroup.toLowerCase(Locale.ROOT);
        Long groupValue = this.groupCooldowns.get(normalized);
        if (groupValue != null) {
            return groupValue;
        }

        return this.defaultCooldownMillis;
    }

    private void loadRuntimeConfig() {
        // Load group cooldowns from config
        Map<String, Long> loaded = new LinkedHashMap<>();
        ConfigurationSection section = getConfig().getConfigurationSection("cooldowns");
        long defaultSeconds = 2700L;
        if (section != null) {
            for (String group : section.getKeys(false)) {
                long seconds = section.getLong(group, 2700L);
                if ("default".equalsIgnoreCase(group)) {
                    defaultSeconds = seconds;
                } else {
                    loaded.put(group.toLowerCase(Locale.ROOT), seconds * 1000L);
                }
            }
        }
        this.defaultCooldownMillis = defaultSeconds * 1000L;
        this.groupCooldowns = Map.copyOf(loaded);

        this.bypassPermission = getConfig().getString("bypass-permission", "astrobackcooldown.bypass");
        this.messageFormat = getConfig().getString("message-format",
                "&cYou can use /back again in {minutes} minutes and {seconds} seconds.");

        List<String> aliases = getConfig().getStringList("command-aliases");
        if (aliases.isEmpty()) {
            this.commandAliases = Set.of("back", "essentials:back");
        } else {
            Set<String> set = new HashSet<>();
            for (String alias : aliases) {
                set.add(alias.toLowerCase(Locale.ROOT));
            }
            this.commandAliases = Set.copyOf(set);
        }

        getLogger().info("Loaded " + this.groupCooldowns.size() + " group cooldown(s). Default: "
                + (this.defaultCooldownMillis / 1000L) + "s.");
    }

    private void loadCooldowns() {
        if (!getDataFolder().exists() && !getDataFolder().mkdirs()) {
            throw new IllegalStateException("Failed to create plugin data folder");
        }

        this.dataConfig = YamlConfiguration.loadConfiguration(this.dataFile);
        if (!this.dataConfig.isConfigurationSection("cooldowns")) {
            return;
        }

        for (String key : this.dataConfig.getConfigurationSection("cooldowns").getKeys(false)) {
            try {
                long value = this.dataConfig.getLong("cooldowns." + key, 0L);
                if (value > 0L) {
                    this.cooldowns.put(UUID.fromString(key), value);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void saveCooldowns() {
        if (this.dataConfig == null) {
            return;
        }

        this.dataConfig.set("cooldowns", null);
        for (Map.Entry<UUID, Long> entry : this.cooldowns.entrySet()) {
            this.dataConfig.set("cooldowns." + entry.getKey(), entry.getValue());
        }

        try {
            this.dataConfig.save(this.dataFile);
        } catch (IOException exception) {
            getLogger().severe("Failed to save cooldowns.yml: " + exception.getMessage());
        }
    }

    private String color(String input) {
        return ChatColor.translateAlternateColorCodes('&', input);
    }
}
