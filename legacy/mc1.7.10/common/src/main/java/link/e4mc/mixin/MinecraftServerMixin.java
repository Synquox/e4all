package link.e4mc.mixin;

import link.e4mc.E4mcClient;
import link.e4mc.ServerTaskScheduler;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin implements ServerTaskScheduler {
    @Unique
    private final Queue<Runnable> e4all$scheduledTasks = new ConcurrentLinkedQueue<Runnable>();

    @Override
    public void e4all$scheduleServerTask(Runnable task) {
        if (task != null) {
            e4all$scheduledTasks.add(task);
        }
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void e4all$runScheduledTasks(CallbackInfo ci) {
        Runnable task;
        while ((task = e4all$scheduledTasks.poll()) != null) {
            try {
                task.run();
            } catch (Throwable t) {
                E4mcClient.LOGGER.warn("e4all: scheduled server task failed", t);
            }
        }
    }
}
