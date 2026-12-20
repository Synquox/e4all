package link.e4all.mixin;

import link.e4all.TicketSmuggler;
import link.e4all.p2p.ConnectionCode;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerAddress.class)
public class ServerAddressMixin implements TicketSmuggler {
    @Unique
    private String e4mc$smuggledTicket = null;

    @Override
    public void e4mc$setSmuggledTicket(String ticket) {
        e4mc$smuggledTicket = ticket;
    }

    @Override
    public String e4mc$getSmuggledTicket() {
        return e4mc$smuggledTicket;
    }

    // capture raw host before IDN.toASCII chokes on long v1_ tickets
    @Inject(method = {"parseString", "m_171864_"}, at = @At("RETURN"), require = 0)
    private static void e4all$captureTicketOnParse(String input, CallbackInfoReturnable<ServerAddress> cir) {
        ServerAddress address = cir.getReturnValue();
        if (address == null || input == null || input.isEmpty()) {
            return;
        }
        ConnectionCode.Parsed parsed = ConnectionCode.parse(input);
        if (parsed.kind() == ConnectionCode.Kind.LONG_DIRECT
                && parsed.irohTicket() != null && !parsed.irohTicket().isBlank()) {
            ((TicketSmuggler) (Object) address).e4mc$setSmuggledTicket(parsed.irohTicket());
        }
    }
}

