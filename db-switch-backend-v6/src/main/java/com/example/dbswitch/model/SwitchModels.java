package com.example.dbswitch.model;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/** Result objects returned by the sync / validation / switch services. */
public final class SwitchModels {

    private SwitchModels() {
    }

    public record Step(String name, String status, String detail, long durationMs) {
    }

    public record TableSummary(String table, int sourceRows, int inserted, int updated,
                               int unchanged, int deleted) {
    }

    public record SyncSummary(List<TableSummary> tables) {
        public String describe() {
            if (tables.isEmpty()) {
                return "Nothing to copy, no rows were changed since the last switch";
            }
            int ins = tables.stream().mapToInt(TableSummary::inserted).sum();
            int upd = tables.stream().mapToInt(TableSummary::updated).sum();
            int same = tables.stream().mapToInt(TableSummary::unchanged).sum();
            int del = tables.stream().mapToInt(TableSummary::deleted).sum();
            String changed = tables.stream()
                    .filter(t -> t.inserted() + t.updated() + t.deleted() > 0)
                    .map(t -> t.table() + " (+" + t.inserted() + " ~" + t.updated() + " -" + t.deleted() + ")")
                    .collect(Collectors.joining(", "));
            return ins + " added, " + upd + " updated, " + del + " deleted, " + same + " already identical"
                    + " in " + tables.size() + " table(s)" + (changed.isEmpty() ? "" : ". Copied: " + changed);
        }
    }

    public record TableCheck(String table, int sourceRows, int targetRows, int missing,
                             int extra, int changed, boolean ok) {
    }

    public record ValidationResult(boolean valid, List<TableCheck> checks) {
        public String describe() {
            if (valid) {
                int rows = checks.stream().mapToInt(TableCheck::sourceRows).sum();
                return "All " + checks.size() + " tables match (" + rows + " rows in total)";
            }
            return checks.stream().filter(c -> !c.ok())
                    .map(c -> c.table() + ": " + c.sourceRows() + " rows in source vs " + c.targetRows()
                            + " in target (missing " + c.missing() + ", extra " + c.extra()
                            + ", changed " + c.changed() + ")")
                    .collect(Collectors.joining("; "));
        }
    }

    public record SwitchResult(boolean success, String from, String to, String message,
                               List<Step> steps, SyncSummary sync, ValidationResult validation,
                               long durationMs, LocalDateTime at) {
    }
}
