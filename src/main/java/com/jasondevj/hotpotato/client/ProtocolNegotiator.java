/*
 * Copyright 2026 Jason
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

package com.jasondevj.hotpotato.client;

import com.jasondevj.hotpotato.logging.Logger;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;

/**
 * Installs the connection for whichever protocol the TLS handshake negotiated (ALPN): HTTP/2 or HTTP/1.1.
 *
 * @author Jason
 */
final class ProtocolNegotiator extends ApplicationProtocolNegotiationHandler {

    private static final Logger LOG = Logger.getLogger(ProtocolNegotiator.class);

    private final DefaultHttpClient client;
    private final HostPool pool;
    private boolean installed;

    ProtocolNegotiator(DefaultHttpClient client, HostPool pool) {
        super(ApplicationProtocolNames.HTTP_1_1);
        this.client = client;
        this.pool = pool;
    }

    @Override
    protected void configurePipeline(ChannelHandlerContext ctx, String protocol) {
        if (ApplicationProtocolNames.HTTP_2.equals(protocol)) {
            ctx.pipeline().addLast("handler", Http2ClientConnection.create(this.pool, this.client, true));
        } else if (ApplicationProtocolNames.HTTP_1_1.equals(protocol) &&
                   (this.client.getHttp2Mode() != Http2Mode.PRIOR_KNOWLEDGE)) {
            ctx.pipeline().addLast("handler", this.client.newHttp1Connection(this.pool, false));
        } else {
            LOG.debug("{}:{} negotiated {}, which this client does not use.", this.pool.host, this.pool.port, protocol);
            ctx.close();
            return;
        }
        this.installed = true;
    }

    @Override
    protected void handshakeFailure(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("TLS handshake with {}:{} failed.", cause, this.pool.host, this.pool.port);
        this.giveUp(ctx);
    }

    /**
     * After a failed handshake Netty removes this handler from the pipeline, so it may never see the channel close.
     */
    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        if (!this.installed) {
            this.giveUp(ctx);
        }
        super.handlerRemoved(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (!this.installed) {
            this.giveUp(ctx);
        }
        super.channelInactive(ctx);
    }

    /**
     * No connection got to carry a request: same as failing to connect.
     */
    private void giveUp(ChannelHandlerContext ctx) {
        if (!this.installed) {
            this.installed = true;
            this.pool.connectFailed();
        }
        ctx.close();
    }
}
