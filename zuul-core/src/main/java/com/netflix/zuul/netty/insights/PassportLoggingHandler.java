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

package com.netflix.zuul.netty.insights;

import com.netflix.config.CachedDynamicLongProperty;
import com.netflix.netty.common.HttpLifecycleChannelHandler;
import com.netflix.netty.common.metrics.HttpMetricsChannelHandler;
import com.netflix.spectator.api.Counter;
import com.netflix.spectator.api.Registry;
import com.netflix.zuul.context.SessionContext;
import com.netflix.zuul.message.http.HttpRequestMessage;
import com.netflix.zuul.message.http.HttpResponseMessage;
import com.netflix.zuul.monitoring.ConnCounter;
import com.netflix.zuul.netty.ChannelUtils;
import com.netflix.zuul.netty.server.ClientRequestReceiver;
import com.netflix.zuul.niws.RequestAttempts;
import com.netflix.netty.common.passport.CurrentPassport;
import com.netflix.netty.common.passport.PassportState;
import com.netflix.netty.common.passport.StartAndEnd;
import com.netflix.zuul.stats.status.StatusCategoryUtils;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * User: michaels@netflix.com
 * Date: 2/28/17
 * Time: 5:41 PM
 */
@ChannelHandler.Sharable
public class PassportLoggingHandler extends ChannelInboundHandlerAdapter {
    private static final Logger LOG = LoggerFactory.getLogger(PassportLoggingHandler.class);

    private static final CachedDynamicLongProperty WARN_REQ_PROCESSING_TIME_NS =
            new CachedDynamicLongProperty("zuul.passport.log.request.time.threshold", 1000 * 1000 * 1000); // 1000 ms
    private static final CachedDynamicLongProperty WARN_RESP_PROCESSING_TIME_NS =
            new CachedDynamicLongProperty("zuul.passport.log.response.time.threshold", 1000 * 1000 * 1000); // 1000 ms

    private final Counter incompleteProxySessionCounter;

    public PassportLoggingHandler(Registry spectatorRegistry) {
        incompleteProxySessionCounter = spectatorRegistry.counter("server.http.session.incomplete");
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        try {
            super.userEventTriggered(ctx, evt);
        } finally {
            if (evt instanceof HttpLifecycleChannelHandler.CompleteEvent) {
                try {
                    logPassport(ctx.channel());
                } catch (Exception e) {
                    LOG.error("Error logging passport info after request completed!", e);
                }
            }
        }
    }

    private void logPassport(Channel channel) {
        PassportLogContext context = new PassportLogContext(channel);
        logDebugPassport(context);
        logInfoPassport(context);
    }

    private void logDebugPassport(PassportLogContext context) {
        if (!LOG.isDebugEnabled()) {
            return;
        }

        LOG.debug(
                "State after complete. , current-server-conns = {}, current-http-reqs = {}, status = {}, nfstatus"
                        + " = {}, toplevelid = {}, req = {}, passport = {}",
                ConnCounter.from(context.channel).getCurrentActiveConns(),
                HttpMetricsChannelHandler.getInflightRequestCountFromChannel(context.channel),
                (context.response == null ? getRequestId(context.channel, context.ctx) : context.response.getStatus()),
                String.valueOf(StatusCategoryUtils.getStatusCategory(context.ctx)),
                context.topLevelRequestId,
                context.request.getInfoForLogging(),
                String.valueOf(context.passport));
    }

    private void logInfoPassport(PassportLogContext context) {
        if (!LOG.isInfoEnabled()) {
            return;
        }

        if (context.passport.wasProxyAttempt()) {
            logIncompleteProxySession(context);
        } else {
            logNoProxyAttempt(context);
        }

        logSlowRequestProcessing(context);
        logSlowResponseProcessing(context);
    }

    private void logIncompleteProxySession(PassportLogContext context) {
        if (context.passport.findStateBackwards(PassportState.OUT_RESP_LAST_CONTENT_SENDING) == null) {
            incompleteProxySessionCounter.increment();
            LOG.info(
                    "Incorrect final state! toplevelid = {}, {}",
                    context.topLevelRequestId,
                    ChannelUtils.channelInfoForLogging(context.channel));
        }
    }

    private void logNoProxyAttempt(PassportLogContext context) {
        if (context.ctx != null && !isHealthcheckRequest(context.request)) {
            // Why did we fail to attempt to proxy this request?
            RequestAttempts attempts = RequestAttempts.getFromSessionContext(context.ctx);
            LOG.debug(
                    "State after complete. , context-error = {}, current-http-reqs = {}, toplevelid = {}, req"
                            + " = {}, attempts = {}, passport = {}",
                    String.valueOf(context.ctx.getError()),
                    HttpMetricsChannelHandler.getInflightRequestCountFromChannel(context.channel),
                    context.topLevelRequestId,
                    context.request.getInfoForLogging(),
                    String.valueOf(attempts),
                    String.valueOf(context.passport));
        }
    }

    private void logSlowRequestProcessing(PassportLogContext context) {
        StartAndEnd inReqToOutResp = context.passport.findFirstStartAndLastEndStates(
                PassportState.IN_REQ_HEADERS_RECEIVED, PassportState.OUT_REQ_LAST_CONTENT_SENT);
        if (context.passport.calculateTimeBetween(inReqToOutResp) > WARN_REQ_PROCESSING_TIME_NS.get()) {
            LOG.info(
                    "Request processing took longer than threshold! toplevelid = {}, {}",
                    context.topLevelRequestId,
                    ChannelUtils.channelInfoForLogging(context.channel));
        }
    }

    private void logSlowResponseProcessing(PassportLogContext context) {
        StartAndEnd inRespToOutResp = context.passport.findLastStartAndFirstEndStates(
                PassportState.IN_RESP_HEADERS_RECEIVED, PassportState.OUT_RESP_LAST_CONTENT_SENT);
        if (context.passport.calculateTimeBetween(inRespToOutResp) > WARN_RESP_PROCESSING_TIME_NS.get()) {
            LOG.info(
                    "Response processing took longer than threshold! toplevelid = {}, {}",
                    context.topLevelRequestId,
                    ChannelUtils.channelInfoForLogging(context.channel));
        }
    }

    private final class PassportLogContext {
        private final Channel channel;
        private final CurrentPassport passport;
        private final HttpRequestMessage request;
        private final HttpResponseMessage response;
        private final SessionContext ctx;
        private final String topLevelRequestId;

        private PassportLogContext(Channel channel) {
            this.channel = channel;
            this.passport = CurrentPassport.fromChannel(channel);
            this.request = ClientRequestReceiver.getRequestFromChannel(channel);
            this.response = ClientRequestReceiver.getResponseFromChannel(channel);
            this.ctx = request == null ? null : request.getContext();
            this.topLevelRequestId = getRequestId(channel, ctx);
        }
    }

    protected boolean isHealthcheckRequest(HttpRequestMessage req) {
        return req.getPath().equals("/healthcheck");
    }

    protected String getRequestId(Channel channel, SessionContext ctx) {
        return ctx == null ? "-" : ctx.getUUID();
    }
}
