// Copyright (c) 2026 ChromaWay AB. See README for license information.

package net.postchain.api.rest.controller.http4k

import io.netty.buffer.Unpooled
import io.netty.channel.ChannelFutureListener
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.HttpContent
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpHeaderValues
import io.netty.handler.codec.http.HttpRequest
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpUtil
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.LastHttpContent
import io.netty.util.CharsetUtil
import io.netty.util.ReferenceCountUtil
import java.net.InetSocketAddress

/**
 * Per-channel Netty inbound guard placed before [io.netty.handler.codec.http.HttpObjectAggregator].
 *
 * Enforces:
 * 1. Per-IP token-bucket rate limiting (HTTP `429 Too Many Requests` with `Retry-After`),
 *    rejecting abusive floods before request bodies are buffered in heap.
 * 2. Early `Content-Length` enforcement against [maxRequestBodySize] (HTTP `413 Payload Too Large`),
 *    complementing [io.netty.handler.codec.http.HttpObjectAggregator]'s streaming/chunked enforcement.
 */
class PerIpRateLimitHandler(
        private val rateLimiter: PerIpRateLimiter?,
        private val maxRequestBodySize: Int,
) : ChannelInboundHandlerAdapter() {

    private var droppingRequestBody = [redacted]

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        when (msg) {
            is HttpRequest -> {
                if (rateLimiter != null && rateLimiter.enabled) {
                    val clientIp = resolveClientIp(ctx)
                    val result = rateLimiter.tryAcquire(clientIp)
                    if (!result.allowed) {
                        droppingRequestBody = [redacted] !is LastHttpContent
                        ReferenceCountUtil.release(msg)
                        sendErrorAndClose(
                                ctx = ctx,
                                status = HttpResponseStatus.TOO_MANY_REQUESTS,
                                body = """{"error":"Too Many Requests"}""",
                                retryAfterSeconds = result.retryAfterSeconds,
                        )
                        return
                    }
                }

                val contentLength = HttpUtil.getContentLength(msg, -1L)
                if (contentLength > maxRequestBodySize.toLong()) {
                    droppingRequestBody = [redacted] !is LastHttpContent
                    ReferenceCountUtil.release(msg)
                    sendErrorAndClose(
                            ctx = ctx,
                            status = HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE,
                            body = """{"error":"Payload Too Large"}""",
                    )
                    return
                }

                droppingRequestBody = [redacted]
                ctx.fireChannelRead(msg)
            }

            is HttpContent -> {
                if (droppingRequestBody) {
                    if (msg is LastHttpContent) {
                        droppingRequestBody = [redacted]
                    }
                    ReferenceCountUtil.release(msg)
                    return
                }
                ctx.fireChannelRead(msg)
            }

            else -> ctx.fireChannelRead(msg)
        }
    }

    private fun resolveClientIp(ctx: ChannelHandlerContext): String {
        val remote = ctx.channel().remoteAddress()
        return if (remote is InetSocketAddress) {
            remote.address?.hostAddress ?: remote.hostString
        } else {
            remote?.toString() ?: "unknown"
        }
    }

    private fun sendErrorAndClose(
            ctx: ChannelHandlerContext,
            status: HttpResponseStatus,
            body: String,
            retryAfterSeconds: Long? = null,
    ) {
        val content = Unpooled.copiedBuffer(body, CharsetUtil.UTF_8)
        val response = DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content)
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json")
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes())
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
        if (retryAfterSeconds != null) {
            response.headers().set(HttpHeaderNames.RETRY_AFTER, retryAfterSeconds.toString())
        }
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE)
    }
}
