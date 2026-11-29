package link.e4all.mixin;

import com.mojang.brigadier.CommandDispatcher;
import link.e4all.E4allClient;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// 26.4+ Fabric command registration without requiring Fabric API
@Mixin(Commands.class)
public class CommandsModernMixin {
    @Inject(method = "registerVanillaCommands", at = @At("TAIL"), require = 0)
    private static void e4all$registerCommands(
            CommandDispatcher<CommandSourceStack> dispatcher,
            Commands.CommandSelection selection,
            CommandBuildContext context,
            CallbackInfo ci) {
        E4allClient.registerCommands(dispatcher);
    }
}
