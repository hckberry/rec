package dev.gamerecorder;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.text.Text;

public class GameRecorderClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(ClientCommandManager.literal("record")
                .then(ClientCommandManager.literal("on").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal(Recorder.start(ctx.getSource().getClient())));
                    return 1;
                }))
                .then(ClientCommandManager.literal("off").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal(Recorder.stop()));
                    return 1;
                }))
                .then(ClientCommandManager.literal("status").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal(Recorder.status()));
                    return 1;
                }))));
        ClientLifecycleEvents.CLIENT_STOPPING.register(c -> Recorder.stop());
    }
}
