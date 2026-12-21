package me.cortex.voxy.client.core.rendering.hierachical;

import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.vk.VkCaptureBudget;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.Pair;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Exercise capture handoffs without a game, graphics context or mock GPU fence. */
public final class CaptureWorkTest {
    public static void verify() throws Exception {
        int workers = 4;
        var started = new CountDownLatch(workers);
        var release = new CountDownLatch(1);
        var nodes = new AtomicInteger();
        // Use the actual service permit and reservation protocol. Replace the mesh worker
        // with a callback paused after dequeue and before forwarding its first result.
        var manager = new ServiceManager(ignored -> {}) {
            Service worker;
            @Override public Service createService(Supplier<Pair<Runnable, Runnable>> factory, long weight, String name) {
                return worker = super.createService(() -> new Pair<>(() -> {
                    started.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("capture probe timed out");
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    nodes.incrementAndGet();
                }, () -> {}), weight, name, null);
            }
        };
        var meshes = new RenderGenerationService(null, null, manager, false);
        try (var pool = Executors.newFixedThreadPool(workers)) {
            var jobs = new java.util.ArrayList<CompletableFuture<Integer>>();
            for (int i = 0; i < workers; i++) manager.worker.execute();
            if (!meshes.hasPendingWork()) throw new AssertionError("missed queued mesh");
            try {
                for (int i = 0; i < workers; i++) jobs.add(CompletableFuture.supplyAsync(manager::tryRunAJob, pool));
                if (!started.await(5, TimeUnit.SECONDS)) throw new AssertionError("worker never started");
                var budget = new VkCaptureBudget();
                for (int i = 0; i < 2; i++) {
                    if (manager.worker.numJobs() != 0 || meshes.getTaskCount() != 0 || !meshes.hasPendingWork())
                        throw new AssertionError("capture missed a reserved mesh with empty queues");
                    if (!budget.nextBatch(meshes::hasPendingWork)) throw new AssertionError("stopped before publication");
                    budget.afterCallbacks(meshes.hasPendingWork());
                }
                if (budget.settled()) throw new AssertionError("settled with four busy workers");
            } finally {
                release.countDown();
            }
            for (var job : jobs) {
                if (job.get(5, TimeUnit.SECONDS) != 0) throw new AssertionError("mesh worker failed");
            }
            if (meshes.hasPendingWork() || nodes.get() != workers)
                throw new AssertionError("mesh results did not reach the node queue");
            AsyncNodeManager.finishBatch(nodes, workers, () -> {
                if (nodes.get() != workers) throw new AssertionError("node batch disappeared before publication");
                nodes.incrementAndGet(); // another request arrived during a merge
            });
            if (nodes.get() != 1) throw new AssertionError("new request lost during publication");
            AsyncNodeManager.finishBatch(nodes, 1, () -> {});
            if (nodes.get() != 0) throw new AssertionError("capture stayed busy after publication");
        } finally {
            meshes.shutdown();
            manager.shutdown();
        }
    }
}
