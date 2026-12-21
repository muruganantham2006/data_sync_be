package com.example.dbswitch.service;

import com.example.dbswitch.model.Errors;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

@Component
public class WriteGate {

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    private final AtomicBoolean switching = new AtomicBoolean(false);

    public <T> T write(Supplier<T> action) {
        if (switching.get()) {
            throw new Errors.SwitchInProgress(
                    "Database switch in progress. Writes are paused for a moment, please retry.");
        }
        lock.readLock().lock();
        try {
            return action.get();
        } finally {
            lock.readLock().unlock();
        }
    }

    public boolean beginSwitch(long timeoutSeconds) throws InterruptedException {
        if (!switching.compareAndSet(false, true)) {
            throw new Errors.SwitchInProgress("Another switch is already in progress");
        }
        try {
            if (!lock.writeLock().tryLock(timeoutSeconds, TimeUnit.SECONDS)) {
                switching.set(false);
                return false;
            }
            return true;
        } catch (InterruptedException e) {
            switching.set(false);
            throw e;
        }
    }

    public void endSwitch() {
        switching.set(false);
        lock.writeLock().unlock();
    }

    public boolean isSwitching() {
        return switching.get();
    }
}
