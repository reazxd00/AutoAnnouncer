package com.reazxd.autoannouncer;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ConcurrentHashMap;

public final class AutoAnnouncer extends JavaPlugin {
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final Set<UUID> toggledOff = ConcurrentHashMap.newKeySet();
    private BukkitTask announcementTask;
    private List<String> announcementIds = new ArrayList<>();
    private int sequentialIndex = 0;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        registerCommands();
        reloadAnnouncementState();
        getLogger().info("AutoAnnouncer enabled.");
    }

    @Override
    public void onDisable() {
        stopScheduler();
        toggledOff.clear();
    }

    private void registerCommands() {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var commands = event.registrar();

            commands.register(Commands.literal("announcer")
                .then(Commands.literal("reload").executes(context -> {
                    CommandSender sender = context.getSource().getSender();
                    if (!sender.hasPermission("announcer.admin")) {
                        sendMessage(sender, getConfig().getString("messages.no-permission"));
                        return Command.SINGLE_SUCCESS;
                    }
                    reloadConfig();
                    if (getConfig().getBoolean("settings.reset-on-reload", false)) {
                        toggledOff.clear();
                    }
                    reloadAnnouncementState();
                    sendMessage(sender, getConfig().getString("messages.reloaded"));
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("toggle").executes(context -> {
                    CommandSender sender = context.getSource().getSender();
                    if (!(sender instanceof Player player)) {
                        sender.sendMessage("Only players can use this command.");
                        return Command.SINGLE_SUCCESS;
                    }
                    if (!player.hasPermission("announcer.toggle")
                            || !getConfig().getBoolean("settings.allow-player-toggle", true)) {
                        sendMessage(player, getConfig().getString("messages.no-permission"));
                        return Command.SINGLE_SUCCESS;
                    }
                    if (toggledOff.remove(player.getUniqueId())) {
                        sendMessage(player, getConfig().getString("messages.toggle-on"));
                    } else {
                        toggledOff.add(player.getUniqueId());
                        sendMessage(player, getConfig().getString("messages.toggle-off"));
                    }
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("send")
                    .then(Commands.argument("id", StringArgumentType.word()).executes(context -> {
                        CommandSender sender = context.getSource().getSender();
                        if (!sender.hasPermission("announcer.admin")) {
                            sendMessage(sender, getConfig().getString("messages.no-permission"));
                            return Command.SINGLE_SUCCESS;
                        }
                        String id = StringArgumentType.getString(context, "id");
                        if (!isAnnouncement(id)) {
                            sendMessage(sender, replace(getConfig().getString("messages.invalid-id", "<red>Unknown ID: <id>"), "<id>", id));
                            return Command.SINGLE_SUCCESS;
                        }
                        broadcastAnnouncement(id, true);
                        return Command.SINGLE_SUCCESS;
                    }))
                )
                .build(),
                "Manage automatic server announcements"
            );

            commands.register(Commands.literal("broadcast")
                .then(Commands.argument("message", StringArgumentType.greedyString()).executes(context -> {
                    CommandSender sender = context.getSource().getSender();
                    if (!sender.hasPermission("announcer.admin")) {
                        sendMessage(sender, getConfig().getString("messages.no-permission"));
                        return Command.SINGLE_SUCCESS;
                    }
                    sendManualBroadcast(StringArgumentType.getString(context, "message"));
                    sendMessage(sender, getConfig().getString("messages.broadcast-sent"));
                    return Command.SINGLE_SUCCESS;
                }))
                .build(),
                "Send a formatted manual broadcast"
            );
        });
    }

    private void reloadAnnouncementState() {
        announcementIds.clear();
        ConfigurationSection section = getConfig().getConfigurationSection("announcements");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                if (section.getBoolean(id + ".enabled", true)) {
                    announcementIds.add(id);
                }
            }
        }
        sequentialIndex = 0;
        restartScheduler();
    }

    private boolean isAnnouncement(String id) {
        ConfigurationSection section = getConfig().getConfigurationSection("announcements");
        return section != null && section.isConfigurationSection(id);
    }

    private void restartScheduler() {
        stopScheduler();
        if (!getConfig().getBoolean("settings.enabled", true) || announcementIds.isEmpty()) {
            return;
        }
        long intervalSeconds = Math.max(1L, getConfig().getLong("settings.interval", 60L));
        announcementTask = Bukkit.getScheduler().runTaskTimer(
            this, this::runScheduledAnnouncement, intervalSeconds * 20L, intervalSeconds * 20L
        );
    }

    private void stopScheduler() {
        if (announcementTask != null) {
            announcementTask.cancel();
            announcementTask = null;
        }
    }

    private void runScheduledAnnouncement() {
        if (announcementIds.isEmpty()) return;

        String order = getConfig().getString("settings.order", "SEQUENTIAL").toUpperCase(Locale.ROOT);
        String id;
        if ("RANDOM".equals(order)) {
            id = announcementIds.get(ThreadLocalRandom.current().nextInt(announcementIds.size()));
        } else {
            if (sequentialIndex >= announcementIds.size()) sequentialIndex = 0;
            id = announcementIds.get(sequentialIndex++);
        }
        broadcastAnnouncement(id, false);
    }

    private void broadcastAnnouncement(String id, boolean manualTrigger) {
        ConfigurationSection section = getConfig().getConfigurationSection("announcements." + id);
        if (section == null || !section.getBoolean("enabled", true)) return;

        int minimumPlayers = Math.max(0, getConfig().getInt("settings.min-players", 0));
        if (!manualTrigger && Bukkit.getOnlinePlayers().size() < minimumPlayers) return;

        List<String> allowedWorlds = section.getStringList("worlds");
        List<String> disabledWorlds = getConfig().getStringList("settings.disabled-worlds");
        String requiredPermission = section.getString("permission", "");

        for (Player player : Bukkit.getOnlinePlayers()) {
            if (toggledOff.contains(player.getUniqueId())) continue;
            if (!player.hasPermission(getConfig().getString("settings.bypass-permission", "announcer.bypass"))
                    && disabledWorlds.contains(player.getWorld().getName())) continue;
            if (!allowedWorlds.isEmpty() && !allowedWorlds.contains(player.getWorld().getName())) continue;
            if (!requiredPermission.isBlank() && !player.hasPermission(requiredPermission)) continue;

            if (section.getBoolean("border", true)) {
                sendMessage(player, getConfig().getString("borders.header", ""));
            }

            String prefix = getConfig().getString("settings.prefix", "");
            for (String line : section.getStringList("chat")) {
                sendMessage(player, prefix + line);
            }

            String actionbar = section.getString("actionbar", "");
            if (actionbar != null && !actionbar.isBlank()) {
                player.sendActionBar(parse(actionbar, player));
            }

            sendConfiguredTitle(player, section, "title");
            playConfiguredSound(player, section.getConfigurationSection("sound"), "default-sound");

            if (section.getBoolean("border", true)) {
                sendMessage(player, getConfig().getString("borders.footer", ""));
            }
        }

        if (getConfig().getBoolean("settings.log-to-console", true)) {
            getLogger().info("Announcement sent: " + id);
        }
    }

    private void sendManualBroadcast(String message) {
        String format = getConfig().getString("manual-broadcast.format", "<message>");
        format = format.replace("<prefix>", getConfig().getString("settings.prefix", ""));
        format = replace(format, "<message>", message);

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.sendMessage(parse(format, player));
            ConfigurationSection titleSection = getConfig().getConfigurationSection("manual-broadcast.title");
            if (titleSection != null) {
                sendTitleFromSection(player, titleSection, message);
            }
            playConfiguredSound(player,
                getConfig().getConfigurationSection("manual-broadcast.sound"), null);
        }

        if (getConfig().getBoolean("settings.log-to-console", true)) {
            getLogger().info(PlainTextComponentSerializer.plainText().serialize(parse(format, null)));
        }
    }

    private void sendConfiguredTitle(Player player, ConfigurationSection parent, String path) {
        ConfigurationSection title = parent.getConfigurationSection(path);
        if (title != null) sendTitleFromSection(player, title, "");
    }

    private void sendTitleFromSection(Player player, ConfigurationSection section, String message) {
        String titleText = section.getString("title", "");
        String subtitleText = section.getString("subtitle", "");
        if ((titleText == null || titleText.isBlank())
                && (subtitleText == null || subtitleText.isBlank())) return;

        titleText = replace(titleText == null ? "" : titleText, "<message>", message);
        subtitleText = replace(subtitleText == null ? "" : subtitleText, "<message>", message);

        int fadeIn = Math.max(0, section.getInt("fade-in", 10));
        int stay = Math.max(0, section.getInt("stay", 50));
        int fadeOut = Math.max(0, section.getInt("fade-out", 10));
        Title.Times times = Title.Times.times(
            Duration.ofMillis(fadeIn * 50L),
            Duration.ofMillis(stay * 50L),
            Duration.ofMillis(fadeOut * 50L)
        );
        player.showTitle(Title.title(parse(titleText, player), parse(subtitleText, player), times));
    }

    private void playConfiguredSound(Player player, ConfigurationSection override, String fallbackPath) {
        ConfigurationSection soundSection = override;
        if (soundSection == null && fallbackPath != null) {
            soundSection = getConfig().getConfigurationSection(fallbackPath);
        }
        if (soundSection == null) return;

        String keyText = soundSection.getString("key", "");
        NamespacedKey key = NamespacedKey.fromString(keyText);
        if (key == null) return;
        Sound sound = Registry.SOUNDS.get(key);
        if (sound == null) {
            getLogger().warning("Unknown sound key: " + keyText);
            return;
        }
        float volume = (float) soundSection.getDouble("volume", 1.0);
        float pitch = (float) soundSection.getDouble("pitch", 1.0);
        player.playSound(player.getLocation(), sound, volume, pitch);
    }

    private void sendMessage(CommandSender recipient, String message) {
        if (message == null || message.isBlank()) return;
        recipient.sendMessage(parse(message, recipient instanceof Player player ? player : null));
    }

    private Component parse(String input, Player player) {
        String processed = input == null ? "" : input;
        if (player != null && getConfig().getBoolean("settings.use-placeholder-api", true)) {
            processed = applyPlaceholderApi(player, processed);
        }
        if (player != null) {
            processed = processed.replace("<player>", player.getName())
                .replace("<world>", player.getWorld().getName());
        }
        return miniMessage.deserialize(processed);
    }

    private String applyPlaceholderApi(Player player, String input) {
        Plugin placeholderPlugin = Bukkit.getPluginManager().getPlugin("PlaceholderAPI");
        if (placeholderPlugin == null || !placeholderPlugin.isEnabled()) return input;

        try {
            Class<?> apiClass = Class.forName(
                "me.clip.placeholderapi.PlaceholderAPI", true, placeholderPlugin.getClass().getClassLoader()
            );
            Method method = apiClass.getMethod("setPlaceholders", OfflinePlayer.class, String.class);
            Object result = method.invoke(null, player, input);
            return result instanceof String value ? value : input;
        } catch (ReflectiveOperationException | LinkageError exception) {
            getLogger().warning("PlaceholderAPI was detected but could not be used: " + exception.getMessage());
            return input;
        }
    }

    private String replace(String input, String token, String value) {
        return input == null ? "" : input.replace(token, value == null ? "" : value);
    }
}
