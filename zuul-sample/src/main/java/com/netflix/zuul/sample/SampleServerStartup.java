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

package com.netflix.zuul.sample;

import com.netflix.appinfo.ApplicationInfoManager;
import com.netflix.config.DynamicIntProperty;
import com.netflix.discovery.EurekaClient;
import com.netflix.netty.common.accesslog.AccessLogPublisher;
import com.netflix.netty.common.channel.config.ChannelConfig;
import com.netflix.netty.common.channel.config.CommonChannelConfigKeys;
import com.netflix.netty.common.metrics.EventLoopGroupMetrics;
import com.netflix.netty.common.proxyprotocol.StripUntrustedProxyHeadersHandler;
import com.netflix.netty.common.ssl.ServerSslConfig;
import com.netflix.netty.common.status.ServerStatusManager;
import com.netflix.spectator.api.Registry;
import com.netflix.zuul.FilterLoader;
import com.netflix.zuul.FilterUsageNotifier;
import com.netflix.zuul.RequestCompleteHandler;
import com.netflix.zuul.context.SessionContextDecorator;
import com.netflix.zuul.netty.server.BaseServerStartup;
import com.netflix.zuul.netty.server.DefaultEventLoopConfig;
import com.netflix.zuul.netty.server.DirectMemoryMonitor;
import com.netflix.zuul.netty.server.Http1MutualSslChannelInitializer;
import com.netflix.zuul.netty.server.NamedSocketAddress;
import com.netflix.zuul.netty.server.SocketAddressProperty;
import com.netflix.zuul.netty.server.ZuulDependencyKeys;
import com.netflix.zuul.netty.server.ZuulServerChannelInitializer;
import com.netflix.zuul.netty.server.http2.Http2SslChannelInitializer;
import com.netflix.zuul.netty.server.push.PushConnectionRegistry;
import com.netflix.zuul.netty.ssl.BaseSslContextFactory;
import com.netflix.zuul.sample.push.SamplePushMessageSenderInitializer;
import com.netflix.zuul.sample.push.SampleSSEPushChannelInitializer;
import com.netflix.zuul.sample.push.SampleWebSocketPushChannelInitializer;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.group.ChannelGroup;
import io.netty.handler.ssl.ClientAuth;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Sample Server Startup - class that configures the Netty server startup settings
 * <p>
 * Author: Arthur Gonigberg
 * Date: November 20, 2017
 */
public class SampleServerStartup extends BaseServerStartup {

    enum ServerType {
        HTTP,
        HTTP2,
        HTTP_MUTUAL_TLS,
        WEBSOCKET,
        SSE
    }

    private static final String[] WWW_PROTOCOLS = new String[] {"TLSv1.3", "TLSv1.2", "TLSv1.1", "TLSv1", "SSLv3"};
    private static final ServerType SERVER_TYPE = ServerType.HTTP;
    private final PushConnectionRegistry pushConnectionRegistry;
    private final SamplePushMessageSenderInitializer pushSenderInitializer;

    public SampleServerStartup(
            ServerStatusManager serverStatusManager,
            FilterLoader filterLoader,
            SessionContextDecorator sessionCtxDecorator,
            FilterUsageNotifier usageNotifier,
            RequestCompleteHandler reqCompleteHandler,
            Registry registry,
            DirectMemoryMonitor directMemoryMonitor,
            EventLoopGroupMetrics eventLoopGroupMetrics,
            EurekaClient discoveryClient,
            ApplicationInfoManager applicationInfoManager,
            AccessLogPublisher accessLogPublisher,
            PushConnectionRegistry pushConnectionRegistry,
            SamplePushMessageSenderInitializer pushSenderInitializer) {
        super(
                serverStatusManager,
                filterLoader,
                sessionCtxDecorator,
                usageNotifier,
                reqCompleteHandler,
                registry,
                directMemoryMonitor,
                eventLoopGroupMetrics,
                new DefaultEventLoopConfig(),
                discoveryClient,
                applicationInfoManager,
                accessLogPublisher);
        this.pushConnectionRegistry = pushConnectionRegistry;
        this.pushSenderInitializer = pushSenderInitializer;
    }

