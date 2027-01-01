/*
 * WorldGuard, a suite of tools for Minecraft
 * Copyright (C) sk89q <http://www.sk89q.com>
 * Copyright (C) WorldGuard team and contributors
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU Lesser General Public License as published by the
 * Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License
 * for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package com.sk89q.worldguard.session;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.sk89q.worldedit.util.Location;
import com.sk89q.worldedit.util.formatting.text.TextComponent;
import com.sk89q.worldedit.util.formatting.text.format.TextColor;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.config.ConfigurationManager;
import com.sk89q.worldguard.config.WorldConfiguration;
import com.sk89q.worldguard.domains.DefaultDomain;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.flags.StateFlag.State;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.sk89q.worldguard.protection.regions.RegionContainer;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import com.sk89q.worldguard.session.handler.Handler;
import com.sk89q.worldguard.util.Locations;

import javax.annotation.Nullable;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import static com.google.common.base.Preconditions.checkNotNull;

/**
 * Keeps session information on a player.
 */
public class Session {

    private static final ConcurrentHashMap<Class<?>, Boolean> CUSTOM_TEST_MOVE_TO_CACHE = new ConcurrentHashMap<>();

    private final SessionManager manager;
    private boolean disableBypass;
    private final HashMap<Class<?>, Handler> handlers = Maps.newLinkedHashMap();
    private Location lastValid;
    private Set<ProtectedRegion> lastRegionSet;
    private final AtomicBoolean needRefresh = new AtomicBoolean(false);
    private boolean initializing;
    private volatile boolean initialized;
    private boolean hasCustomTestMoveTo;

    // Fast-path state for intra-world movement inside a verified global-only world (0 spatial regions).
    // Only armed after a full capture-first dynamic probe confirms 0 handlers queried a set __global__ flag.
    @Nullable
    private volatile RegionManager fastGlobalManager;
    @Nullable
    private World fastGlobalWorld;
    @Nullable
    private String fastGlobalWorldName;
    @Nullable
    private ConfigurationManager fastGlobalConfigManager;
    private long fastGlobalConfigVersion;
    @Nullable
    private WorldConfiguration fastGlobalWorldConfig;
    private long fastGlobalStructureVersion;
    @Nullable
    private ProtectedRegion fastGlobalRegion;
    private long fastGlobalRegionVersion;
    private long fastGlobalDomainVersion;
    private double fastX;
    private double fastY;
    private double fastZ;
    private float fastYaw;
    private float fastPitch;
    private boolean hasDeferredLastValid;

    private static boolean overridesTestMoveTo(Class<?> handlerClass) {
        return CUSTOM_TEST_MOVE_TO_CACHE.computeIfAbsent(handlerClass, cls -> {
            try {
                Method method = cls.getMethod(
                        "testMoveTo",
                        LocalPlayer.class,
                        Location.class,
                        Location.class,
                        ApplicableRegionSet.class,
                        MoveType.class
                );
                return method.getDeclaringClass() != Handler.class;
            } catch (NoSuchMethodException e) {
                return true;
            }
        });
    }

    /**
     * Create a new session.
     *
     * @param manager The session manager
     */
    public Session(SessionManager manager) {
        checkNotNull(manager, "manager");
        this.manager = manager;
    }

    /**
     * Register a new handler.
     *
     * @param handler A new handler
     */
    public void register(Handler handler) {
        handlers.put(handler.getClass(), handler);
        if (overridesTestMoveTo(handler.getClass())) {
            hasCustomTestMoveTo = true;
        }
        if (initialized) {
            invalidateFastGlobal();
        } else {
            this.fastGlobalManager = null;
        }
    }

    /**
     * Get the session manager.
     *
     * @return The session manager
     */
    public SessionManager getManager() {
        return manager;
    }

    /**
     * Get a handler by class, if has been registered.
     *
     * @param type The type of handler
     * @param <T> The type of handler
     * @return A handler instance, otherwise null
     */
    @Nullable
    @SuppressWarnings("unchecked")
    public <T extends Handler> T getHandler(Class<T> type) {
        return (T) handlers.get(type);
    }

