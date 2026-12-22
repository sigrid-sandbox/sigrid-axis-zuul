/*
 * Copyright 2025 Netflix, Inc.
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

package com.netflix.zuul.netty.connectionpool;

import com.netflix.spectator.api.Counter;
import com.netflix.spectator.api.Registry;
import com.netflix.spectator.api.histogram.PercentileTimer;
import com.netflix.spectator.api.patterns.PolledMeter;
import com.netflix.zuul.netty.origins.OriginName;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * @author Justin Guerra
 * @since 2/26/25
 */
public record ConnectionPoolMetrics(
        OriginName originName,
        Counter createNewConnCounter,
        Counter createConnSucceededCounter,
        Counter createConnFailedCounter,
        Counter closeConnCounter,
        Counter closeAbovePoolHighWaterMarkCounter,
        Counter closeExpiredConnLifetimeCounter,
        Counter requestConnCounter,
        Counter reuseConnCounter,
        Counter releaseConnCounter,
        Counter alreadyClosedCounter,
        Counter connTakenFromPoolIsNotOpen,
        Counter maxConnsPerHostExceededCounter,
        Counter closeWrtBusyConnCounter,
        Counter circuitBreakerClose,
        PercentileTimer connEstablishTimer,
        AtomicInteger connsInPool,
        AtomicInteger connsInUse,
        Counter idleCounter,
        Counter inactiveCounter,
        Counter errorCounter,
        Counter headerCloseCounter,
        Counter sslCloseCompletionCounter,
        Counter outboundIncompleteCounter) {

    public static ConnectionPoolMetrics create(OriginName originName, Registry registry) {
        return new ConnectionPoolMetrics(
                originName,
                newCounter("connectionpool_create", originName, registry), newCounter("connectionpool_create_success", originName, registry),
                newCounter("connectionpool_create_fail", originName, registry), newCounter("connectionpool_close", originName, registry),
                newCounter("connectionpool_closeAbovePoolHighWaterMark", originName, registry), newCounter("connectionpool_closeExpiredConnLifetime", originName, registry),
                newCounter("connectionpool_request", originName, registry), newCounter("connectionpool_reuse", originName, registry),
                newCounter("connectionpool_release", originName, registry), newCounter("connectionpool_alreadyClosed", originName, registry),
                newCounter("connectionpool_fromPoolIsClosed", originName, registry), newCounter("connectionpool_maxConnsPerHostExceeded", originName, registry),
                newCounter("connectionpool_closeWrtBusyConnCounter", originName, registry), newCounter("connectionpool_closeCircuitBreaker", originName, registry),
                PercentileTimer.get(registry, registry.createId("connectionpool_createTiming", "id", originName.getMetricId())), newGauge("connectionpool_inPool", originName, registry),
                newGauge("connectionpool_inUse", originName, registry), newCounter("connectionpool_idle", originName, registry), newCounter("connectionpool_inactive", originName, registry),
                newCounter("connectionpool_error", originName, registry), newCounter("connectionpool_headerClose", originName, registry),
                newCounter("connectionpool_sslClose", originName, registry), newCounter("connectionpool_outboundIncomplete", originName, registry));
    }

    private static Counter newCounter(String metricName, OriginName originName, Registry registry) {
        return registry.counter(metricName, "id", originName.getMetricId());
    }

    private static AtomicInteger newGauge(String metricName, OriginName originName, Registry registry) {
        return PolledMeter.using(registry)
                .withName(metricName)
                .withTag("id", originName.getMetricId())
                .monitorValue(new AtomicInteger());
    }
}
