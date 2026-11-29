package link.e4mc.mixin.ornithe;

import link.e4mc.E4mcClient;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ServerCommandManager;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerCommandManager.class)
public abstract class ServerCommandManagerMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$registerCommands(MinecraftServer server, CallbackInfo ci) {
        ServerCommandManager manager = (ServerCommandManager) (Object) this;
        for (CommandBase command : E4mcClient.commands()) {
            manager.registerCommand(command);
        }
    }
}