    public boolean isInitialized() {
        return initialized;
    }

    private void invalidateFastGlobal() {
        this.fastGlobalManager = null;
        this.needRefresh.set(true);
    }

    private void materializeLastValid() {
        if (hasDeferredLastValid && fastGlobalWorld != null) {
            lastValid = new Location(fastGlobalWorld, fastX, fastY, fastZ, fastYaw, fastPitch);
            hasDeferredLastValid = false;
        }
    }

    private void clearFastGlobalState() {
        materializeLastValid();
        fastGlobalManager = null;
        fastGlobalWorld = null;
        fastGlobalWorldName = null;
        fastGlobalConfigManager = null;
        fastGlobalWorldConfig = null;
        fastGlobalRegion = null;
    }

    /**
     * Zero-allocation fast path for same-world block steps inside a verified global-only world
     * (0 spatial regions, no move-queried flags set on {@code __global__}, no custom {@code testMoveTo} handlers).
     *
     * @return {@code true} if the move is guaranteed allowed with no handler side effects; {@code false} to run full {@link #testMoveTo}
     */
    public boolean tryFastGlobalMove(String worldName, double x, double y, double z, float yaw, float pitch) {
        if (!initialized || hasCustomTestMoveTo || needRefresh.get()) {
            return false;
        }
        RegionManager mgr = this.fastGlobalManager;
        if (mgr == null) {
            return false;
        }
        if (!worldName.equals(this.fastGlobalWorldName)) {
            clearFastGlobalState();
            return false;
        }
        ConfigurationManager cfgMgr = this.fastGlobalConfigManager;
        WorldConfiguration wcfg = this.fastGlobalWorldConfig;
        if (cfgMgr == null || cfgMgr.getConfigVersion() != this.fastGlobalConfigVersion
                || wcfg == null || !wcfg.useRegions) {
            clearFastGlobalState();
            return false;
        }
        if (mgr.getGlobalOnlyResultSet() == null || mgr.getStructureVersion() != this.fastGlobalStructureVersion) {
            clearFastGlobalState();
            return false;
        }
        ProtectedRegion global = mgr.getCachedGlobalRegion();
        if (global != this.fastGlobalRegion) {
            clearFastGlobalState();
            return false;
        }
        if (global != null && global.getMutationVersion() != this.fastGlobalRegionVersion) {
            clearFastGlobalState();
            return false;
        }
        if (DefaultDomain.getGlobalMutationVersion() != this.fastGlobalDomainVersion) {
            clearFastGlobalState();
            return false;
        }
        this.fastX = x;
        this.fastY = y;
        this.fastZ = z;
        this.fastYaw = yaw;
        this.fastPitch = pitch;
        this.hasDeferredLastValid = true;
        return true;
    }

    /**
     * Initialize the session.
     *
     * @param player The player
     */
    public void initialize(LocalPlayer player) {
        clearFastGlobalState();
        RegionQuery query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
        Location location = player.getLocation();
        ApplicableRegionSet set = query.getApplicableRegions(location);

        lastValid = location;
        lastRegionSet = set.getRegions();
        ConfigurationManager cfg = WorldGuard.getInstance().getPlatform().getGlobalStateManager();
        disableBypass = cfg.disableDefaultBypass;
        if (cfg.announceBypassStatus && player.hasPermission("worldguard.region.toggle-bypass")) {
            player.printInfo(TextComponent.of(
                    "You are " + (disableBypass ? "not " : "") + "bypassing region protection. " +
                    "You can toggle this with /rg bypass", TextColor.DARK_PURPLE));
        }


        for (Handler handler : handlers.values()) {
            handler.initialize(player, location, set);
        }
    }

