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

package com.netflix.zuul.sample.filters.outbound;

import static com.netflix.zuul.constants.ZuulHeaders.CONNECTION;
import static com.netflix.zuul.constants.ZuulHeaders.KEEP_ALIVE;
import static com.netflix.zuul.constants.ZuulHeaders.X_ORIGINATING_URL;
import static com.netflix.zuul.constants.ZuulHeaders.X_ZUUL;
import static com.netflix.zuul.constants.ZuulHeaders.X_ZUUL_ERROR_CAUSE;
import static com.netflix.zuul.constants.ZuulHeaders.X_ZUUL_INSTANCE;
import static com.netflix.zuul.constants.ZuulHeaders.X_ZUUL_PROXY_ATTEMPTS;
import static com.netflix.zuul.constants.ZuulHeaders.X_ZUUL_STATUS;

import com.netflix.config.DynamicBooleanProperty;
import com.netflix.zuul.context.CommonContextKeys;
import com.netflix.zuul.context.RequestAttempts;
import com.netflix.zuul.context.SessionContext;
import com.netflix.zuul.exception.ZuulException;
import com.netflix.zuul.filters.http.HttpOutboundSyncFilter;
import com.netflix.zuul.message.Headers;
import com.netflix.zuul.message.http.HttpResponseMessage;
import com.netflix.zuul.stats.status.StatusCategory;
import com.netflix.zuul.stats.status.StatusCategoryUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *  Sample Response Filter - adding custom response headers for better analysis of how the request was proxied
 *
 * Author: Arthur Gonigberg
 * Date: December 21, 2017
 */
public class ZuulResponseFilter extends HttpOutboundSyncFilter {
    private static final Logger logger = LoggerFactory.getLogger(ZuulResponseFilter.class);

    private static final DynamicBooleanProperty SEND_RESPONSE_HEADERS =
            new DynamicBooleanProperty("zuul.responseFilter.send.headers", true);

    @Override
    public int filterOrder() {
        return 999;
    }

    @Override
    public boolean shouldFilter(HttpResponseMessage request) {
        return true;
    }

    @Override
    public HttpResponseMessage apply(HttpResponseMessage response) {
        if (!SEND_RESPONSE_HEADERS.get()) {
            return response;
        }

        Headers headers = response.getHeaders();

        setStatusHeader(response, headers);
        setProxyAttemptHeader(response, headers);
        setStandardResponseHeaders(response, headers);
        setErrorCauseHeader(response, headers);
        logResponseDetails(response);

        return response;
    }

    private static void setStatusHeader(HttpResponseMessage response, Headers headers) {
        StatusCategory statusCategory = StatusCategoryUtils.getStatusCategory(response);
        if (statusCategory != null) {
            headers.set(X_ZUUL_STATUS, statusCategory.name());
        }
    }

    private static void setProxyAttemptHeader(HttpResponseMessage response, Headers headers) {
        RequestAttempts attempts = RequestAttempts.getFromSessionContext(response.getContext());
        headers.set(X_ZUUL_PROXY_ATTEMPTS, attempts != null ? attempts.toString() : "");
    }

    private static void setStandardResponseHeaders(HttpResponseMessage response, Headers headers) {
        headers.set(X_ZUUL, "zuul");
        headers.set(X_ZUUL_INSTANCE, getInstanceId());
        headers.set(CONNECTION, KEEP_ALIVE);
        headers.set(X_ORIGINATING_URL, response.getInboundRequest().reconstructURI());
    }

    private static String getInstanceId() {
        String instanceId = System.getenv("EC2_INSTANCE_ID");
        return instanceId != null ? instanceId : "unknown";
    }

    private static void setErrorCauseHeader(HttpResponseMessage response, Headers headers) {
        SessionContext context = response.getContext();
        if (response.getStatus() >= 400 && context.getError() != null) {
            Throwable error = context.getError();
            headers.set(
                    X_ZUUL_ERROR_CAUSE,
                    error instanceof ZuulException zuulException ? zuulException.getErrorCause() : "UNKNOWN_CAUSE");
        }
    }

    private static void logResponseDetails(HttpResponseMessage response) {
        SessionContext context = response.getContext();
        if (response.getStatus() >= 500) {
            logger.info("Passport: {}", context.get(CommonContextKeys.PASSPORT));
        }
        if (logger.isDebugEnabled()) {
            logger.debug("Filter execution summary :: {}", context.getFilterExecutionSummary());
        }
    }
}
