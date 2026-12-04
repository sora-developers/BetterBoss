package com.rakku212.betterboss;

import com.rakku212.betterboss.betterenderdragon.BetterEnderDragonBootstrap;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.jspecify.annotations.Nullable;

import java.util.Set;

public final class Betterboss extends JavaPlugin {

    private static final Set<String> SUPPORTED_MINECRAFT_VERSIONS = Set.of("1.21.11");

    private @Nullable Runnable betterEnderDragonShutdown;

    @Override
    public void onEnable() {
        String version = Bukkit.getMinecraftVersion();
        if (!SUPPORTED_MINECRAFT_VERSIONS.contains(version)) {
            getLogger().severe("Unsupported Minecraft version " + version + ". Supported versions: " + SUPPORTED_MINECRAFT_VERSIONS);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        betterEnderDragonShutdown = BetterEnderDragonBootstrap.register(this);
    }

    @Override
    public void onDisable() {
        if (betterEnderDragonShutdown != null) {
            betterEnderDragonShutdown.run();
            betterEnderDragonShutdown = null;
        }
    }
}
