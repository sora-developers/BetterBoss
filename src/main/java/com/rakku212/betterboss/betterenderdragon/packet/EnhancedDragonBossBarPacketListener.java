package com.rakku212.betterboss.betterenderdragon.packet;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLocaleChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import io.papermc.paper.adventure.PaperAdventure;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.protocol.game.ClientboundBossEventPacket;
import net.minecraft.world.BossEvent;

import com.rakku212.betterboss.betterenderdragon.manager.BetterEnderDragonCrystalManager;
import com.rakku212.util.packet.AdventureTranslatableKeys;
import com.rakku212.util.packet.BossBarPacketNms;
import com.rakku212.util.packet.CraftPlayerPackets;
import com.rakku212.util.packet.PlayerChannelHooks;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;

public final class EnhancedDragonBossBarPacketListener implements Listener {

    private static final String CHANNEL = "betterboss_dragon_bossbar";
    private static final String VANILLA_ENDER_DRAGON_NAME_KEY = "entity.minecraft.ender_dragon";
    private static final Component ENHANCED_DRAGON_BOSS_TITLE_JA = Component.text("強化されたエンダードラゴン");
    private static final Component ENHANCED_DRAGON_BOSS_TITLE_EN = Component.text("Enhanced Ender Dragon");

    private static final BossBar.Color SECOND_FORM_BOSS_BAR_COLOR = BossBar.Color.PURPLE;

    private record WorldSnapshot(boolean rewrite, float health, boolean secondForm) {
    }

    private record PlayerSnapshot(UUID worldId, boolean inEnd, boolean japanese) {
    }

    private final JavaPlugin plugin;
    private final BetterEnderDragonCrystalManager crystalManager;
    private final Map<UUID, UUID> endDragonBossBarIdByWorld = new ConcurrentHashMap<>();
    private final Map<UUID, BossEvent.BossBarOverlay> endDragonBossBarOverlayByWorld = new ConcurrentHashMap<>();
    private final Map<UUID, WorldSnapshot> worldSnapshots = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerSnapshot> playerSnapshots = new ConcurrentHashMap<>();
    private volatile boolean active;
    private @Nullable BukkitTask snapshotTask;

    public EnhancedDragonBossBarPacketListener(JavaPlugin plugin, BetterEnderDragonCrystalManager crystalManager) {
        this.plugin = plugin;
        this.crystalManager = crystalManager;
    }

    public void register() {
        active = true;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        refreshSnapshots();
        snapshotTask = Bukkit.getScheduler().runTaskTimer(plugin, this::refreshSnapshots, 1L, 1L);
        for (Player p : Bukkit.getOnlinePlayers()) {
            inject(p);
        }
    }

    public void unregister() {
        active = false;
        HandlerList.unregisterAll(this);
        if (snapshotTask != null) {
            snapshotTask.cancel();
            snapshotTask = null;
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            PlayerChannelHooks.remove(p, CHANNEL);
        }
        worldSnapshots.clear();
        playerSnapshots.clear();
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        updatePlayerSnapshot(event.getPlayer());
        inject(event.getPlayer());
    }

