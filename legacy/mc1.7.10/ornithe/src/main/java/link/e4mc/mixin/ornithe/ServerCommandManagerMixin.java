package link.e4mc.mixin.ornithe;

import link.e4mc.E4mcClient;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ServerCommandManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerCommandManager.class)
public abstract class ServerCommandManagerMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void e4all$registerCommands(CallbackInfo ci) {
        ServerCommandManager manager = (ServerCommandManager) (Object) this;
        for (CommandBase command : E4mcClient.commands()) {
            manager.registerCommand(command);
        }
    }
}
