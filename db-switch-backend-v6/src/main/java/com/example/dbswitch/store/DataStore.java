package com.example.dbswitch.store;

import com.example.dbswitch.model.Change;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.DbState;
import com.example.dbswitch.model.EntityDef;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

public interface DataStore {

    void init(List<EntityDef> defs);

    List<Map<String, Object>> findAll(EntityDef def);

    Optional<Map<String, Object>> findById(EntityDef def, long id);

    List<Map<String, Object>> findWhere(EntityDef def, String field, Object value);

    long insert(EntityDef def, Map<String, Object> values);

    void update(EntityDef def, long id, Map<String, Object> values);

    void delete(EntityDef def, long id);

    int count(EntityDef def);

    boolean adjustStock(long productId, int delta, LocalDateTime now);

    void upsertAll(EntityDef def, List<Map<String, Object>> rows);

    void deleteIds(EntityDef def, Collection<Long> ids);

    List<Change> readChanges();

    int countChanges();

    void clearChanges();

    Optional<DbState> readState();

    void saveState(DbName live, long seq, LocalDateTime at);

    <T> T inTransaction(Supplier<T> work);
}
