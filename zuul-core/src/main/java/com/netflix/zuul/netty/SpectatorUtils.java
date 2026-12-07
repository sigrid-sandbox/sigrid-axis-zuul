/*
 * Copyright 2018 Netflix, Inc.
 *
 *      Licensed under the Apache License, Version 2.0 (the "License");
 *      you may not use this file except in compliance with the License.
 *      You may obtain a copy of the License at
 *
 *          http://www.apache.org/licenses/LICENSE-2.0
 *
 *      Unless required by applicable law or agreed to in writing, software
 *      distributed under the License is distributed on an "AS IS" BASIS,
 *      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *      See the License for the specific language governing permissions and
 *      limitations under the License.
 */

package com.netflix.zuul.netty;

import com.netflix.spectator.api.Counter;
import com.netflix.spectator.api.Timer;

@Deprecated
public final class SpectatorUtils {
    private SpectatorUtils() {}

    public static Counter newCounter(String name, String id) {
        return com.netflix.zuul.stats.monitoring.SpectatorUtils.newCounter(name, id);
    }

    public static Counter newCounter(String name, String id, String... tags) {
        return com.netflix.zuul.stats.monitoring.SpectatorUtils.newCounter(name, id, tags);
    }

    public static Timer newTimer(String name, String id) {
        return com.netflix.zuul.stats.monitoring.SpectatorUtils.newTimer(name, id);
    }

    public static Timer newTimer(String name, String id, String... tags) {
        return com.netflix.zuul.stats.monitoring.SpectatorUtils.newTimer(name, id, tags);
    }

    public static <T extends Number> T newGauge(String name, String id, T number) {
        return com.netflix.zuul.stats.monitoring.SpectatorUtils.newGauge(name, id, number);
    }

    public static <T extends Number> T newGauge(String name, String id, T number, String... tags) {
        return com.netflix.zuul.stats.monitoring.SpectatorUtils.newGauge(name, id, number, tags);
    }
}
