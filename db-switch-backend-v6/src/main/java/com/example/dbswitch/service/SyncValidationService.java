package com.example.dbswitch.service;

import com.example.dbswitch.config.DatabaseRouter;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.Entities;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.SwitchModels.TableCheck;
import com.example.dbswitch.model.SwitchModels.ValidationResult;
import com.example.dbswitch.service.DataSyncService.Snapshot;
import com.example.dbswitch.store.DataStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the result of a sync. After a normal (changes only) sync it verifies every copied row and
 * compares the row count of every table. After a full sync it compares every row of every table.
 */
@Service
public class SyncValidationService {

    private final DatabaseRouter router;

    public SyncValidationService(DatabaseRouter router) {
        this.router = router;
    }

    public ValidationResult validate(DbName source, DbName target, Snapshot snapshot) {
        DataStore src = router.store(source);
        DataStore tgt = router.store(target);
        List<TableCheck> checks = new ArrayList<>();
        for (EntityDef def : Entities.ALL) {
            checks.add(snapshot.full() ? checkAll(def, src, tgt) : checkChanged(def, src, tgt, snapshot));
        }
        boolean valid = checks.stream().allMatch(TableCheck::ok);
        return new ValidationResult(valid, checks);
    }

    private TableCheck checkChanged(EntityDef def, DataStore src, DataStore tgt, Snapshot snapshot) {
        int missing = 0;
        int extra = 0;
        int changed = 0;
        for (Map<String, Object> row : snapshot.upserts().get(def.name())) {
            Map<String, Object> other = tgt.findById(def, (Long) row.get("id")).orElse(null);
            if (other == null) {
                missing++;
            } else if (!Rows.same(def, row, other)) {
                changed++;
            }
        }
        for (Long id : snapshot.deletes().get(def.name())) {
            if (tgt.findById(def, id).isPresent()) {
                extra++;
            }
        }
        int srcCount = src.count(def);
        int tgtCount = tgt.count(def);
        boolean ok = missing == 0 && extra == 0 && changed == 0 && srcCount == tgtCount;
        return new TableCheck(def.name(), srcCount, tgtCount, missing, extra, changed, ok);
    }

    private TableCheck checkAll(EntityDef def, DataStore src, DataStore tgt) {
        Map<Long, Map<String, Object>> s = index(src.findAll(def));
        Map<Long, Map<String, Object>> t = index(tgt.findAll(def));
        int missing = 0;
        int extra = 0;
        int changed = 0;
        for (Map.Entry<Long, Map<String, Object>> entry : s.entrySet()) {
            Map<String, Object> other = t.get(entry.getKey());
            if (other == null) {
                missing++;
            } else if (!Rows.same(def, entry.getValue(), other)) {
                changed++;
            }
        }
        for (Long id : t.keySet()) {
            if (!s.containsKey(id)) {
                extra++;
            }
        }
        boolean ok = missing == 0 && extra == 0 && changed == 0 && s.size() == t.size();
        return new TableCheck(def.name(), s.size(), t.size(), missing, extra, changed, ok);
    }

    private Map<Long, Map<String, Object>> index(List<Map<String, Object>> rows) {
        Map<Long, Map<String, Object>> map = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            map.put((Long) row.get("id"), row);
        }
        return map;
    }
}
