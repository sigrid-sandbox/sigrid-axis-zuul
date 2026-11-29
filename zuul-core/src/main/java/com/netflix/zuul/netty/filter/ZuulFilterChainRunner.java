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

package com.netflix.zuul.netty.filter;

import com.netflix.netty.common.ByteBufUtil;
import com.netflix.spectator.api.Registry;
import com.netflix.zuul.FilterUsageNotifier;
import com.netflix.zuul.filters.ZuulFilter;
import com.netflix.zuul.message.ZuulMessage;
import com.netflix.zuul.message.http.HttpRequestMessage;
import com.netflix.zuul.message.http.HttpResponseMessage;
import com.netflix.zuul.passport.CurrentPassport;
import com.netflix.zuul.passport.PassportState;
import io.netty.handler.codec.http.HttpContent;
import io.netty.util.ReferenceCountUtil;
import io.perfmark.PerfMark;
import io.perfmark.TaskCloseable;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import javax.annotation.concurrent.ThreadSafe;

/**
 * This class is supposed to be thread safe
 * Created by saroskar on 5/17/17.
 */
@ThreadSafe
public class ZuulFilterChainRunner<T extends ZuulMessage> extends BaseZuulFilterRunner<T, T> {

    private final ZuulFilter<T, T>[] filters;

    public ZuulFilterChainRunner(
            ZuulFilter<T, T>[] zuulFilters,
            FilterUsageNotifier usageNotifier,
            FilterRunner<T, ?> nextStage,
            FilterConstraints filterConstraints,
            Registry registry) {
        super(zuulFilters[0].filterType(), usageNotifier, nextStage, filterConstraints, registry);
        this.filters = zuulFilters;
    }

    public ZuulFilterChainRunner(
            ZuulFilter<T, T>[] zuulFilters,
            FilterUsageNotifier usageNotifier,
            FilterConstraints filterConstraints,
            Registry registry) {
        this(zuulFilters, usageNotifier, null, filterConstraints, registry);
    }

    @Override
    public void filter(T inMesg) {
        try (TaskCloseable ignored = PerfMark.traceTask(this, s -> s.getClass().getSimpleName() + ".filter")) {
            addPerfMarkTags(inMesg);
            runFilters(inMesg, initRunningFilterIndex(inMesg));
        }
    }

    @Override
    public void filter(T inMesg, HttpContent chunk) {
        String filterName = "-";

        try (TaskCloseable ignored = PerfMark.traceTask(this, s -> s.getClass().getSimpleName() + ".filterChunk")) {
            addPerfMarkTags(inMesg);
            Objects.requireNonNull(inMesg, "input message");

            AtomicInteger runningFilterIdx = getRunningFilterIndex(inMesg);
            int limit = runningFilterIdx.get();
            ChunkFilterResult<T> result = processChunkFilters(inMesg, chunk, limit);
            filterName = result.filterName();
            if (!result.shouldContinue()) {
                return;
            }

            chunk = result.chunk();
            if (limit >= filters.length) {
                // Filter chain has run to end, pass down the channel pipeline
                ByteBufUtil.touch(chunk, "Filter runner chain complete, message: ", inMesg);
                invokeNextStage(inMesg, chunk);
                return;
            }

            bufferChunkAndMaybeResume(inMesg, chunk, runningFilterIdx);
        } catch (Exception ex) {
            ReferenceCountUtil.safeRelease(chunk);
            handleException(inMesg, filterName, ex);
        }
    }

    @Override
    protected void resume(T inMesg) {
        try (TaskCloseable ignored = PerfMark.traceTask(this, s -> s.getClass().getSimpleName() + ".resume")) {
            AtomicInteger runningFilterIdx = getRunningFilterIndex(inMesg);
            runningFilterIdx.incrementAndGet();
            runFilters(inMesg, runningFilterIdx);
        }
    }

    private final void runFilters(T mesg, AtomicInteger runningFilterIdx) {
        T inMesg = mesg;
        String filterName = "-";
        try {
            Objects.requireNonNull(mesg, "Input message");
            int i = runningFilterIdx.get();

            while (i < filters.length) {
                ZuulFilter<T, T> filter = filters[i];
                filterName = filter.filterName();
                FilterExecutionResult<T> result = executeFilter(filter, inMesg);
                if (result instanceof FilterExecutionResult.Pending<T>) {
                    return;
                }
                if (result instanceof FilterExecutionResult.Complete<T>(T message)) {
                    inMesg = message;
                }
                i = runningFilterIdx.incrementAndGet();
            }

            // Filter chain has reached its end, pass result to the next stage
            invokeNextStage(inMesg);
        } catch (Exception ex) {
            handleException(inMesg, filterName, ex);
        }
    }

