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

import com.netflix.zuul.context.RequestAttempts;
import com.netflix.zuul.context.SessionContext;
import com.netflix.zuul.exception.ErrorType;
import com.netflix.zuul.exception.OutboundErrorType;
import com.netflix.zuul.exception.OutboundException;
import com.netflix.zuul.netty.connectionpool.OriginConnectException;
import com.netflix.zuul.origins.OriginConcurrencyExceededException;
import io.netty.channel.unix.Errors;
import io.netty.handler.codec.http2.Http2Exception.HeaderListSizeException;
import io.netty.handler.timeout.ReadTimeoutException;
import java.nio.channels.ClosedChannelException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class NettyRequestAttemptFactory {

    private static final Logger LOG = LoggerFactory.getLogger(NettyRequestAttemptFactory.class);

    public ErrorType mapNettyToOutboundErrorType(Throwable t) {
        ErrorType directMapping = mapDirectErrorType(t);
        if (directMapping != null) {
            return directMapping;
        }

        return mapCauseErrorType(t.getCause());
    }

    public OutboundException mapNettyToOutboundException(Throwable t, SessionContext context) {
        if (t instanceof OutboundException outboundException) {
            return outboundException;
        }

        // Map this throwable to zuul's OutboundException.
        ErrorType errorType = mapNettyToOutboundErrorType(t);
        RequestAttempts attempts = RequestAttempts.getFromSessionContext(context);
        if (errorType == OutboundErrorType.OTHER) {
            return new OutboundException(errorType, attempts, t);
        }
        return new OutboundException(errorType, attempts);
    }

    private ErrorType mapDirectErrorType(Throwable throwable) {
        ErrorType mapped = mapTimeoutAndConcurrencyErrorType(throwable);
        if (mapped != null) {
            return mapped;
        }

        return mapDirectErrorTypeByMessageKind(throwable);
    }

    private ErrorType mapDirectErrorTypeByMessageKind(Throwable throwable) {
        ErrorType mapped = mapOutboundErrorType(throwable);
        if (mapped != null) {
            return mapped;
        }

        if (isConnectionError(throwable)) {
            return OutboundErrorType.RESET_CONNECTION;
        }

        if (isHeaderListTooLarge(throwable)) {
            return OutboundErrorType.HEADER_FIELDS_TOO_LARGE;
        }

        return null;
    }

    private ErrorType mapTimeoutAndConcurrencyErrorType(Throwable throwable) {
        if (throwable instanceof ReadTimeoutException) {
            return OutboundErrorType.READ_TIMEOUT;
        }

        if (throwable instanceof OriginConcurrencyExceededException) {
            return OutboundErrorType.ORIGIN_CONCURRENCY_EXCEEDED;
        }

        return null;
    }

    private ErrorType mapOutboundErrorType(Throwable throwable) {
        if (throwable instanceof OriginConnectException originConnectException) {
            return originConnectException.getErrorType();
        }

        if (throwable instanceof OutboundException outboundException) {
            return outboundException.getOutboundErrorType();
        }

        return null;
    }

    private boolean isConnectionError(Throwable throwable) {
        return isConnectionResetByPeer(throwable) || throwable instanceof ClosedChannelException;
    }

    private boolean isHeaderListTooLarge(Throwable throwable) {
        return throwable instanceof HeaderListSizeException;
    }

    private boolean isConnectionResetByPeer(Throwable throwable) {
        if (!(throwable instanceof Errors.NativeIoException nativeIoException)) {
            return false;
        }

        if (nativeIoException.expectedErr() != Errors.ERRNO_ECONNRESET_NEGATIVE) {
            return false;
        }

        // This is a "Connection reset by peer" which we see fairly often happening when Origin servers are
        // overloaded.
        LOG.warn("ERRNO_ECONNRESET_NEGATIVE mapped to RESET_CONNECTION", throwable);
        return true;
    }

    private ErrorType mapCauseErrorType(Throwable cause) {
        if (cause instanceof IllegalStateException && cause.getMessage().contains("server")) {
            LOG.warn("IllegalStateException mapped to NO_AVAILABLE_SERVERS", cause);
            return OutboundErrorType.NO_AVAILABLE_SERVERS;
        }
        return OutboundErrorType.OTHER;
    }
}