    synchronized void ensureInitialized(LocalPlayer player, BiConsumer<Session, LocalPlayer> initializer) {
        if (initialized || initializing) {
            return;
        }
        initializing = true;
        try {
            initializer.accept(this, player);
            initialized = true;
        } finally {
            initializing = false;
        }
    }

    /**
     * Uninitialize the session.
     *
     * @param player The player
     */
    public void uninitialize(LocalPlayer player) {
        clearFastGlobalState();
        RegionQuery query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
        Location location = player.getLocation();
        ApplicableRegionSet set = query.getApplicableRegions(location);

        for (Handler handler : handlers.values()) {
            handler.uninitialize(player, location, set);
        }
    }

    /**
     * Tick the session.
     *
     * @param player The player
     */
    public void tick(LocalPlayer player) {
        RegionQuery query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
        Location location = player.getLocation();
        ApplicableRegionSet set = query.getApplicableRegions(location);

        for (Handler handler : handlers.values()) {
            handler.tick(player, set);
        }
    }

    /**
     * Restore handler-managed state and then re-initialize the session.
     *
     * @param player The player
     */
    public void resetState(LocalPlayer player) {
        clearFastGlobalState();
        uninitialize(player);
        initialize(player);
        needRefresh.set(true);
    }

    /**
     * Test whether the session has invincibility enabled.
     *
     * @return Whether invincibility is enabled
     */
    public boolean isInvincible(LocalPlayer player) {
        boolean invincible = false;

        for (Handler handler : handlers.values()) {
            State state = handler.getInvincibility(player);
            if (state != null) {
                switch (state) {
                    case DENY: return false;
                    case ALLOW: invincible = true;
                }
            }
        }

        return invincible;
    }

    /**
     * Test movement to the given location.
     *
     * @param player The player
     * @param to The new location
     * @param moveType The type of move
     * @return The overridden location, if the location is being overridden
     * @see #testMoveTo(LocalPlayer, Location, MoveType, boolean) For an explanation
     */
    @Nullable
    public Location testMoveTo(LocalPlayer player, Location to, MoveType moveType) {
        return testMoveTo(player, to, moveType, false);
    }

