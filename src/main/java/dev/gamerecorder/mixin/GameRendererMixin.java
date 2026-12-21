package dev.gamerecorder.mixin;

import dev.gamerecorder.Recorder;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.RenderTickCounter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class GameRendererMixin {
    // End of GameRenderer.render: the main framebuffer now holds the finished frame (world + HUD + GUI).
    @Inject(method = "render", at = @At("RETURN"))
    private void gamerecorder$capture(RenderTickCounter tickCounter, boolean tick, CallbackInfo ci) {
        Recorder.onFrame(MinecraftClient.getInstance());
    }
}
