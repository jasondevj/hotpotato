/*
 * Copyright 2010 Bruno de Carvalho
 * Copyright 2026 Jason (modifications)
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

package com.jasondevj.hotpotato.client.factory;

import com.jasondevj.hotpotato.client.DefaultHttpClient;
import com.jasondevj.hotpotato.client.Http2Mode;
import com.jasondevj.hotpotato.client.HttpClient;
import com.jasondevj.hotpotato.client.Transport;
import io.netty.handler.ssl.SslContext;

/**
 * Produces identically configured {@link DefaultHttpClient}s. Every option has the same meaning and default as the
 * corresponding {@link DefaultHttpClient} setter, and is validated by it when {@link #getClient()} is called.
 *
 * @author <a href="http://bruno.biasedbit.com/">Bruno de Carvalho</a>
 * @author Jason
 */
public class DefaultHttpClientFactory implements HttpClientFactory {

    // configuration --------------------------------------------------------------------------------------------------

    private boolean useSsl;
    private SslContext sslContext;
    private boolean verifyHostname;
    private boolean autoInflate;
    private int requestChunkSize;
    private int maxReadSize;
    private boolean aggregateResponseChunks;
    private int connectionTimeoutInMillis;
    private int idleConnectionTimeoutInMillis;
    private int requestTimeoutInMillis;
    private int timeoutResolutionMillis;
    private int maxConnectionsPerHost;
    private int maxQueuedRequests;
    private boolean pipelining;
    private Http2Mode http2Mode;
    private int maxRequestsInPipeline;
    private boolean allowNonIdempotentPipelining;
    private boolean restoreNonIdempotentOperations;
    private int maxRequestRetries;
    private int ioThreads;
    private Transport transport;
    private boolean cleanupInactiveHostContexts;

    private int awaitSpinMicros;

    private boolean busyPollIo;

    // constructors ---------------------------------------------------------------------------------------------------

    public DefaultHttpClientFactory() {
        DefaultHttpClient defaults = new DefaultHttpClient();
        this.busyPollIo = defaults.isBusyPollIo();
        this.awaitSpinMicros = defaults.getAwaitSpinMicros();
        this.useSsl = defaults.isUseSsl();
        this.sslContext = defaults.getSslContext();
        this.verifyHostname = defaults.isVerifyHostname();
        this.autoInflate = defaults.isAutoInflate();
        this.requestChunkSize = defaults.getRequestChunkSize();
        this.maxReadSize = defaults.getMaxReadSize();
        this.aggregateResponseChunks = defaults.isAggregateResponseChunks();
        this.connectionTimeoutInMillis = defaults.getConnectionTimeoutInMillis();
        this.idleConnectionTimeoutInMillis = defaults.getIdleConnectionTimeoutInMillis();
        this.requestTimeoutInMillis = defaults.getRequestTimeoutInMillis();
        this.timeoutResolutionMillis = defaults.getTimeoutResolutionMillis();
        this.maxConnectionsPerHost = defaults.getMaxConnectionsPerHost();
        this.maxQueuedRequests = defaults.getMaxQueuedRequests();
        this.pipelining = defaults.isPipelining();
        this.http2Mode = defaults.getHttp2Mode();
        this.maxRequestsInPipeline = defaults.getMaxRequestsInPipeline();
        this.allowNonIdempotentPipelining = defaults.isAllowNonIdempotentPipelining();
        this.restoreNonIdempotentOperations = defaults.isRestoreNonIdempotentOperations();
        this.maxRequestRetries = defaults.getMaxRequestRetries();
        this.ioThreads = defaults.getIoThreads();
        this.transport = defaults.getTransport();
        this.cleanupInactiveHostContexts = defaults.isCleanupInactiveHostContexts();
    }

    // HttpClientFactory ----------------------------------------------------------------------------------------------

    @Override
    public HttpClient getClient() {
        DefaultHttpClient client = new DefaultHttpClient();
        client.setUseSsl(this.useSsl);
        client.setSslContext(this.sslContext);
        client.setVerifyHostname(this.verifyHostname);
        client.setAutoInflate(this.autoInflate);
        client.setRequestChunkSize(this.requestChunkSize);
        client.setMaxReadSize(this.maxReadSize);
        client.setAggregateResponseChunks(this.aggregateResponseChunks);
        client.setConnectionTimeoutInMillis(this.connectionTimeoutInMillis);
        client.setIdleConnectionTimeoutInMillis(this.idleConnectionTimeoutInMillis);
        client.setRequestTimeoutInMillis(this.requestTimeoutInMillis);
        client.setTimeoutResolutionMillis(this.timeoutResolutionMillis);
        client.setMaxConnectionsPerHost(this.maxConnectionsPerHost);
        client.setMaxQueuedRequests(this.maxQueuedRequests);
        client.setPipelining(this.pipelining);
        client.setHttp2Mode(this.http2Mode);
        client.setMaxRequestsInPipeline(this.maxRequestsInPipeline);
        client.setAllowNonIdempotentPipelining(this.allowNonIdempotentPipelining);
        client.setRestoreNonIdempotentOperations(this.restoreNonIdempotentOperations);
        client.setMaxRequestRetries(this.maxRequestRetries);
        client.setIoThreads(this.ioThreads);
        client.setTransport(this.transport);
        client.setCleanupInactiveHostContexts(this.cleanupInactiveHostContexts);
        client.setAwaitSpinMicros(this.awaitSpinMicros);
        client.setBusyPollIo(this.busyPollIo);
        return client;
    }

