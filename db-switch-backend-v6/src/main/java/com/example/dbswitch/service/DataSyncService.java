package com.example.dbswitch.service;

import com.example.dbswitch.config.DatabaseRouter;
import com.example.dbswitch.model.Change;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.Entities;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.SwitchModels.SyncSummary;
import com.example.dbswitch.model.SwitchModels.TableSummary;
import com.example.dbswitch.store.DataStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Copies data from the live database into the inactive one (MySQL to MongoDB or MongoDB to MySQL).
 * Normal mode copies ONLY the rows that were added, edited or deleted since the last switch
 * (taken from the change log). Full mode copies every table and removes rows missing in the source.
 */
@Service
public class DataSyncService {

    /** upserts = rows to add or update, deletes = ids to remove. Both are keyed by table name. */
    public record Snapshot(boolean full, Map<String, List<Map<String, Object>>> upserts,
                           Map<String, List<Long>> deletes) {
        public int savedRows() {
            return upserts.values().stream().mapToInt(List::size).sum();
        }

        public int deletedRows() {
            return deletes.values().stream().mapToInt(List::size).sum();
        }

        public String describe() {
            if (full) {
                return "full copy: " + savedRows() + " rows from " + Entities.ALL.size() + " tables";
            }
            long tables = Entities.ALL.stream()
                    .filter(d -> !upserts.get(d.name()).isEmpty() || !deletes.get(d.name()).isEmpty()).count();
            if (savedRows() + deletedRows() == 0) {
                return "no changed rows";
            }
            return savedRows() + " added/edited and " + deletedRows() + " deleted rows in " + tables + " table(s)";
        }
    }

    private final DatabaseRouter router;

    public DataSyncService(DatabaseRouter router) {
        this.router = router;
    }

    public Snapshot fetch(DbName source, boolean full) {
        DataStore store = router.store(source);
        return store.inTransaction(() -> {
            Map<String, List<Map<String, Object>>> upserts = new LinkedHashMap<>();
            Map<String, List<Long>> deletes = new LinkedHashMap<>();
            for (EntityDef def : Entities.ALL) {
                upserts.put(def.name(), new ArrayList<>());
                deletes.put(def.name(), new ArrayList<>());
            }
            if (full) {
                for (EntityDef def : Entities.ALL) {
                    upserts.get(def.name()).addAll(store.findAll(def));
                }
            } else {
                for (Change change : store.readChanges()) {
                    EntityDef def = Entities.get(change.entity());
                    Map<String, Object> row = change.deleted() ? null : store.findById(def, change.id()).orElse(null);
                    if (row != null) {
                        upserts.get(def.name()).add(row);
                    } else {
                        deletes.get(def.name()).add(change.id());
                    }
                }
            }
            return new Snapshot(full, upserts, deletes);
        });
    }

    public SyncSummary apply(DbName target, Snapshot snapshot) {
        DataStore store = router.store(target);
        return store.inTransaction(() -> {
            List<TableSummary> summaries = new ArrayList<>();
            for (EntityDef def : Entities.ALL) {
                List<Map<String, Object>> rows = snapshot.upserts().get(def.name());
                List<Long> deleteIds = snapshot.deletes().get(def.name());
                if (!snapshot.full() && rows.isEmpty() && deleteIds.isEmpty()) {
                    continue;
                }
                summaries.add(syncTable(store, def, rows, deleteIds, snapshot.full()));
            }
            return new SyncSummary(summaries);
        });
    }

    private TableSummary syncTable(DataStore store, EntityDef def, List<Map<String, Object>> rows,
                                   List<Long> deleteIds, boolean full) {
        // what the target has right now for the rows we care about
        Map<Long, Map<String, Object>> existing = new LinkedHashMap<>();
        if (full) {
            for (Map<String, Object> row : store.findAll(def)) {
                existing.put((Long) row.get("id"), row);
            }
        } else {
            List<Long> ids = new ArrayList<>(deleteIds);
            for (Map<String, Object> row : rows) {
                ids.add((Long) row.get("id"));
            }
            for (Long id : ids) {
                Map<String, Object> current = store.findById(def, id).orElse(null);
                if (current != null) {
                    existing.put(id, current);
                }
            }
        }

        Set<Long> sourceIds = new HashSet<>();
        List<Map<String, Object>> changes = new ArrayList<>();
        int inserted = 0;
        int updated = 0;
        int unchanged = 0;
        for (Map<String, Object> row : rows) {
            Long id = (Long) row.get("id");
            sourceIds.add(id);
            Map<String, Object> current = existing.get(id);
            if (current == null) {
                inserted++;
                changes.add(row);
            } else if (Rows.same(def, current, row)) {
                unchanged++;
            } else {
                updated++;
                changes.add(row);
            }
        }
        store.upsertAll(def, changes);

        List<Long> removed = new ArrayList<>();
        if (full) {
            for (Long id : existing.keySet()) {
                if (!sourceIds.contains(id)) {
                    removed.add(id);
                }
            }
        } else {
            for (Long id : deleteIds) {
                if (existing.containsKey(id)) {
                    removed.add(id);
                }
            }
        }
        store.deleteIds(def, removed);
        return new TableSummary(def.name(), rows.size(), inserted, updated, unchanged, removed.size());
    }
}