    @Override
    protected Map<NamedSocketAddress, ChannelInitializer<?>> chooseAddrsAndChannels(ChannelGroup clientChannels) {
        Map<NamedSocketAddress, ChannelInitializer<?>> addrsToChannels = new HashMap<>();
        ServerChannelContext context = new ServerChannelContext(clientChannels, addrsToChannels);

        switch (SERVER_TYPE) {
            case HTTP -> configureHttp(context);
            case HTTP2 -> configureHttp2(context);
            case HTTP_MUTUAL_TLS -> configureMutualTls(context);
            case WEBSOCKET -> configureWebSocket(context);
            case SSE -> configureSse(context);
        }

        return Collections.unmodifiableMap(addrsToChannels);
    }

    private SocketAddress getMainSocketAddress() {
        int port = new DynamicIntProperty("zuul.server.port.main", 7001).get();
        return new SocketAddressProperty("zuul.server.addr.main", "=" + port).getValue();
    }

    private static String metricId(SocketAddress sockAddr) {
        if (sockAddr instanceof InetSocketAddress inetSocketAddress) {
            return String.valueOf(inetSocketAddress.getPort());
        }
        // Just pick something.   This would likely be a UDS addr or a LocalChannel addr.
        return sockAddr.toString();
    }

    private SocketAddress getPushSocketAddress() {
        int pushPort = new DynamicIntProperty("zuul.server.port.http.push", 7008).get();
        return new SocketAddressProperty("zuul.server.addr.http.push", "=" + pushPort).getValue();
    }

    private void configureHttp(ServerChannelContext context) {
        configureHttpProxyChannel(context.channelConfig);
        context.addrsToChannels.put(
                new NamedSocketAddress("http", context.sockAddr),
                new ZuulServerChannelInitializer(
                        context.metricId, context.channelConfig, context.channelDependencies, context.clientChannels));
        logAddrConfigured(context.sockAddr);
    }

    private void configureHttp2(ServerChannelContext context) {
        ServerSslConfig sslConfig = createServerSslConfig();
        configureSslChannel(context.channelConfig, sslConfig);
        addHttp2DefaultConfig(context.channelConfig, context.mainListenAddressName);
        context.addrsToChannels.put(
                new NamedSocketAddress("http2", context.sockAddr),
                new Http2SslChannelInitializer(
                        context.metricId, context.channelConfig, context.channelDependencies, context.clientChannels));
        logAddrConfigured(context.sockAddr, sslConfig);
    }

    private void configureMutualTls(ServerChannelContext context) {
        ServerSslConfig sslConfig = createMutualTlsServerSslConfig();
        configureSslChannel(context.channelConfig, sslConfig);
        context.channelConfig.set(CommonChannelConfigKeys.withProxyProtocol, true);
        context.addrsToChannels.put(
                new NamedSocketAddress("http_mtls", context.sockAddr),
                new Http1MutualSslChannelInitializer(
                        context.metricId, context.channelConfig, context.channelDependencies, context.clientChannels));
        logAddrConfigured(context.sockAddr, sslConfig);
    }

    private void configureWebSocket(ServerChannelContext context) {
        configurePushProxyChannel(context.channelConfig);
        context.channelDependencies.set(ZuulDependencyKeys.pushConnectionRegistry, pushConnectionRegistry);
        context.addrsToChannels.put(
                new NamedSocketAddress("websocket", context.sockAddr),
                new SampleWebSocketPushChannelInitializer(
                        context.metricId, context.channelConfig, context.channelDependencies, context.clientChannels));
        logAddrConfigured(context.sockAddr);
        addPushSenderAddress(context);
    }

    private void configureSse(ServerChannelContext context) {
        configurePushProxyChannel(context.channelConfig);
        context.channelDependencies.set(ZuulDependencyKeys.pushConnectionRegistry, pushConnectionRegistry);
        context.addrsToChannels.put(
                new NamedSocketAddress("sse", context.sockAddr),
                new SampleSSEPushChannelInitializer(
                        context.metricId, context.channelConfig, context.channelDependencies, context.clientChannels));
        logAddrConfigured(context.sockAddr);
        addPushSenderAddress(context);
    }

