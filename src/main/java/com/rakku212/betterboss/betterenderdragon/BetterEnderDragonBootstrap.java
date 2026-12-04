package com.rakku212.betterboss.betterenderdragon;

import org.bukkit.plugin.java.JavaPlugin;

import com.rakku212.betterboss.betterenderdragon.listener.BetterEnderDragonCrystalListener;
import com.rakku212.betterboss.betterenderdragon.listener.EnhancedEndCrystalCraftListener;
import com.rakku212.betterboss.betterenderdragon.listener.EnhancedEnderDragonCombatListener;
import com.rakku212.betterboss.betterenderdragon.manager.BetterEnderDragonCrystalManager;
import com.rakku212.betterboss.betterenderdragon.packet.EnhancedDragonBossBarPacketListener;
import com.rakku212.betterboss.betterenderdragon.packet.EnhancedDragonCrystalBeamAttackCoordinator;
import com.rakku212.betterboss.betterenderdragon.packet.EnhancedDragonCryingObsidianPillarCoordinator;
import com.rakku212.betterboss.betterenderdragon.packet.EnhancedDragonFakeEndermiteCoordinator;
import com.rakku212.betterboss.betterenderdragon.persistence.EnhancedDragonFightWorldStore;
import com.rakku212.betterboss.betterenderdragon.recipe.EnhancedEndCrystalRecipeRegistrar;

import java.util.ArrayDeque;
import java.util.Deque;

public final class BetterEnderDragonBootstrap {

    public static Runnable register(JavaPlugin plugin) {
        Deque<Runnable> cleanups = new ArrayDeque<>();
        Runnable shutdown = () -> {
            while (!cleanups.isEmpty()) {
                try {
                    cleanups.pop().run();
                } catch (RuntimeException e) {
                    plugin.getLogger().warning("Shutdown step failed: " + e);
                }
            }
        };
        try {
            EnhancedDragonFightWorldStore worldStore = new EnhancedDragonFightWorldStore(plugin);
            cleanups.push(worldStore::shutdown);
            BetterEnderDragonCrystalManager crystalManager = new BetterEnderDragonCrystalManager(plugin, worldStore);

            var pm = plugin.getServer().getPluginManager();
            pm.registerEvents(new BetterEnderDragonCrystalListener(crystalManager), plugin);
            pm.registerEvents(new EnhancedEnderDragonCombatListener(plugin, crystalManager), plugin);
            pm.registerEvents(new EnhancedEndCrystalCraftListener(plugin), plugin);

            EnhancedEndCrystalRecipeRegistrar.register(plugin);

            EnhancedDragonBossBarPacketListener bossBarListener = new EnhancedDragonBossBarPacketListener(plugin, crystalManager);
            cleanups.push(bossBarListener::unregister);
            bossBarListener.register();
            crystalManager.attachBossBarPacketListener(bossBarListener);

            EnhancedDragonCrystalBeamAttackCoordinator.register(plugin, crystalManager);
            EnhancedDragonCryingObsidianPillarCoordinator.register(
                    plugin,
                    crystalManager::isEnhancedDragonFightWorld,
                    crystalManager::isPlayerPlaced
            );
            EnhancedDragonFakeEndermiteCoordinator endermiteCoordinator =
                    new EnhancedDragonFakeEndermiteCoordinator(plugin, crystalManager);
            cleanups.push(endermiteCoordinator::unregister);
            endermiteCoordinator.register();
        } catch (RuntimeException | LinkageError e) {
            shutdown.run();
            throw e;
        }
        return shutdown;
    }
}
