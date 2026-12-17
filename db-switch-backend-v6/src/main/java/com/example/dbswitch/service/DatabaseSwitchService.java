package com.example.dbswitch.service;

import com.example.dbswitch.config.DatabaseRouter;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.SwitchModels.Step;
import com.example.dbswitch.model.SwitchModels.SwitchResult;
import com.example.dbswitch.model.SwitchModels.SyncSummary;
import com.example.dbswitch.model.SwitchModels.ValidationResult;
import com.example.dbswitch.service.DataSyncService.Snapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Orchestrates one production switch (A to B, or B to A):
 * identify active, pause writes, fetch the changed rows, sync (upsert), validate, switch, resume.
 * With full = true every table is copied instead of only the changed rows (repair mode).
 * If anything fails before the switch, the old database stays live and the change log is kept.
 */
@Service
public class DatabaseSwitchService {

    private static final Logger log = LoggerFactory.getLogger(DatabaseSwitchService.class);

    private final DatabaseRouter router;
    private final DataSyncService syncService;
    private final SyncValidationService validationService;
    private final WriteGate gate;
    private final long lockTimeoutSeconds;
    private final List<SwitchResult> history = new ArrayList<>();

    public DatabaseSwitchService(DatabaseRouter router, DataSyncService syncService,
                                 SyncValidationService validationService, WriteGate gate,
                                 @Value("${app.switch.lock-timeout-seconds:30}") long lockTimeoutSeconds) {
        this.router = router;
        this.syncService = syncService;
        this.validationService = validationService;
        this.gate = gate;
        this.lockTimeoutSeconds = lockTimeoutSeconds;
    }

    public SwitchResult switchToOther() {
        return switchToOther(false);
    }

    public SwitchResult switchToOther(boolean full) {
        long begin = System.currentTimeMillis();
        List<Step> steps = new ArrayList<>();

        // 1. Identify the currently active database
        long t = System.currentTimeMillis();
        DbName source = router.getActive();
        DbName target = source.other();
        steps.add(step("Identify active database", "OK",
                source.label() + " is LIVE, " + target.label() + " is the switch target"
                        + (full ? " (full copy mode)" : ""), t));

        SyncSummary summary = null;
        ValidationResult validation = null;
        boolean success = false;
        boolean locked = false;
        String message;

        try {
            // 2. Stop new writes and let running transactions finish
            t = System.currentTimeMillis();
            if (!gate.beginSwitch(lockTimeoutSeconds)) {
                steps.add(step("Pause writes", "FAILED",
                        "Running transactions did not finish within " + lockTimeoutSeconds + " seconds", t));
                throw new IllegalStateException("Could not pause writes in time");
            }
            locked = true;
            steps.add(step("Pause writes", "OK",
                    "New writes blocked and running transactions completed", t));

            // 3. Fetch only the rows that changed (or everything in full mode)
            t = System.currentTimeMillis();
            Snapshot snapshot = syncService.fetch(source, full);
            steps.add(step((full ? "Read all data from " : "Read changed rows from ") + source.label(),
                    "OK", snapshot.describe(), t));

            // 4 + 5. Synchronize: update existing rows, insert new rows, delete removed rows
            t = System.currentTimeMillis();
            summary = syncService.apply(target, snapshot);
            steps.add(step("Synchronize into " + target.label(), "OK", summary.describe(), t));

            // 6. Validate
            t = System.currentTimeMillis();
            validation = validationService.validate(source, target, snapshot);
            if (!validation.valid()) {
                steps.add(step("Validate synchronization", "FAILED", validation.describe()
                        + (full ? "" : ". Use the full copy option to repair the difference"), t));
                throw new IllegalStateException("Validation failed, " + target.label() + " was not activated");
            }
            steps.add(step("Validate synchronization", "OK", validation.describe(), t));

            // 7. Switch application traffic
            t = System.currentTimeMillis();
            router.setActive(target);
            steps.add(step("Switch traffic to " + target.label(), "OK",
                    target.label() + " is now LIVE", t));

            // The old live database has nothing left to send, so forget its changes
            t = System.currentTimeMillis();
            try {
                router.store(source).clearChanges();
                steps.add(step("Mark changes as synced", "OK", "Change log of " + source.label() + " cleared", t));
            } catch (Exception e) {
                log.warn("Could not clear change log", e);
                steps.add(step("Mark changes as synced", "OK",
                        "Could not clear the change log (" + e.getMessage() + "). The same rows will be copied again next time, which is harmless", t));
            }

            success = true;
            message = "Switched from " + source.label() + " to " + target.label();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Switch failed", e);
            boolean failedStepShown = steps.stream().anyMatch(s -> "FAILED".equals(s.status()));
            if (!failedStepShown) {
                steps.add(step("Switch aborted", "FAILED", String.valueOf(e.getMessage()),
                        System.currentTimeMillis()));
            }
            message = "Switch failed. " + router.getActive().label() + " stays LIVE. Reason: " + e.getMessage();
        } finally {
            if (locked) {
                // 8. Resume normal operations
                long r = System.currentTimeMillis();
                gate.endSwitch();
                steps.add(step("Resume write operations", "OK",
                        router.getActive().label() + " is accepting orders and updates", r));
            }
        }

        SwitchResult result = new SwitchResult(success, source.name(), target.name(), message, steps,
                summary, validation, System.currentTimeMillis() - begin, LocalDateTime.now().withNano(0));
        synchronized (history) {
            history.add(0, result);
            if (history.size() > 20) {
                history.remove(history.size() - 1);
            }
        }
        return result;
    }

    public List<SwitchResult> history() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    private Step step(String name, String status, String detail, long startedAt) {
        return new Step(name, status, detail, System.currentTimeMillis() - startedAt);
    }
}
