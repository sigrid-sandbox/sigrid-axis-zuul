/*
 * Copyright 2026 Netflix, Inc.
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

package com.netflix.zuul.netty.server.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

class PushMessageSenderTest {

    @Test
    void nonPushPathReturnsBadRequest() {
        EmbeddedChannel channel = new EmbeddedChannel(newSender(mock(PushConnectionRegistry.class), auth(true)));
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/health"));

        assertResponseStatus(channel, HttpResponseStatus.BAD_REQUEST);
    }

    @Test
    void unsupportedMethodReturnsMethodNotAllowed() {
        EmbeddedChannel channel = new EmbeddedChannel(newSender(mock(PushConnectionRegistry.class), auth(true)));
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.PUT, "/api/push"));

        assertResponseStatus(channel, HttpResponseStatus.METHOD_NOT_ALLOWED);
    }

    @Test
    void failedAuthReturnsUnauthorized() {
        EmbeddedChannel channel = new EmbeddedChannel(newSender(mock(PushConnectionRegistry.class), auth(false)));
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/push"));

        assertResponseStatus(channel, HttpResponseStatus.UNAUTHORIZED);
    }

    @Test
    void connectedClientGetReturnsOk() {
        PushConnectionRegistry registry = mock(PushConnectionRegistry.class);
        PushConnection connection = mock(PushConnection.class);
        when(registry.get("client-id")).thenReturn(connection);
        EmbeddedChannel channel = new EmbeddedChannel(newSender(registry, auth(true)));
        channel.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/api/push"));

        assertResponseStatus(channel, HttpResponseStatus.OK);
    }

    private static PushMessageSender newSender(PushConnectionRegistry registry, PushUserAuth userAuth) {
        return new PushMessageSender(registry) {
            @Override
            protected PushUserAuth getPushUserAuth(io.netty.handler.codec.http.FullHttpRequest request) {
                return userAuth;
            }
        };
    }

    private static PushUserAuth auth(boolean success) {
        PushUserAuth userAuth = mock(PushUserAuth.class);
        when(userAuth.isSuccess()).thenReturn(success);
        when(userAuth.getClientIdentity()).thenReturn("client-id");
        return userAuth;
    }

    private static void assertResponseStatus(EmbeddedChannel channel, HttpResponseStatus status) {
        FullHttpResponse response = channel.readOutbound();
        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo(status);
        ReferenceCountUtil.release(response);
    }
}