    @EventHandler
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        updatePlayerSnapshot(event.getPlayer());
    }

    @EventHandler
    public void onPlayerLocaleChange(PlayerLocaleChangeEvent event) {
        Player player = event.getPlayer();
        World world = player.getWorld();
        playerSnapshots.put(player.getUniqueId(), new PlayerSnapshot(
                world.getUID(),
                world.getEnvironment() == World.Environment.THE_END,
                isJapanese(event.locale())
        ));
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        PlayerChannelHooks.remove(event.getPlayer(), CHANNEL);
        playerSnapshots.remove(event.getPlayer().getUniqueId());
    }

    private void refreshSnapshots() {
        for (World world : Bukkit.getWorlds()) {
            if (world.getEnvironment() != World.Environment.THE_END) {
                continue;
            }
            UUID worldId = world.getUID();
            boolean rewrite = crystalManager.isEnhancedDragonFightWorld(worldId)
                    && !crystalManager.isEnhancedEnderDragonRespawnActive(world);
            if (!rewrite) {
                worldSnapshots.remove(worldId);
                continue;
            }
            boolean secondForm = crystalManager.isEnhancedDragonPhaseTransition(worldId)
                    || crystalManager.isEnhancedDragonPhase2(worldId);
            worldSnapshots.put(worldId, new WorldSnapshot(
                    true,
                    crystalManager.getCachedEnhancedDragonBossBarHealth(worldId),
                    secondForm
            ));
        }
        worldSnapshots.keySet().removeIf(id -> Bukkit.getWorld(id) == null);
        for (Player p : Bukkit.getOnlinePlayers()) {
            updatePlayerSnapshot(p);
        }
    }

    private void updatePlayerSnapshot(Player player) {
        World world = player.getWorld();
        playerSnapshots.put(player.getUniqueId(), new PlayerSnapshot(
                world.getUID(),
                world.getEnvironment() == World.Environment.THE_END,
                isJapanese(player.locale())
        ));
    }

    private static boolean isJapanese(@Nullable Locale locale) {
        return locale != null && "ja".equalsIgnoreCase(locale.getLanguage());
    }

    private void inject(Player player) {
        if (!(player instanceof CraftPlayer)) {
            return;
        }
        UUID playerId = player.getUniqueId();
        PlayerChannelHooks.addBeforePacketHandler(player, CHANNEL, new ChannelDuplexHandler() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                Object out = msg;
                if (active && msg instanceof ClientboundBossEventPacket boss) {
                    try {
                        out = transformOutgoing(playerId, boss);
                    } catch (Throwable t) {
                        out = msg;
                    }
                }
                super.write(ctx, out, promise);
            }
        });
    }

    public void clearEnderDragonBossBarId(UUID worldId) {
        if (worldId != null) {
            endDragonBossBarIdByWorld.remove(worldId);
            endDragonBossBarOverlayByWorld.remove(worldId);
        }
    }

    public void broadcastTransitionHealth(World world) {
        if (world == null || world.getEnvironment() != World.Environment.THE_END) {
            return;
        }
        UUID worldId = world.getUID();
        UUID barId = endDragonBossBarIdByWorld.get(worldId);
        if (barId == null) {
            return;
        }
        float h = crystalManager.getCachedEnhancedDragonBossBarHealth(worldId);
        if (h < 0f) {
            return;
        }
        ClientboundBossEventPacket packet = BossBarPacketNms.updateProgressPacket(barId, h);
        for (Player p : world.getPlayers()) {
            CraftPlayerPackets.send(p, packet);
        }
    }

    public void broadcastTransitionBossBarStyleEnter(World world) {
        broadcastBossBarStyle(world, SECOND_FORM_BOSS_BAR_COLOR);
    }

    private void broadcastBossBarStyle(World world, BossBar.Color color) {
        if (world == null || world.getEnvironment() != World.Environment.THE_END) {
            return;
        }
        UUID worldId = world.getUID();
        UUID barId = endDragonBossBarIdByWorld.get(worldId);
        if (barId == null) {
            return;
        }
        BossEvent.BossBarOverlay overlay = endDragonBossBarOverlayByWorld.getOrDefault(
                worldId,
                BossEvent.BossBarOverlay.PROGRESS
        );
        ClientboundBossEventPacket packet = BossBarPacketNms.updateStylePacket(barId, color, overlay);
        for (Player p : world.getPlayers()) {
            CraftPlayerPackets.send(p, packet);
        }
    }

    private ClientboundBossEventPacket transformOutgoing(UUID playerId, ClientboundBossEventPacket in) {
        PlayerSnapshot player = playerSnapshots.get(playerId);
        if (player == null || !player.inEnd()) {
            return in;
        }
        AtomicReference<ClientboundBossEventPacket> replaced = new AtomicReference<>();
        in.dispatch(new ClientboundBossEventPacket.Handler() {
            @Override
            public void add(
                    UUID id,
                    net.minecraft.network.chat.Component name,
                    float progress,
                    BossEvent.BossBarColor color,
                    BossEvent.BossBarOverlay overlay,
                    boolean darkenScreen,
                    boolean playMusic,
                    boolean createWorldFog
            ) {
                replaced.set(handleAdd(player, id, name, progress, color, overlay, darkenScreen, playMusic, createWorldFog));
            }

            @Override
            public void updateName(UUID id, net.minecraft.network.chat.Component name) {
                replaced.set(handleUpdateName(player, id, name));
            }

            @Override
            public void updateProgress(UUID id, float progress) {
                replaced.set(handleUpdateProgress(player, id));
            }

            @Override
            public void updateStyle(UUID id, BossEvent.BossBarColor color, BossEvent.BossBarOverlay overlay) {
                replaced.set(handleUpdateStyle(player, id, color, overlay));
            }
        });
        ClientboundBossEventPacket out = replaced.get();
        return out != null ? out : in;
    }

    private void cacheDragonBarIdIfVanillaTitle(
            PlayerSnapshot player,
            UUID barId,
            net.minecraft.network.chat.Component title,
            boolean alsoCacheOverlay,
            BossEvent.BossBarOverlay overlay
    ) {
        Component adventureTitle = PaperAdventure.asAdventure(title);
        if (!AdventureTranslatableKeys.matchesTranslatableKey(adventureTitle, VANILLA_ENDER_DRAGON_NAME_KEY)) {
            return;
        }
        endDragonBossBarIdByWorld.put(player.worldId(), barId);
        if (alsoCacheOverlay) {
            endDragonBossBarOverlayByWorld.put(player.worldId(), overlay);
        }
    }

    private net.minecraft.network.chat.Component enhancedTitle(PlayerSnapshot player) {
        return PaperAdventure.asVanilla(player.japanese() ? ENHANCED_DRAGON_BOSS_TITLE_JA : ENHANCED_DRAGON_BOSS_TITLE_EN);
    }

    private @Nullable ClientboundBossEventPacket handleAdd(
            PlayerSnapshot player,
            UUID barId,
            net.minecraft.network.chat.Component name,
            float progress,
            BossEvent.BossBarColor color,
            BossEvent.BossBarOverlay overlay,
            boolean darkenScreen,
            boolean playMusic,
            boolean createWorldFog
    ) {
        cacheDragonBarIdIfVanillaTitle(player, barId, name, true, overlay);
        WorldSnapshot world = rewriteSnapshot(player, barId);
        if (world == null) {
            return null;
        }
        float outProgress = world.health() >= 0f ? world.health() : progress;
        BossEvent.BossBarColor outColor = world.secondForm() ? BossEvent.BossBarColor.PURPLE : color;
        BossEvent event = new BossEvent(barId, enhancedTitle(player), outColor, overlay) {
        };
        event.setProgress(outProgress);
        event.setDarkenScreen(darkenScreen);
        event.setPlayBossMusic(playMusic);
        event.setCreateWorldFog(createWorldFog);
        return ClientboundBossEventPacket.createAddPacket(event);
    }

    private @Nullable ClientboundBossEventPacket handleUpdateName(
            PlayerSnapshot player,
            UUID barId,
            net.minecraft.network.chat.Component name
    ) {
        cacheDragonBarIdIfVanillaTitle(player, barId, name, false, BossEvent.BossBarOverlay.PROGRESS);
        if (rewriteSnapshot(player, barId) == null) {
            return null;
        }
        net.minecraft.network.chat.Component outName = enhancedTitle(player);
        BossEvent stub = new BossEvent(barId, outName, BossEvent.BossBarColor.PINK, BossEvent.BossBarOverlay.PROGRESS) {
        };
        stub.setName(outName);
        return ClientboundBossEventPacket.createUpdateNamePacket(stub);
    }

    private @Nullable ClientboundBossEventPacket handleUpdateProgress(PlayerSnapshot player, UUID barId) {
        WorldSnapshot world = rewriteSnapshot(player, barId);
        if (world == null || world.health() < 0f) {
            return null;
        }
        return BossBarPacketNms.updateProgressPacket(barId, world.health());
    }

    private @Nullable ClientboundBossEventPacket handleUpdateStyle(
            PlayerSnapshot player,
            UUID barId,
            BossEvent.BossBarColor color,
            BossEvent.BossBarOverlay overlay
    ) {
        WorldSnapshot world = rewriteSnapshot(player, barId);
        if (world == null) {
            return null;
        }
        BossEvent.BossBarColor outColor = world.secondForm() ? BossEvent.BossBarColor.PURPLE : color;
        BossEvent stub = new BossEvent(barId, net.minecraft.network.chat.Component.empty(), outColor, overlay) {
        };
        stub.setColor(outColor);
        stub.setOverlay(overlay);
        return ClientboundBossEventPacket.createUpdateStylePacket(stub);
    }

    private @Nullable WorldSnapshot rewriteSnapshot(PlayerSnapshot player, UUID barId) {
        WorldSnapshot world = worldSnapshots.get(player.worldId());
        if (world == null || !world.rewrite()) {
            return null;
        }
        UUID knownDragonBar = endDragonBossBarIdByWorld.get(player.worldId());
        return knownDragonBar != null && knownDragonBar.equals(barId) ? world : null;
    }
}
