package net.minecraft.util.io.netty.channel;

/** 1.7.10 服务端中重定位的监听结果。 */
public interface ChannelFuture {
    ServerChannel channel();
}