    private void addPushSenderAddress(ServerChannelContext context) {
        // port to accept push message from the backend, should be accessible on internal network only.
        context.addrsToChannels.put(new NamedSocketAddress("http.push", context.pushSockAddr), pushSenderInitializer);
        logAddrConfigured(context.pushSockAddr);
    }

    private void configureHttpProxyChannel(ChannelConfig channelConfig) {
        channelConfig.set(
                CommonChannelConfigKeys.allowProxyHeadersWhen, StripUntrustedProxyHeadersHandler.AllowWhen.ALWAYS);
        channelConfig.set(CommonChannelConfigKeys.preferProxyProtocolForClientIp, false);
        channelConfig.set(CommonChannelConfigKeys.isSSlFromIntermediary, false);
        channelConfig.set(CommonChannelConfigKeys.withProxyProtocol, false);
    }

    private void configureTlsProxyChannel(ChannelConfig channelConfig) {
        channelConfig.set(
                CommonChannelConfigKeys.allowProxyHeadersWhen, StripUntrustedProxyHeadersHandler.AllowWhen.NEVER);
        channelConfig.set(CommonChannelConfigKeys.preferProxyProtocolForClientIp, true);
        channelConfig.set(CommonChannelConfigKeys.isSSlFromIntermediary, false);
        channelConfig.set(CommonChannelConfigKeys.withProxyProtocol, false);
    }

    private void configurePushProxyChannel(ChannelConfig channelConfig) {
        channelConfig.set(
                CommonChannelConfigKeys.allowProxyHeadersWhen, StripUntrustedProxyHeadersHandler.AllowWhen.NEVER);
        channelConfig.set(CommonChannelConfigKeys.preferProxyProtocolForClientIp, true);
        channelConfig.set(CommonChannelConfigKeys.isSSlFromIntermediary, false);
        channelConfig.set(CommonChannelConfigKeys.withProxyProtocol, true);
    }

    private void configureSslChannel(ChannelConfig channelConfig, ServerSslConfig sslConfig) {
        configureTlsProxyChannel(channelConfig);
        channelConfig.set(CommonChannelConfigKeys.serverSslConfig, sslConfig);
        channelConfig.set(CommonChannelConfigKeys.sslContextFactory, new BaseSslContextFactory(registry, sslConfig));
    }

    private ServerSslConfig createServerSslConfig() {
        return ServerSslConfig.builder()
                .protocols(WWW_PROTOCOLS)
                .ciphers(ServerSslConfig.getDefaultCiphers())
                .certChainFile(loadFromResources("server.cert"))
                .keyFile(loadFromResources("server.key"))
                .build();
    }

    private ServerSslConfig createMutualTlsServerSslConfig() {
        return ServerSslConfig.builder()
                .protocols(WWW_PROTOCOLS)
                .ciphers(ServerSslConfig.getDefaultCiphers())
                .certChainFile(loadFromResources("server.cert"))
                .keyFile(loadFromResources("server.key"))
                .clientAuth(ClientAuth.REQUIRE)
                .clientAuthTrustStoreFile(loadFromResources("truststore.jks"))
                .clientAuthTrustStorePasswordFile(loadFromResources("truststore.key"))
                .build();
    }

    private File loadFromResources(String s) {
        return new File(ClassLoader.getSystemResource("ssl/" + s).getFile());
    }

    private final class ServerChannelContext {
        private final ChannelGroup clientChannels;
        private final Map<NamedSocketAddress, ChannelInitializer<?>> addrsToChannels;
        private final SocketAddress sockAddr;
        private final String metricId;
        private final SocketAddress pushSockAddr;
        private final String mainListenAddressName;
        private final ChannelConfig channelConfig;
        private final ChannelConfig channelDependencies;

        private ServerChannelContext(
                ChannelGroup clientChannels, Map<NamedSocketAddress, ChannelInitializer<?>> addrsToChannels) {
            this.clientChannels = clientChannels;
            this.addrsToChannels = addrsToChannels;
            this.sockAddr = getMainSocketAddress();
            this.metricId = metricId(sockAddr);
            this.pushSockAddr = getPushSocketAddress();
            this.mainListenAddressName = "main";
            this.channelConfig = defaultChannelConfig(mainListenAddressName);
            this.channelDependencies = defaultChannelDependencies(mainListenAddressName);
        }
    }
}