    // getters & setters ----------------------------------------------------------------------------------------------

    public boolean isUseSsl() {
        return this.useSsl;
    }

    public void setUseSsl(boolean useSsl) {
        this.useSsl = useSsl;
    }

    public SslContext getSslContext() {
        return this.sslContext;
    }

    public void setSslContext(SslContext sslContext) {
        this.sslContext = sslContext;
    }

    public boolean isVerifyHostname() {
        return this.verifyHostname;
    }

    public void setVerifyHostname(boolean verifyHostname) {
        this.verifyHostname = verifyHostname;
    }

    public boolean isAutoInflate() {
        return this.autoInflate;
    }

    public void setAutoInflate(boolean autoInflate) {
        this.autoInflate = autoInflate;
    }

    public int getRequestChunkSize() {
        return this.requestChunkSize;
    }

    public void setRequestChunkSize(int requestChunkSize) {
        this.requestChunkSize = requestChunkSize;
    }

    public boolean isAggregateResponseChunks() {
        return this.aggregateResponseChunks;
    }

    public void setAggregateResponseChunks(boolean aggregateResponseChunks) {
        this.aggregateResponseChunks = aggregateResponseChunks;
    }

    public int getConnectionTimeoutInMillis() {
        return this.connectionTimeoutInMillis;
    }

    public void setConnectionTimeoutInMillis(int connectionTimeoutInMillis) {
        this.connectionTimeoutInMillis = connectionTimeoutInMillis;
    }

    public int getRequestTimeoutInMillis() {
        return this.requestTimeoutInMillis;
    }

    public void setRequestTimeoutInMillis(int requestTimeoutInMillis) {
        this.requestTimeoutInMillis = requestTimeoutInMillis;
    }

    public int getTimeoutResolutionMillis() {
        return this.timeoutResolutionMillis;
    }

    public void setTimeoutResolutionMillis(int timeoutResolutionMillis) {
        this.timeoutResolutionMillis = timeoutResolutionMillis;
    }

    public int getMaxConnectionsPerHost() {
        return this.maxConnectionsPerHost;
    }

    public void setMaxConnectionsPerHost(int maxConnectionsPerHost) {
        this.maxConnectionsPerHost = maxConnectionsPerHost;
    }

    public int getMaxQueuedRequests() {
        return this.maxQueuedRequests;
    }

    public void setMaxQueuedRequests(int maxQueuedRequests) {
        this.maxQueuedRequests = maxQueuedRequests;
    }

    public int getMaxReadSize() {
        return this.maxReadSize;
    }

    public void setMaxReadSize(int maxReadSize) {
        this.maxReadSize = maxReadSize;
    }

    public int getIdleConnectionTimeoutInMillis() {
        return this.idleConnectionTimeoutInMillis;
    }

    public void setIdleConnectionTimeoutInMillis(int idleConnectionTimeoutInMillis) {
        this.idleConnectionTimeoutInMillis = idleConnectionTimeoutInMillis;
    }

    public Http2Mode getHttp2Mode() {
        return this.http2Mode;
    }

    public void setHttp2Mode(Http2Mode http2Mode) {
        this.http2Mode = http2Mode;
    }

    public boolean isPipelining() {
        return this.pipelining;
    }

    public void setPipelining(boolean pipelining) {
        this.pipelining = pipelining;
    }

    public int getMaxRequestsInPipeline() {
        return this.maxRequestsInPipeline;
    }

    public void setMaxRequestsInPipeline(int maxRequestsInPipeline) {
        this.maxRequestsInPipeline = maxRequestsInPipeline;
    }

    public boolean isAllowNonIdempotentPipelining() {
        return this.allowNonIdempotentPipelining;
    }

    public void setAllowNonIdempotentPipelining(boolean allowNonIdempotentPipelining) {
        this.allowNonIdempotentPipelining = allowNonIdempotentPipelining;
    }

    public boolean isRestoreNonIdempotentOperations() {
        return this.restoreNonIdempotentOperations;
    }

    public void setRestoreNonIdempotentOperations(boolean restoreNonIdempotentOperations) {
        this.restoreNonIdempotentOperations = restoreNonIdempotentOperations;
    }

    public int getMaxRequestRetries() {
        return this.maxRequestRetries;
    }

    public void setMaxRequestRetries(int maxRequestRetries) {
        this.maxRequestRetries = maxRequestRetries;
    }

    public int getIoThreads() {
        return this.ioThreads;
    }

    public void setIoThreads(int ioThreads) {
        this.ioThreads = ioThreads;
    }

    public Transport getTransport() {
        return this.transport;
    }

    public void setTransport(Transport transport) {
        this.transport = transport;
    }

    public boolean isCleanupInactiveHostContexts() {
        return this.cleanupInactiveHostContexts;
    }

    public void setCleanupInactiveHostContexts(boolean cleanupInactiveHostContexts) {
        this.cleanupInactiveHostContexts = cleanupInactiveHostContexts;
    }

    public int getAwaitSpinMicros() {
        return this.awaitSpinMicros;
    }

    public void setAwaitSpinMicros(int awaitSpinMicros) {
        this.awaitSpinMicros = awaitSpinMicros;
    }

    public boolean isBusyPollIo() {
        return this.busyPollIo;
    }

    public void setBusyPollIo(boolean busyPollIo) {
        this.busyPollIo = busyPollIo;
    }
}
