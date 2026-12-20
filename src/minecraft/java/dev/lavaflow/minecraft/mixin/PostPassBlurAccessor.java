package dev.lavaflow.minecraft.mixin;

import net.minecraft.client.renderer.PostPass;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/** 读 {@code PostPass} 的私有字段，供 {@code PostChainBlurMixin} 做原版 blur 链形状校验与路由。 */
@Mixin(PostPass.class)
public interface PostPassBlurAccessor {
    @Accessor("name")
    String lavaflow$name();

    @Accessor("outputTargetId")
    Identifier lavaflow$outputTargetId();

    @Accessor("inputs")
    List<PostPass.Input> lavaflow$inputs();
}