    /**
     * Test movement to the given location.
     *
     * <p>If a non-null {@link Location} is returned, the player should be
     * at that location instead of where the player has tried to move to.</p>
     *
     * <p>If the {@code moveType} is cancellable
     * ({@link MoveType#isCancellable()}, then the last valid location will
     * be set to the given one.</p>
     *
     * @param player The player
     * @param to The new location
     * @param moveType The type of move
     * @param forced Whether to force a check
     * @return The overridden location, if the location is being overridden
     */
    @Nullable
    public Location testMoveTo(LocalPlayer player, Location to, MoveType moveType, boolean forced) {
        if (!forced
                && moveType.isCancellable()
                && !moveType.isTeleport()
                && !needRefresh.get()
                && to.getExtent() instanceof World toW) {
            if (tryFastGlobalMove(toW.getName(), to.getX(), to.getY(), to.getZ(), to.getYaw(), to.getPitch())) {
                return null;
            }
        }

        clearFastGlobalState();

        RegionContainer regionContainer = WorldGuard.getInstance().getPlatform().getRegionContainer();
        RegionQuery query = regionContainer.createQuery();

        if (!forced && needRefresh.getAndSet(false)) {
            forced = true;
        }

        if (forced || Locations.isDifferentBlock(lastValid, to)) {
            World toWorld = to.getExtent() instanceof World w ? w : null;
            ConfigurationManager cfgMgr = null;
            long capConfigVer = 0L;
            WorldConfiguration wcfg = null;
            RegionManager mgr = null;
            boolean canProbe = false;
            long capStructVer = 0L;
            ProtectedRegion capGlobal = null;
            long capGlobalVer = 0L;
            long capDomainVer = 0L;

            if (!forced
                    && moveType.isCancellable()
                    && !moveType.isTeleport()
                    && !hasCustomTestMoveTo
                    && toWorld != null
                    && lastValid != null
                    && toWorld.equals(lastValid.getExtent())
                    && lastRegionSet != null
                    && lastRegionSet.isEmpty()) {
                cfgMgr = WorldGuard.getInstance().getPlatform().getGlobalStateManager();
                capConfigVer = cfgMgr.getConfigVersion();
                wcfg = cfgMgr.get(toWorld);
                if (wcfg != null && wcfg.useRegions) {
                    mgr = regionContainer.get(toWorld);
                    if (mgr != null && mgr.getGlobalOnlyResultSet() != null && !manager.hasBypass(player, toWorld)) {
                        // Capture-first: snapshot all version stamps BEFORE invoking any handler.
                        capStructVer = mgr.getStructureVersion();
                        capGlobal = mgr.getCachedGlobalRegion();
                        capGlobalVer = capGlobal != null ? capGlobal.getMutationVersion() : 0L;
                        capDomainVer = DefaultDomain.getGlobalMutationVersion();
                        canProbe = mgr.getGlobalOnlyResultSet() != null;
                    }
                }
            }

            ApplicableRegionSet rawSet = query.getApplicableRegions(to);
            GlobalMoveProbeRegionSet probe = canProbe ? new GlobalMoveProbeRegionSet(rawSet, capGlobal) : null;
            ApplicableRegionSet handlerSet = probe != null ? probe : rawSet;

            for (Handler handler : handlers.values()) {
                if (!handler.testMoveTo(player, lastValid, to, handlerSet, moveType) && moveType.isCancellable()) {
                    return lastValid;
                }
            }

            Set<ProtectedRegion> toRegions = rawSet.getRegions();
            Set<ProtectedRegion> entered = Sets.difference(toRegions, lastRegionSet);
            Set<ProtectedRegion> exited = Sets.difference(lastRegionSet, toRegions);

            for (Handler handler : handlers.values()) {
                if (!handler.onCrossBoundary(player, lastValid, to, handlerSet, entered, exited, moveType) && moveType.isCancellable()) {
                    return lastValid;
                }
            }

            lastValid = to;
            lastRegionSet = toRegions;

            // Publish fast-path ONLY if probe saw zero queries hitting a set __global__ flag
            // AND no region/flag/domain/config mutation or refresh occurred during handler execution.
            if (probe != null
                    && !probe.hitSetGlobalFlag()
                    && toRegions.isEmpty()
                    && !needRefresh.get()
                    && cfgMgr.getConfigVersion() == capConfigVer
                    && wcfg.useRegions
                    && mgr.getGlobalOnlyResultSet() != null
                    && mgr.getStructureVersion() == capStructVer
                    && mgr.getCachedGlobalRegion() == capGlobal
                    && (capGlobal == null || capGlobal.getMutationVersion() == capGlobalVer)
                    && DefaultDomain.getGlobalMutationVersion() == capDomainVer) {
                this.fastGlobalWorld = toWorld;
                this.fastGlobalWorldName = toWorld.getName();
                this.fastGlobalConfigManager = cfgMgr;
                this.fastGlobalConfigVersion = capConfigVer;
                this.fastGlobalWorldConfig = wcfg;
                this.fastGlobalStructureVersion = capStructVer;
                this.fastGlobalRegion = capGlobal;
                this.fastGlobalRegionVersion = capGlobalVer;
                this.fastGlobalDomainVersion = capDomainVer;
                this.hasDeferredLastValid = false;
                // Volatile publish LAST so any concurrent reader sees all fields initialized.
                this.fastGlobalManager = mgr;
            }
        }

        return null;
    }

    /**
     * @return true if the owner of this session should not bypass protection, even if they have bypass permissions
     */
    public boolean hasBypassDisabled() {
        return disableBypass;
    }

    /**
     * Toggle bypass disabling for this session.
     * @param disabled true to disable region bypass
     */
    public void setBypassDisabled(boolean disabled) {
        disableBypass = disabled;
        invalidateFastGlobal();
    }
}
