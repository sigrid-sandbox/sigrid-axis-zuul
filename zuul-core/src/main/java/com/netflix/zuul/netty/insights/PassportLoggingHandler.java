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
import com.netflix.zuul.passport.CurrentPassport;
import com.netflix.zuul.passport.PassportState;
import com.netflix.zuul.passport.StartAndEnd;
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
        PassportLogContext logContext = buildLogContext(channel);
        logDebugPassport(logContext);
        logInfoPassport(logContext);
    }

    private PassportLogContext buildLogContext(Channel channel) {
        PassportLogContext logContext = new PassportLogContext();
        logContext.channel = channel;
        logContext.passport = CurrentPassport.fromChannel(channel);
        logContext.request = ClientRequestReceiver.getRequestFromChannel(channel);
        logContext.response = ClientRequestReceiver.getResponseFromChannel(channel);
        logContext.sessionContext = logContext.request == null ? null : logContext.request.getContext();
        logContext.topLevelRequestId = getRequestId(channel, logContext.sessionContext);
        return logContext;
    }

    private void logDebugPassport(PassportLogContext logContext) {
        if (!LOG.isDebugEnabled()) {
            return;
        }

        LOG.debug(
                "State after complete. , current-server-conns = {}, current-http-reqs = {}, status = {}, nfstatus"
                        + " = {}, toplevelid = {}, req = {}, passport = {}",
                ConnCounter.from(logContext.channel).getCurrentActiveConns(),
                HttpMetricsChannelHandler.getInflightRequestCountFromChannel(logContext.channel),
                getResponseStatusForLogging(logContext),
                String.valueOf(StatusCategoryUtils.getStatusCategory(logContext.sessionContext)),
                logContext.topLevelRequestId,
                logContext.request.getInfoForLogging(),
                String.valueOf(logContext.passport));
    }

    private String getResponseStatusForLogging(PassportLogContext logContext) {
        return logContext.response == null
                ? getRequestId(logContext.channel, logContext.sessionContext)
                : logContext.response.getStatus();
    }

    private void logInfoPassport(PassportLogContext logContext) {
        if (!LOG.isInfoEnabled()) {
            return;
        }

        logIncompleteProxySession(logContext);
        logNonProxyAttempt(logContext);
        logSlowRequestProcessing(logContext);
        logSlowResponseProcessing(logContext);
    }

    private void logIncompleteProxySession(PassportLogContext logContext) {
        if (!logContext.passport.wasProxyAttempt()) {
            return;
        }

        if (logContext.passport.findStateBackwards(PassportState.OUT_RESP_LAST_CONTENT_SENDING) == null) {
            incompleteProxySessionCounter.increment();
            LOG.info(
                    "Incorrect final state! toplevelid = {}, {}",
                    logContext.topLevelRequestId,
                    ChannelUtils.channelInfoForLogging(logContext.channel));
        }
    }

    private void logNonProxyAttempt(PassportLogContext logContext) {
        if (!shouldLogNonProxyAttempt(logContext)) {
            return;
        }

        logNonProxyAttemptDetails(logContext);
    }

    private boolean shouldLogNonProxyAttempt(PassportLogContext logContext) {
        return !logContext.passport.wasProxyAttempt()
                && logContext.sessionContext != null
                && !isHealthcheckRequest(logContext.request);
    }

    private void logNonProxyAttemptDetails(PassportLogContext logContext) {
        RequestAttempts attempts = RequestAttempts.getFromSessionContext(logContext.sessionContext);
        LOG.debug(
                "State after complete. , context-error = {}, current-http-reqs = {}, toplevelid = {}, req"
                        + " = {}, attempts = {}, passport = {}",
                String.valueOf(logContext.sessionContext.getError()),
                HttpMetricsChannelHandler.getInflightRequestCountFromChannel(logContext.channel),
                logContext.topLevelRequestId,
                logContext.request.getInfoForLogging(),
                String.valueOf(attempts),
                String.valueOf(logContext.passport));
    }

    private void logSlowRequestProcessing(PassportLogContext logContext) {
        StartAndEnd inReqToOutResp = logContext.passport.findFirstStartAndLastEndStates(
                PassportState.IN_REQ_HEADERS_RECEIVED, PassportState.OUT_REQ_LAST_CONTENT_SENT);
        if (logContext.passport.calculateTimeBetween(inReqToOutResp) > WARN_REQ_PROCESSING_TIME_NS.get()) {
            LOG.info(
                    "Request processing took longer than threshold! toplevelid = {}, {}",
                    logContext.topLevelRequestId,
                    ChannelUtils.channelInfoForLogging(logContext.channel));
        }
    }

    private void logSlowResponseProcessing(PassportLogContext logContext) {
        StartAndEnd inRespToOutResp = logContext.passport.findLastStartAndFirstEndStates(
                PassportState.IN_RESP_HEADERS_RECEIVED, PassportState.OUT_RESP_LAST_CONTENT_SENT);
        if (logContext.passport.calculateTimeBetween(inRespToOutResp) > WARN_RESP_PROCESSING_TIME_NS.get()) {
            LOG.info(
                    "Response processing took longer than threshold! toplevelid = {}, {}",
                    logContext.topLevelRequestId,
                    ChannelUtils.channelInfoForLogging(logContext.channel));
        }
    }

    protected boolean isHealthcheckRequest(HttpRequestMessage req) {
        return req.getPath().equals("/healthcheck");
    }

    protected String getRequestId(Channel channel, SessionContext ctx) {
        return ctx == null ? "-" : ctx.getUUID();
    }

    private static final class PassportLogContext {
        private Channel channel;
        private CurrentPassport passport;
        private HttpRequestMessage request;
        private HttpResponseMessage response;
        private SessionContext sessionContext;
        private String topLevelRequestId;
    }
}