    private ChunkFilterResult<T> processChunkFilters(T inMesg, HttpContent chunk, int limit) {
        String filterName = "-";
        HttpContent currentChunk = chunk;

        for (int i = 0; i < limit; i++) {
            ZuulFilter<T, T> filter = filters[i];
            if (!filter.processesContentChunks()) {
                continue;
            }

            filterName = filter.filterName();
            if (filter.isDisabled() || shouldSkipFilter(inMesg, filter)) {
                continue;
            }

            ByteBufUtil.touch(currentChunk, "Filter runner processing chunk, filter: ", filterName);
            HttpContent newChunk = filter.processContentChunk(inMesg, currentChunk);
            if (newChunk == null) {
                // Filter wants to break the chain and stop propagating this chunk any further
                return ChunkFilterResult.stop(filterName);
            }
            releaseChunkIfReplaced(currentChunk, newChunk, filterName);
            currentChunk = newChunk;
        }

        return ChunkFilterResult.continueWith(filterName, currentChunk);
    }

    private void releaseChunkIfReplaced(HttpContent chunk, HttpContent newChunk, String filterName) {
        // deallocate original chunk if necessary
        if ((newChunk != chunk) && (chunk.refCnt() > 0)) {
            ByteBufUtil.touch(chunk, "Filter runner processing newChunk, filter: ", filterName);
            chunk.release(chunk.refCnt());
        }
    }

    private void bufferChunkAndMaybeResume(T inMesg, HttpContent chunk, AtomicInteger runningFilterIdx) {
        ByteBufUtil.touch(chunk, "Filter runner buffering chunk, message: ", inMesg);
        inMesg.bufferBodyContents(chunk);

        if (!isFilterAwaitingBody(inMesg.getContext())) {
            return;
        }

        addBufferingPassportState(inMesg);
        if (inMesg.hasCompleteBody()) {
            // whole body has arrived, resume filter chain
            ByteBufUtil.touch(chunk, "Filter body complete, resume chain, ZuulMessage: ", inMesg);
            runFilters(inMesg, runningFilterIdx);
        }
    }

    private void addBufferingPassportState(T inMesg) {
        CurrentPassport passport = CurrentPassport.fromSessionContext(inMesg.getContext());
        if (inMesg.hasCompleteBody()) {
            addBufferingEndState(inMesg, passport);
            return;
        }
        addBufferingStartState(inMesg, passport);
    }

    private void addBufferingStartState(T inMesg, CurrentPassport passport) {
        if (inMesg instanceof HttpRequestMessage) {
            passport.addIfNotAlready(PassportState.FILTERS_INBOUND_BUF_START);
        } else if (inMesg instanceof HttpResponseMessage) {
            passport.addIfNotAlready(PassportState.FILTERS_OUTBOUND_BUF_START);
        }
    }

    private void addBufferingEndState(T inMesg, CurrentPassport passport) {
        if (inMesg instanceof HttpRequestMessage) {
            passport.addIfNotAlready(PassportState.FILTERS_INBOUND_BUF_END);
        } else if (inMesg instanceof HttpResponseMessage) {
            passport.addIfNotAlready(PassportState.FILTERS_OUTBOUND_BUF_END);
        }
    }

    private static final class ChunkFilterResult<T extends ZuulMessage> {
        private final String filterName;
        private final HttpContent chunk;
        private final boolean shouldContinue;

        private ChunkFilterResult(String filterName, HttpContent chunk, boolean shouldContinue) {
            this.filterName = filterName;
            this.chunk = chunk;
            this.shouldContinue = shouldContinue;
        }

        static <T extends ZuulMessage> ChunkFilterResult<T> continueWith(String filterName, HttpContent chunk) {
            return new ChunkFilterResult<>(filterName, chunk, true);
        }

        static <T extends ZuulMessage> ChunkFilterResult<T> stop(String filterName) {
            return new ChunkFilterResult<>(filterName, null, false);
        }

        String filterName() {
            return filterName;
        }

        HttpContent chunk() {
            return chunk;
        }

        boolean shouldContinue() {
            return shouldContinue;
        }
    }
}
