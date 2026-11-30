/**
 * Copyright 2018 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.netflix.zuul.netty.server.push;

import com.google.common.base.Strings;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import jakarta.inject.Inject;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Serves "/push" URL that is used by the backend to POST push messages to a given Zuul instance. This URL handler
 * MUST BE accessible ONLY from RFC 1918 private internal network space (10.0.0.0 or 172.16.0.0) to guarantee that
 * external applications/agents cannot push messages to your client. In AWS this can typically be achieved using
 * correctly configured security groups.
 *
 * Author: Susheel Aroskar
 * Date: 5/14/18
 */
@ChannelHandler.Sharable
public abstract class PushMessageSender extends SimpleChannelInboundHandler<FullHttpRequest> {

    private final PushConnectionRegistry pushConnectionRegistry;

    public static final String SECURE_TOKEN_HEADER_NAME = "X-Zuul.push.secure.token";
    private static final Logger logger = LoggerFactory.getLogger(PushMessageSender.class);

    @Inject
    public PushMessageSender(PushConnectionRegistry pushConnectionRegistry) {
        this.pushConnectionRegistry = pushConnectionRegistry;
    }

    protected void sendHttpResponse(
            ChannelHandlerContext ctx, FullHttpRequest request, HttpResponseStatus status, PushUserAuth userAuth) {
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
        resp.headers().add("Content-Length", "0");
        ChannelFuture cf = ctx.channel().writeAndFlush(resp);
        if (!HttpUtil.isKeepAlive(request)) {
            cf.addListener(ChannelFutureListener.CLOSE);
        }
        logPushEvent(request, status, userAuth);
    }

    protected boolean verifySecureToken(FullHttpRequest request, PushConnection conn) {
        String secureToken = request.headers().get(SECURE_TOKEN_HEADER_NAME);
        if (Strings.isNullOrEmpty(secureToken)) {
            // caller is not asking to verify secure token
            return true;
        }
        return secureToken.equals(conn.getSecureToken());
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        PushRequestContext context = PushRequestContext.create(ctx, request);
        if (!isPushRequest(context)) {
            return;
        }

        handlePushRequest(context);
    }

    private boolean isPushRequest(PushRequestContext context) {
        if (!context.request.decoderResult().isSuccess()) {
            sendHttpResponse(context.ctx, context.request, HttpResponseStatus.BAD_REQUEST, null);
            return false;
        }

        String path = context.request.uri();
        if (path == null || !path.endsWith("/push")) {
            sendHttpResponse(context.ctx, context.request, HttpResponseStatus.BAD_REQUEST, null);
            return false;
        }
        return true;
    }

    private void handlePushRequest(PushRequestContext context) {
        logPushAttempt();
        if (!canHandlePushRequest(context)) {
            return;
        }
        if (!isGetOrRateLimited(context)) {
            sendPushMessage(context);
        }
    }

    private boolean isSupportedMethod(FullHttpRequest request) {
        HttpMethod method = request.method();
        return Objects.equals(method, HttpMethod.POST) || Objects.equals(method, HttpMethod.GET);
    }

    private boolean canHandlePushRequest(PushRequestContext context) {
        if (!isSupportedMethod(context.request)) {
            sendHttpResponse(context.ctx, context.request, HttpResponseStatus.METHOD_NOT_ALLOWED, null);
            return false;
        }
        return authorize(context) && getConnectedClient(context) && verifyClientToken(context);
    }

    private boolean isGetRequest(FullHttpRequest request) {
        return Objects.equals(request.method(), HttpMethod.GET);
    }

    private boolean isRateLimited(PushRequestContext context) {
        return context.pushConn.isRateLimited();
    }

    private boolean isGetOrRateLimited(PushRequestContext context) {
        if (isGetRequest(context.request)) {
            sendHttpResponse(context.ctx, context.request, HttpResponseStatus.OK, context.userAuth);
            return true;
        }
        if (!isRateLimited(context)) {
            return false;
        }
        sendHttpResponse(context.ctx, context.request, HttpResponseStatus.SERVICE_UNAVAILABLE, context.userAuth);
        logRateLimited();
        return true;
    }

