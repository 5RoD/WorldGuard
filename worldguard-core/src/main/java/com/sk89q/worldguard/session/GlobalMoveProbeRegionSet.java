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

import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.protection.AbstractRegionSet;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.association.RegionAssociable;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.MapFlag;
import com.sk89q.worldguard.protection.flags.RegionGroupFlag;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.flags.StateFlag.State;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;

import javax.annotation.Nullable;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight observation wrapper used once per player on the first same-world step
 * inside a global-only world (0 spatial regions) to prove whether any registered session
 * handler queries a flag that is actually present on {@code __global__}.
 */
final class GlobalMoveProbeRegionSet extends AbstractRegionSet {

    private final ApplicableRegionSet delegate;
    @Nullable
    private final ProtectedRegion globalRegion;
    private boolean hitSetGlobalFlag;

    GlobalMoveProbeRegionSet(ApplicableRegionSet delegate, @Nullable ProtectedRegion globalRegion) {
        this.delegate = delegate;
        this.globalRegion = globalRegion;
    }

    boolean hitSetGlobalFlag() {
        return hitSetGlobalFlag;
    }

    private void observeFlag(@Nullable Flag<?> flag) {
        if (hitSetGlobalFlag || flag == null || globalRegion == null) {
            return;
        }
        Map<Flag<?>, Object> flags = globalRegion.getFlags();
        if (flags.containsKey(flag)) {
            hitSetGlobalFlag = true;
            return;
        }
        RegionGroupFlag groupFlag = flag.getRegionGroupFlag();
        if (groupFlag != null && flags.containsKey(groupFlag)) {
            hitSetGlobalFlag = true;
        }
    }

    @Override
    public boolean isVirtual() {
        return delegate.isVirtual();
    }

    @Override
    public boolean testState(@Nullable RegionAssociable subject, StateFlag... flags) {
        if (!hitSetGlobalFlag && globalRegion != null && flags != null) {
            for (StateFlag flag : flags) {
                observeFlag(flag);
            }
        }
        return delegate.testState(subject, flags);
    }

    @Override
    @Nullable
    public State queryState(@Nullable RegionAssociable subject, StateFlag... flags) {
        if (!hitSetGlobalFlag && globalRegion != null && flags != null) {
            for (StateFlag flag : flags) {
                observeFlag(flag);
            }
        }
        return delegate.queryState(subject, flags);
    }

    @Override
    @Nullable
    public <V> V queryValue(@Nullable RegionAssociable subject, Flag<V> flag) {
        observeFlag(flag);
        return delegate.queryValue(subject, flag);
    }

    @Override
    public <V> Collection<V> queryAllValues(@Nullable RegionAssociable subject, Flag<V> flag) {
        observeFlag(flag);
        return delegate.queryAllValues(subject, flag);
    }

    @Override
    @Nullable
    public <V, K> V queryMapValue(@Nullable RegionAssociable subject, MapFlag<K, V> flag, K key) {
        observeFlag(flag);
        return delegate.queryMapValue(subject, flag, key);
    }

    @Override
    @Nullable
    public <V, K> V queryMapValue(@Nullable RegionAssociable subject, MapFlag<K, V> flag, K key, @Nullable Flag<V> fallback) {
        observeFlag(flag);
        observeFlag(fallback);
        return delegate.queryMapValue(subject, flag, key, fallback);
    }

    @Override
    public boolean isOwnerOfAll(LocalPlayer player) {
        return delegate.isOwnerOfAll(player);
    }

    @Override
    public boolean isMemberOfAll(LocalPlayer player) {
        return delegate.isMemberOfAll(player);
    }

    @Override
    public int size() {
        return delegate.size();
    }

    @Override
    public Set<ProtectedRegion> getRegions() {
        return delegate.getRegions();
    }

    @Override
    public Iterator<ProtectedRegion> iterator() {
        return delegate.iterator();
    }
}
