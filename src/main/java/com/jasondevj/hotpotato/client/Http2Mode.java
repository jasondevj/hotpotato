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

/**
 * Whether a {@link DefaultHttpClient} uses HTTP/2. Responses received over HTTP/2 report HTTP/2.0 as their protocol
 * version.
 *
 * @author Jason
 */
public enum Http2Mode {

    /**
     * HTTP/1.1 only (the default).
     */
    DISABLED,

    /**
     * HTTP/2 when the server agrees to it during the TLS handshake (ALPN), HTTP/1.1 otherwise. Cleartext connections
     * use HTTP/1.1. With a custom {@linkplain DefaultHttpClient#setSslContext SslContext}, ALPN must be configured on
     * it, offering "h2" and "http/1.1".
     */
    NEGOTIATED,

    /**
     * HTTP/2 only: cleartext connections start with HTTP/2 straight away ("h2c with prior knowledge"), so the server
     * must support it; TLS connections offer only "h2" through ALPN and fail if the server doesn't pick it.
     */
    PRIOR_KNOWLEDGE
}