    private boolean authorize(PushRequestContext context) {
        context.userAuth = getPushUserAuth(context.request);
        if (context.userAuth.isSuccess()) {
            return true;
        }
        sendHttpResponse(context.ctx, context.request, HttpResponseStatus.UNAUTHORIZED, context.userAuth);
        logNoIdentity();
        return false;
    }

    private boolean getConnectedClient(PushRequestContext context) {
        context.pushConn = pushConnectionRegistry.get(context.userAuth.getClientIdentity());
        if (context.pushConn != null) {
            return true;
        }
        sendHttpResponse(context.ctx, context.request, HttpResponseStatus.NOT_FOUND, context.userAuth);
        logClientNotConnected();
        return false;
    }

    private boolean verifyClientToken(PushRequestContext context) {
        if (verifySecureToken(context.request, context.pushConn)) {
            return true;
        }
        sendHttpResponse(context.ctx, context.request, HttpResponseStatus.FORBIDDEN, context.userAuth);
        logSecurityTokenVerificationFail();
        return false;
    }

    private void sendPushMessage(PushRequestContext context) {
        ByteBuf body = getRequestBody(context);
        if (body == null) {
            return;
        }
        dispatchPushMessage(context, body);
    }

    private ByteBuf getRequestBody(PushRequestContext context) {
        ByteBuf body = context.request.content().retain();
        if (body.readableBytes() > 0) {
            return body;
        }
        sendHttpResponse(context.ctx, context.request, HttpResponseStatus.NO_CONTENT, context.userAuth);
        // Because we are not passing the body to the pushConn (who would normally handle destroying),
        // we need to release it here.
        ReferenceCountUtil.release(body);
        return null;
    }

    private void dispatchPushMessage(PushRequestContext context, ByteBuf body) {
        logPushEventBody(context.request, body);
        ChannelFuture clientFuture = context.pushConn.sendPushMessage(body);
        clientFuture.addListener(cf -> {
            HttpResponseStatus status = toPushStatus(cf);
            sendHttpResponse(context.ctx, context.request, status, context.userAuth);
        });
    }

    private HttpResponseStatus toPushStatus(Future<?> pushFuture) {
        if (pushFuture.isSuccess()) {
            logPushSuccess();
            return HttpResponseStatus.OK;
        }
        logPushError(pushFuture.cause());
        return HttpResponseStatus.INTERNAL_SERVER_ERROR;
    }

    private static final class PushRequestContext {
        private final ChannelHandlerContext ctx;
        private final FullHttpRequest request;
        private PushUserAuth userAuth;
        private PushConnection pushConn;

        private PushRequestContext(ChannelHandlerContext ctx, FullHttpRequest request) {
            this.ctx = ctx;
            this.request = request;
        }

        private static PushRequestContext create(ChannelHandlerContext ctx, FullHttpRequest request) {
            return new PushRequestContext(ctx, request);
        }
    }

    protected void logPushAttempt() {
        logger.debug("pushing notification");
    }

    protected void logNoIdentity() {
        logger.debug("push notification missing identity");
    }

    protected void logClientNotConnected() {
        logger.debug("push notification, client not connected");
    }

    protected void logPushSuccess() {
        logger.debug("push notification success");
    }

    protected void logPushError(Throwable t) {
        logger.debug("pushing notification error", t);
    }

    protected void logRateLimited() {
        logger.warn("Push message was rejected because of the rate limiting");
    }

    protected void logSecurityTokenVerificationFail() {
        logger.warn("Push secure token verification failed");
    }

    protected void logPushEvent(FullHttpRequest request, HttpResponseStatus status, PushUserAuth userAuth) {
        logger.debug("Push notification status: {}, auth: {}", status.code(), userAuth != null ? userAuth : "-");
    }

    protected void logPushEventBody(FullHttpRequest request, ByteBuf body) {
        logger.debug("push event body");
    }

    protected abstract PushUserAuth getPushUserAuth(FullHttpRequest request);
}
