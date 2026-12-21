package com.mcit.service;

import com.mcit.exception.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RestoreProgressService {
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ThreadLocal<Job> active = new ThreadLocal<>();
    private final java.util.concurrent.ScheduledExecutorService updates = java.util.concurrent.Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task,"restore-progress");thread.setDaemon(true);return thread;
    });
    @jakarta.annotation.PreDestroy public void close() { updates.shutdownNow(); }
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(String id,String owner) throws IOException {
        Job job=owned(id,owner);
        var emitter=new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(24*60*60*1000L);
        // Authenticate once before restore starts. Updates never read tables locked by pg_restore.
        emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event().name("progress").data(job.snapshot));
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>> task=new java.util.concurrent.atomic.AtomicReference<>();
        Runnable cancel=()->{var future=task.get();if(future!=null)future.cancel(false);};
        emitter.onCompletion(cancel);emitter.onTimeout(cancel);emitter.onError(error->cancel.run());
        task.set(updates.scheduleAtFixedRate(()->{
            try {
                Snapshot snapshot=job.snapshot;
                emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event().name("progress").data(snapshot));
                if(snapshot.finished()){emitter.complete();cancel.run();}
            } catch(Exception e){cancel.run();emitter.completeWithError(e);}
        },1,1,java.util.concurrent.TimeUnit.SECONDS));
        return emitter;
    }
    public synchronized String create(String owner) {
        Instant oldest = Instant.now().minus(Duration.ofHours(24));
        jobs.entrySet().removeIf(entry -> entry.getValue().snapshot.updatedAt().isBefore(oldest));
        if (jobs.size() >= 100) throw new IllegalStateException("Too many restore sessions. Please try again later.");
        String id = UUID.randomUUID().toString();
        jobs.put(id, new Job(id, owner));
        return id;
    }
    private Job owned(String id, String owner) {
        Job job = jobs.get(id);
        if (job == null || !Objects.equals(job.owner, owner)) throw new ResourceNotFoundException("Restore progress session not found.");
        return job;
    }
    public Snapshot get(String id, String owner) { return owned(id, owner).snapshot; }
    public boolean isTracking() { return active.get() != null; }
    public <T> T track(String id, String owner, Operation<T> operation) throws IOException, InterruptedException {
        Job job = owned(id, owner);
        synchronized(job) {
            if(job.claimed) throw new IllegalStateException("This restore session has already been used.");
            job.claimed = true;
        }
        active.set(job);
        try {
            update("QUEUED", null, 0, 0);
            T result = operation.run();
            job.snapshot = new Snapshot(id, "COMPLETED", 100, 0, 0, true, false,
                    result instanceof String message ? message : null, job.startedAt, Instant.now(), Instant.now());
            return result;
        } catch (IOException | InterruptedException | RuntimeException e) {
            job.snapshot = new Snapshot(id, "FAILED", null, 0, 0, true, true, e.getMessage(), job.startedAt, Instant.now(), Instant.now());
            throw e;
        } finally { active.remove(); }
    }
    public void update(String stage, Integer percent, long completed, long total) {
        Job job = active.get();
        if (job != null) {
            Instant now = Instant.now();
            Instant stageStartedAt = stage.equals(job.snapshot.stage()) ? job.snapshot.stageStartedAt() : now;
            job.snapshot = new Snapshot(job.id, stage, percent, completed, total, false, false,
                    null, job.startedAt, now, stageStartedAt);
        }
    }
    public record Snapshot(String id, String stage, Integer percent, long completed, long total,
                           boolean finished, boolean failed, String message, Instant startedAt, Instant updatedAt,
                           Instant stageStartedAt) {}
    private static class Job {
        final String id, owner; final Instant startedAt=Instant.now(); boolean claimed;
        volatile Snapshot snapshot;
        Job(String id,String owner) { this.id=id;this.owner=owner;snapshot=new Snapshot(id,"WAITING",null,0,0,false,false,null,startedAt,startedAt,startedAt); }
    }
    @FunctionalInterface public interface Operation<T> { T run() throws IOException, InterruptedException; }
    @FunctionalInterface public interface RestoreOperation extends Operation<String> {}
}
