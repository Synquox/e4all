package link.e4all.mixin;

import com.mojang.brigadier.CommandDispatcher;
import link.e4all.E4allClient;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Pre-26.4 Fabric command registration without requiring Fabric API
@Mixin(Commands.class)
public abstract class CommandsLegacyMixin {
    @Shadow
    public abstract CommandDispatcher<CommandSourceStack> getDispatcher();

    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void e4all$registerCommands(CallbackInfo ci) {
        E4allClient.registerCommands(this.getDispatcher());
    }
}
