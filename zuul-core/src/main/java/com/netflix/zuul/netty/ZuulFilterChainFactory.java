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

import com.netflix.spectator.api.Registry;
import com.netflix.zuul.FilterConstraint;
import com.netflix.zuul.FilterLoader;
import com.netflix.zuul.FilterUsageNotifier;
import com.netflix.zuul.filters.ZuulFilter;
import com.netflix.zuul.message.ZuulMessage;
import com.netflix.zuul.message.http.HttpRequestMessage;
import com.netflix.zuul.message.http.HttpResponseMessage;
import com.netflix.zuul.netty.filter.FilterConstraints;
import com.netflix.zuul.netty.filter.ZuulEndPointRunner;
import com.netflix.zuul.netty.filter.ZuulFilterChainHandler;
import com.netflix.zuul.netty.filter.ZuulFilterChainRunner;
import io.netty.channel.ChannelPipeline;
import java.util.List;

public class ZuulFilterChainFactory {
    public record Dependencies(
            List<FilterConstraint> filterConstraints,
            Registry registry,
            FilterUsageNotifier filterUsageNotifier,
            FilterLoader filterLoader) {}

    public static final class FilterChains {
        private final ZuulFilter<HttpRequestMessage, HttpRequestMessage>[] requestFilters;
        private final ZuulFilter<HttpResponseMessage, HttpResponseMessage>[] responseFilters;

        public FilterChains(
                ZuulFilter<HttpRequestMessage, HttpRequestMessage>[] requestFilters,
                ZuulFilter<HttpResponseMessage, HttpResponseMessage>[] responseFilters) {
            this.requestFilters = requestFilters;
            this.responseFilters = responseFilters;
        }

        public ZuulFilter<HttpRequestMessage, HttpRequestMessage>[] requestFilters() {
            return requestFilters;
        }

        public ZuulFilter<HttpResponseMessage, HttpResponseMessage>[] responseFilters() {
            return responseFilters;
        }
    }

    private final Dependencies dependencies;
    private final FilterConstraints filterConstraints;

    public ZuulFilterChainFactory(Dependencies dependencies) {
        this.dependencies = dependencies;
        List<FilterConstraint> constraints =
                dependencies.filterConstraints() != null ? dependencies.filterConstraints() : List.of();
        this.filterConstraints = new FilterConstraints(constraints);
    }

    public void addFilterChainHandler(ChannelPipeline pipeline, FilterChains filterChains) {
        ZuulFilterChainRunner<HttpResponseMessage> responseFilterChain =
                getFilterChainRunner(filterChains.responseFilters());

        com.netflix.zuul.netty.filter.FilterRunner<HttpRequestMessage, HttpResponseMessage> endPoint =
                getEndpointRunner(responseFilterChain);

        ZuulFilterChainRunner<HttpRequestMessage> requestFilterChain =
                getFilterChainRunner(filterChains.requestFilters(), endPoint);

        pipeline.addLast(new ZuulFilterChainHandler(requestFilterChain, responseFilterChain));
    }

    private ZuulEndPointRunner getEndpointRunner(ZuulFilterChainRunner<HttpResponseMessage> responseFilterChain) {
        return new ZuulEndPointRunner(
                dependencies.filterUsageNotifier(),
                dependencies.filterLoader(),
                responseFilterChain,
                filterConstraints,
                dependencies.registry());
    }

    private <T extends ZuulMessage> ZuulFilterChainRunner<T> getFilterChainRunner(ZuulFilter<T, T>[] filters) {
        return new ZuulFilterChainRunner<>(
                filters,
                dependencies.filterUsageNotifier(),
                filterConstraints,
                dependencies.registry());
    }

    private <T extends ZuulMessage, R extends ZuulMessage> ZuulFilterChainRunner<T> getFilterChainRunner(
            ZuulFilter<T, T>[] filters, com.netflix.zuul.netty.filter.FilterRunner<T, R> filterRunner) {
        return new ZuulFilterChainRunner<>(
                filters,
                dependencies.filterUsageNotifier(),
                filterRunner,
                filterConstraints,
                dependencies.registry());
    }
}
