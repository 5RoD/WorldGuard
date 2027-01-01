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

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.Location;
import com.sk89q.worldedit.world.World;
import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.TestPlayer;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.config.ConfigurationManager;
import com.sk89q.worldguard.config.WorldConfiguration;
import com.sk89q.worldguard.internal.platform.WorldGuardPlatform;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag.State;
import com.sk89q.worldguard.protection.flags.registry.FlagRegistry;
import com.sk89q.worldguard.protection.managers.RegionDifference;
import com.sk89q.worldguard.protection.managers.RegionManager;
import com.sk89q.worldguard.protection.managers.index.PriorityRTreeIndex;
import com.sk89q.worldguard.protection.managers.storage.RegionDatabase;
import com.sk89q.worldguard.protection.regions.GlobalProtectedRegion;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.sk89q.worldguard.protection.regions.QueryCache;
import com.sk89q.worldguard.protection.regions.RegionContainer;
import com.sk89q.worldguard.protection.regions.RegionQuery.QueryOption;
import com.sk89q.worldguard.session.handler.EntryFlag;
import com.sk89q.worldguard.session.handler.FlagValueChangeHandler;
import com.sk89q.worldguard.session.handler.Handler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.annotation.Nullable;
import java.io.File;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EmptyWorldMoveFastPathTest {

    private World worldA;
    private World worldB;
    private RegionManager managerA;
    private RegionManager managerB;
    private GlobalProtectedRegion globalA;
    private TestConfigManager configManager;
    private TestWorldConfig worldConfigA;
    private TestWorldConfig worldConfigB;
    private TestRegionContainer regionContainer;
    private TestSessionManager sessionManager;
    private MovableTestPlayer player;

    @BeforeEach
    void setUp() {
        worldA = fakeWorld("playworld");
        worldB = fakeWorld("spawnworld");

        FlagRegistry registry = WorldGuard.getInstance().getFlagRegistry();
        managerA = new RegionManager(new MemoryRegionDatabase("playworld"), new PriorityRTreeIndex.Factory(), registry);
        managerB = new RegionManager(new MemoryRegionDatabase("spawnworld"), new PriorityRTreeIndex.Factory(), registry);

        globalA = new GlobalProtectedRegion(ProtectedRegion.GLOBAL_REGION);
        // Set a non-movement flag on __global__ just like live playworld (mob-spawning: allow)
        globalA.setFlag(Flags.MOB_SPAWNING, State.ALLOW);
        managerA.addRegion(globalA);

        GlobalProtectedRegion globalB = new GlobalProtectedRegion(ProtectedRegion.GLOBAL_REGION);
        managerB.addRegion(globalB);

        worldConfigA = new TestWorldConfig();
        worldConfigA.useRegions = true;
        worldConfigB = new TestWorldConfig();
        worldConfigB.useRegions = true;

        configManager = new TestConfigManager(Map.of("playworld", worldConfigA, "spawnworld", worldConfigB));
        regionContainer = new TestRegionContainer(Map.of("playworld", managerA, "spawnworld", managerB));
        sessionManager = new TestSessionManager();

        WorldGuardPlatform platform = (WorldGuardPlatform) Proxy.newProxyInstance(
                WorldGuardPlatform.class.getClassLoader(),
                new Class<?>[]{WorldGuardPlatform.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getGlobalStateManager" -> configManager;
                    case "getRegionContainer" -> regionContainer;
                    case "getSessionManager" -> sessionManager;
                    case "getPlatformName" -> "TestPlatform";
                    case "getPlatformVersion" -> "1.0";
                    default -> null;
                });
        WorldGuard.getInstance().setPlatform(platform);

        player = new MovableTestPlayer("Runner", new Location(worldA, 0.5, 64.0, 0.5, 0.0f, 0.0f));
    }

    @Test
    void testGlobalOnlyFastPathArmsAndSkipsHandlers() {
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingFlagHandler(s, boundaryCalls));

        // First intra-world move runs the capture-first probe and arms the fast path.
        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(1, boundaryCalls.get());

        // Subsequent intra-world moves take the zero-allocation fast path without invoking handlers.
        for (int i = 2; i <= 50; i++) {
            assertTrue(session.tryFastGlobalMove("playworld", i + 0.5, 64.0, 0.5, 15.0f, 5.0f));
        }
        assertNull(session.testMoveTo(player, loc(worldA, 51.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(1, boundaryCalls.get());
        assertSame(session, sessionManager.getIfPresentByUuid(player.getUniqueId()));
    }

    @Test
    void testSetGlobalMoveFlagDisablesFastPath() {
        globalA.setFlag(Flags.DENY_MESSAGE, "Denied in playworld");
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingGreetingQueryHandler(s, boundaryCalls));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(1, boundaryCalls.get());

        // Probe saw DENY_MESSAGE set on __global__, so fast path must NOT arm.
        assertFalse(session.tryFastGlobalMove("playworld", 2.5, 64.0, 0.5, 0.0f, 0.0f));
        assertNull(session.testMoveTo(player, loc(worldA, 2.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(2, boundaryCalls.get());
    }

    @Test
    void testDynamicSpatialRegionAddInvalidatesAndMaterializesDeferredLastValid() {
        Session session = createInitializedSession(EntryFlag::new);

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 15.5, 64.0, 10.5, 90.0f, 12.0f));

        // Dynamically add a spatial region with ENTRY = DENY covering (20..30, 0..255, 0..20)
        ProtectedCuboidRegion denied = new ProtectedCuboidRegion(
                "restricted",
                BlockVector3.at(20, 0, 0),
                BlockVector3.at(30, 255, 20));
        denied.setFlag(Flags.ENTRY, State.DENY);
        managerA.addRegion(denied);

        // Immediately stops being global-only.
        assertNull(managerA.getGlobalOnlyResultSet());
        assertFalse(session.tryFastGlobalMove("playworld", 25.5, 64.0, 10.5, 90.0f, 12.0f));

        // Moving into the denied region must bounce back to the exact materialized deferred lastValid (15.5, 64.0, 10.5)!
        Location bounced = session.testMoveTo(player, loc(worldA, 25.5, 64.0, 10.5), MoveType.MOVE);
        assertNotNull(bounced);
        assertEquals(worldA, bounced.getExtent());
        assertEquals(15.5, bounced.getX(), 1e-6);
        assertEquals(64.0, bounced.getY(), 1e-6);
        assertEquals(10.5, bounced.getZ(), 1e-6);
        assertEquals(90.0f, bounced.getYaw(), 1e-6f);
        assertEquals(12.0f, bounced.getPitch(), 1e-6f);

        // Removing the spatial region restores global-only status.
        managerA.removeRegion("restricted");
        assertNotNull(managerA.getGlobalOnlyResultSet());
    }

    @Test
    void testRogueGetFlagsMutationInvalidatesImmediately() {
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingFlagHandler(s, boundaryCalls));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 2.5, 64.0, 0.5, 0.0f, 0.0f));

        // Same-size map value overwrite via getFlags().put(...) MUST bump mutationVersion and invalidate!
        int sizeBefore = globalA.getFlags().size();
        globalA.getFlags().put(Flags.MOB_SPAWNING, State.DENY);
        assertEquals(sizeBefore, globalA.getFlags().size());
        assertFalse(session.tryFastGlobalMove("playworld", 3.5, 64.0, 0.5, 0.0f, 0.0f));

        // Re-arm and test entrySet().iterator().next().setValue(...)
        assertNull(session.testMoveTo(player, loc(worldA, 4.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 5.5, 64.0, 0.5, 0.0f, 0.0f));

        Iterator<Map.Entry<com.sk89q.worldguard.protection.flags.Flag<?>, Object>> it =
                globalA.getFlags().entrySet().iterator();
        assertTrue(it.hasNext());
        it.next().setValue(State.ALLOW);
        assertFalse(session.tryFastGlobalMove("playworld", 6.5, 64.0, 0.5, 0.0f, 0.0f));
    }

    @Test
    void testDefaultDomainMutationInvalidatesImmediately() {
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingFlagHandler(s, boundaryCalls));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 2.5, 64.0, 0.5, 0.0f, 0.0f));

        globalA.getMembers().addPlayer(UUID.randomUUID());
        assertFalse(session.tryFastGlobalMove("playworld", 3.5, 64.0, 0.5, 0.0f, 0.0f));

        assertNull(session.testMoveTo(player, loc(worldA, 4.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 5.5, 64.0, 0.5, 0.0f, 0.0f));

        globalA.getOwners().addGroup("admins");
        assertFalse(session.tryFastGlobalMove("playworld", 6.5, 64.0, 0.5, 0.0f, 0.0f));
    }

    @Test
    void testRegionManagerUnloadInvalidatesImmediately() {
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingFlagHandler(s, boundaryCalls));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 2.5, 64.0, 0.5, 0.0f, 0.0f));

        managerA.markUnloaded();
        assertNull(managerA.getGlobalOnlyResultSet());
        assertFalse(session.tryFastGlobalMove("playworld", 3.5, 64.0, 0.5, 0.0f, 0.0f));
    }

    @Test
    void testConfigReloadInvalidatesImmediately() {
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingFlagHandler(s, boundaryCalls));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 2.5, 64.0, 0.5, 0.0f, 0.0f));

        configManager.bumpConfigVersion();
        assertFalse(session.tryFastGlobalMove("playworld", 3.5, 64.0, 0.5, 0.0f, 0.0f));
    }

    @Test
    void testBypassTogglePreservesDeferredLastValid() {
        AtomicReference<Location> seenFrom = new AtomicReference<>();
        Session session = createInitializedSession(s -> new RecordingFromHandler(s, seenFrom));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 42.5, 70.0, -18.5, 45.0f, -10.0f));

        // Simulate /rg bypass toggle while deferred lastValid is pending (must NOT drop deferred coordinates!)
        session.setBypassDisabled(true);
        assertFalse(session.tryFastGlobalMove("playworld", 43.5, 70.0, -18.5, 45.0f, -10.0f));

        assertNull(session.testMoveTo(player, loc(worldA, 43.5, 70.0, -18.5), MoveType.MOVE));
        Location from = seenFrom.get();
        assertNotNull(from);
        assertEquals(42.5, from.getX(), 1e-6);
        assertEquals(70.0, from.getY(), 1e-6);
        assertEquals(-18.5, from.getZ(), 1e-6);
        assertEquals(45.0f, from.getYaw(), 1e-6f);
        assertEquals(-10.0f, from.getPitch(), 1e-6f);
    }

    @Test
    void testWorldSwitchMaterializesDeferredLastValid() {
        AtomicReference<Location> seenFrom = new AtomicReference<>();
        Session session = createInitializedSession(s -> new RecordingFromHandler(s, seenFrom));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertTrue(session.tryFastGlobalMove("playworld", 99.5, 65.0, 99.5, 0.0f, 0.0f));

        assertFalse(session.tryFastGlobalMove("spawnworld", 0.5, 64.0, 0.5, 0.0f, 0.0f));
        assertNull(session.testMoveTo(player, loc(worldB, 0.5, 64.0, 0.5), MoveType.MOVE));

        Location from = seenFrom.get();
        assertNotNull(from);
        assertEquals(worldA, from.getExtent());
        assertEquals(99.5, from.getX(), 1e-6);
        assertEquals(65.0, from.getY(), 1e-6);
        assertEquals(99.5, from.getZ(), 1e-6);
    }

    @Test
    void testCustomTestMoveToHandlerOptsOut() {
        AtomicInteger testMoveToCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CustomTestMoveToHandler(s, testMoveToCalls));

        assertNull(session.testMoveTo(player, loc(worldA, 1.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(1, testMoveToCalls.get());
        assertFalse(session.tryFastGlobalMove("playworld", 2.5, 64.0, 0.5, 0.0f, 0.0f));

        assertNull(session.testMoveTo(player, loc(worldA, 2.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(2, testMoveToCalls.get());
    }

    @Test
    void testTeleportAndNonCancellableMoveTypesDoNotArmOrBypass() {
        AtomicInteger boundaryCalls = new AtomicInteger();
        Session session = createInitializedSession(s -> new CountingFlagHandler(s, boundaryCalls));

        // TELEPORT must not arm the fast path.
        assertNull(session.testMoveTo(player, loc(worldA, 10.5, 64.0, 0.5), MoveType.TELEPORT));
        assertEquals(1, boundaryCalls.get());
        assertFalse(session.tryFastGlobalMove("playworld", 11.5, 64.0, 0.5, 0.0f, 0.0f));

        // RESPAWN (non-cancellable) must not arm the fast path.
        assertNull(session.testMoveTo(player, loc(worldA, 12.5, 64.0, 0.5), MoveType.RESPAWN));
        assertEquals(2, boundaryCalls.get());
        assertFalse(session.tryFastGlobalMove("playworld", 13.5, 64.0, 0.5, 0.0f, 0.0f));

        // Regular MOVE arms the fast path.
        assertNull(session.testMoveTo(player, loc(worldA, 14.5, 64.0, 0.5), MoveType.MOVE));
        assertEquals(3, boundaryCalls.get());
        assertTrue(session.tryFastGlobalMove("playworld", 15.5, 64.0, 0.5, 0.0f, 0.0f));

        // Even while armed, TELEPORT must bypass the fast path and run handlers.
        assertNull(session.testMoveTo(player, loc(worldA, 50.5, 64.0, 0.5), MoveType.TELEPORT));
        assertEquals(4, boundaryCalls.get());
    }

    @Test
    void testQueryCacheGlobalOnlyFastPathAndInvalidation() {
        QueryCache cache = new QueryCache();
        ApplicableRegionSet globalFast = managerA.getGlobalOnlyResultSet();
        assertNotNull(globalFast);

        Location pos = loc(worldA, 10.5, 64.0, 10.5);
        ApplicableRegionSet q1 = cache.queryContains(managerA, pos, QueryOption.NONE);
        assertSame(globalFast, q1);
        assertTrue(q1.getRegions().isEmpty());
        assertEquals(State.ALLOW, q1.queryValue(null, Flags.MOB_SPAWNING));

        ProtectedCuboidRegion box = new ProtectedCuboidRegion(
                "box", BlockVector3.at(0, 0, 0), BlockVector3.at(20, 100, 20));
        box.setFlag(Flags.PVP, State.DENY);
        managerA.addRegion(box);

        ApplicableRegionSet q2 = cache.queryContains(managerA, pos, QueryOption.NONE);
        assertEquals(1, q2.getRegions().size());
        assertEquals(State.DENY, q2.queryValue(null, Flags.PVP));
    }

    @Test
    void testGlobalWithParentIsNotGlobalOnly() throws Exception {
        ProtectedCuboidRegion parent = new ProtectedCuboidRegion(
                "parent", BlockVector3.at(0, 0, 0), BlockVector3.at(10, 10, 10));
        globalA.setParent(parent);
        // Re-set regions with only globalA (which now has a parent) -> must NOT qualify as global-only.
        managerA.setRegions(Collections.singletonList(globalA));
        assertNull(managerA.getGlobalOnlyResultSet());
        assertFalse(managerA.isGlobalOnly());
    }

    @Test
    void testEntryFlagSkipsBypassCheckWhenAllowed() {
        Session session = createInitializedSession(EntryFlag::new);
        sessionManager.bypassCalls.set(0);

        // ENTRY is not denied -> EntryFlag must NOT call hasBypass!
        ApplicableRegionSet allowedSet = managerA.getApplicableRegions(BlockVector3.at(1, 64, 1));
        EntryFlag entryFlag = session.getHandler(EntryFlag.class);
        assertNotNull(entryFlag);
        assertTrue(entryFlag.onCrossBoundary(
                player, loc(worldA, 0.5, 64.0, 0.5), loc(worldA, 1.5, 64.0, 0.5),
                allowedSet, Collections.emptySet(), Collections.emptySet(), MoveType.MOVE));
        assertEquals(0, sessionManager.bypassCalls.get());

        // ENTRY = DENY -> EntryFlag MUST call hasBypass!
        globalA.setFlag(Flags.ENTRY, State.DENY);
        ApplicableRegionSet deniedSet = managerA.getApplicableRegions(BlockVector3.at(2, 64, 2));
        assertFalse(entryFlag.onCrossBoundary(
                player, loc(worldA, 1.5, 64.0, 0.5), loc(worldA, 2.5, 64.0, 0.5),
                deniedSet, Collections.emptySet(), Collections.emptySet(), MoveType.MOVE));
        assertEquals(1, sessionManager.bypassCalls.get());
    }

    private Session createInitializedSession(Function<Session, Handler> handlerFactory) {
        sessionManager.handlerFactory = handlerFactory;
        return sessionManager.get(player);
    }

    private static Location loc(World world, double x, double y, double z) {
        return new Location(world, x, y, z, 0.0f, 0.0f);
    }

    private static World fakeWorld(String name) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "FakeWorld{" + name + "}";
                    default -> null;
                });
    }

    private static final class MovableTestPlayer extends TestPlayer {
        private Location location;

        private MovableTestPlayer(String name, Location location) {
            super(name);
            this.location = location;
        }

        @Override
        public Location getLocation() {
            return location;
        }

        @Override
        public World getWorld() {
            return (World) location.getExtent();
        }
    }

    private static final class CountingFlagHandler extends FlagValueChangeHandler<State> {
        private final AtomicInteger calls;

        private CountingFlagHandler(Session session, AtomicInteger calls) {
            super(session, Flags.PVP);
            this.calls = calls;
        }

        @Override
        public boolean onCrossBoundary(LocalPlayer player, Location from, Location to, ApplicableRegionSet toSet,
                                       Set<ProtectedRegion> entered, Set<ProtectedRegion> exited, MoveType moveType) {
            calls.incrementAndGet();
            return super.onCrossBoundary(player, from, to, toSet, entered, exited, moveType);
        }

        @Override
        protected void onInitialValue(LocalPlayer player, ApplicableRegionSet set, State value) {
        }

        @Override
        protected boolean onSetValue(LocalPlayer player, Location from, Location to, ApplicableRegionSet toSet,
                                     State currentValue, State lastValue, MoveType moveType) {
            return true;
        }

        @Override
        protected boolean onAbsentValue(LocalPlayer player, Location from, Location to, ApplicableRegionSet toSet,
                                        State lastValue, MoveType moveType) {
            return true;
        }
    }

    private static final class CountingGreetingQueryHandler extends Handler {
        private final AtomicInteger calls;

        private CountingGreetingQueryHandler(Session session, AtomicInteger calls) {
            super(session);
            this.calls = calls;
        }

        @Override
        public boolean onCrossBoundary(LocalPlayer player, Location from, Location to, ApplicableRegionSet toSet,
                                       Set<ProtectedRegion> entered, Set<ProtectedRegion> exited, MoveType moveType) {
            calls.incrementAndGet();
            toSet.queryValue(player, Flags.DENY_MESSAGE);
            return true;
        }
    }

    private static final class RecordingFromHandler extends Handler {
        private final AtomicReference<Location> seenFrom;

        private RecordingFromHandler(Session session, AtomicReference<Location> seenFrom) {
            super(session);
            this.seenFrom = seenFrom;
        }

        @Override
        public boolean onCrossBoundary(LocalPlayer player, Location from, Location to, ApplicableRegionSet toSet,
                                       Set<ProtectedRegion> entered, Set<ProtectedRegion> exited, MoveType moveType) {
            seenFrom.set(from);
            toSet.queryValue(player, Flags.PVP);
            return true;
        }
    }

    private static final class CustomTestMoveToHandler extends Handler {
        private final AtomicInteger calls;

        private CustomTestMoveToHandler(Session session, AtomicInteger calls) {
            super(session);
            this.calls = calls;
        }

        @Override
        public boolean testMoveTo(LocalPlayer player, Location from, Location to,
                                  ApplicableRegionSet toSet, MoveType moveType) {
            calls.incrementAndGet();
            return true;
        }
    }

    private static final class TestWorldConfig extends WorldConfiguration {
        @Override
        public void loadConfiguration() {
        }
    }

    private static final class TestConfigManager extends ConfigurationManager {
        private final Map<String, WorldConfiguration> worlds;

        private TestConfigManager(Map<String, WorldConfiguration> worlds) {
            this.worlds = worlds;
        }

        @Override
        public File getDataFolder() {
            return new File(".");
        }

        @Override
        public void load() {
            bumpConfigVersion();
        }

        @Override
        public void unload() {
            bumpConfigVersion();
        }

        @Override
        public WorldConfiguration get(World world) {
            return worlds.get(world.getName());
        }

        @Override
        public void disableUuidMigration() {
        }
    }

    private static final class TestRegionContainer extends RegionContainer {
        private final Map<String, RegionManager> managers;

        private TestRegionContainer(Map<String, RegionManager> managers) {
            this.managers = managers;
        }

        @Nullable
        @Override
        protected RegionManager load(World world) {
            return managers.get(world.getName());
        }

        @Nullable
        @Override
        public RegionManager get(World world) {
            return managers.get(world.getName());
        }
    }

    private static final class TestSessionManager extends AbstractSessionManager {
        final AtomicInteger bypassCalls = new AtomicInteger();
        @Nullable
        Function<Session, Handler> handlerFactory;

        @Override
        public boolean hasBypass(LocalPlayer player, World world) {
            bypassCalls.incrementAndGet();
            return false;
        }

        @Override
        public void resetAllStates() {
        }

        private TestSessionManager() {
            // Unregister all default handlers so each test installs exact deterministic handlers
            unregisterHandler(com.sk89q.worldguard.session.handler.HealFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.FeedFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.NotifyEntryFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.NotifyExitFlag.FACTORY);
            unregisterHandler(EntryFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.ExitFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.FarewellFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.GreetingFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.GameModeFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.InvincibilityFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.TimeLockFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.WeatherLockFlag.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.GodMode.FACTORY);
            unregisterHandler(com.sk89q.worldguard.session.handler.WaterBreathing.FACTORY);
            registerHandler(new Handler.Factory<Handler>() {
                @Override
                public Handler create(Session session) {
                    if (handlerFactory != null) {
                        return handlerFactory.apply(session);
                    }
                    return new Handler(session) {};
                }
            }, null);
        }
    }

    private static final class MemoryRegionDatabase implements RegionDatabase {
        private final String name;

        private MemoryRegionDatabase(String name) {
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Set<ProtectedRegion> loadAll(FlagRegistry flags) {
            return Collections.emptySet();
        }

        @Override
        public void saveAll(Set<ProtectedRegion> regions) {
        }

        @Override
        public void saveChanges(RegionDifference difference) {
        }
    }
}
