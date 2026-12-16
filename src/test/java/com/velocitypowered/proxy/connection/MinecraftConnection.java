package com.velocitypowered.proxy.connection;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import java.net.SocketAddress;
import java.util.function.Consumer;

/** 模拟 Velocity 在构造时缓存地址、激活时读取地址的行为，仅用于测试。 */
public final class MinecraftConnection extends ChannelInboundHandlerAdapter {
    private SocketAddress remoteAddress;
    private final Consumer<SocketAddress> onActive;

    public MinecraftConnection(Channel channel, Consumer<SocketAddress> onActive) {
        this.remoteAddress = channel.remoteAddress();
        this.onActive = onActive;
    }

    @Override public void channelActive(ChannelHandlerContext ctx) {
        onActive.accept(remoteAddress);
        ctx.fireChannelActive();
    }
}
